package app.koma.reader.ml

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtSession
import java.io.File
import java.nio.FloatBuffer
import java.util.Arrays
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Pixel bounds in the full, unscaled page. YOLO's two classes both denote text. */
internal data class Box(
    val x0: Int, val y0: Int, val x1: Int, val y1: Int, val score: Float = 0f
) {
    val width get() = x1 - x0
    val height get() = y1 - y0
    val area get() = max(0, width) * max(0, height)

    fun intersectionArea(other: Box): Int {
        val w = max(0, min(x1, other.x1) - max(x0, other.x0))
        val h = max(0, min(y1, other.y1) - max(y0, other.y0))
        return w * h
    }

    fun iou(other: Box): Float {
        val inter = intersectionArea(other)
        if (inter == 0) return 0f
        val union = area + other.area - inter
        return if (union <= 0) 0f else inter / union.toFloat()
    }

    fun containedIn(other: Box): Float {
        val selfArea = area
        return if (selfArea <= 0) 0f else intersectionArea(other) / selfArea.toFloat()
    }

    fun overlap(other: Box): Float {
        val denom = min(area, other.area)
        return if (denom <= 0) 0f else intersectionArea(other) / denom.toFloat()
    }
}

internal fun tiles(width: Int, height: Int): List<Box> {
    if (width <= 0 || height <= 0) return emptyList()
    val longEdge = max(width, height)
    val shortEdge = min(width, height).coerceAtLeast(1)
    // Single full-page tile for normal manga pages and standard double-page spreads.
    if (longEdge <= 2200 && longEdge.toFloat() / shortEdge <= 2.15f) {
        return listOf(Box(0, 0, width, height))
    }
    fun spans(extent: Int, size: Int): List<Pair<Int, Int>> {
        // Avoid splitting when the remainder would create >82% overlap trailing slivers.
        if (extent <= (size * 1.18f).toInt()) return listOf(0 to extent)
        val travel = extent - size
        val maxStep = (size * 3 / 4).coerceAtLeast(1)
        val segments = (travel + maxStep - 1) / maxStep
        return (0..segments).map { i ->
            val start = if (i == segments) travel else (travel.toLong() * i / segments).toInt()
            start to (start + size)
        }
    }
    val edge = (shortEdge * 1.5f).toInt().coerceIn(1024, 2048)
    return spans(height, edge).flatMap { (y0, y1) ->
        spans(width, edge).map { (x0, x1) -> Box(x0, y0, x1, y1) }
    }
}

/**
 * Standard IoU NMS with container-preservation:
 * - A smaller high-score partial box (or tile-clipped half-bubble) must NEVER suppress a
 *   valid full multi-line bubble box that encloses it.
 * - Conversely, a lower-score mega-box enclosing 2+ mutually disjoint higher-score bubbles
 *   must NEVER swallow them into one merged box.
 */
internal fun nmsBoxes(boxes: List<Box>): List<Box> {
    val kept = mutableListOf<Box>()
    for (box in boxes.sortedByDescending { it.score }) {
        if (box.area <= 0) continue
        // If already mostly enclosed by a larger kept box, drop the inner fragment.
        if (kept.any { existing -> existing.area >= box.area && box.containedIn(existing) > 0.72f }) continue
        // Check ALL smaller kept boxes enclosed by this candidate BEFORE score filtering.
        val allContained = kept.filter { existing ->
            box.area > existing.area * 1.15f && existing.containedIn(box) > 0.72f
        }
        if (allContained.isNotEmpty()) {
            val mergesDisjoint = allContained.size >= 2 && (0 until allContained.size).any { i ->
                (i + 1 until allContained.size).any { j -> allContained[i].iou(allContained[j]) < 0.10f }
            }
            if (!mergesDisjoint && allContained.all { box.score >= it.score * 0.65f }) {
                kept.removeAll(allContained.toSet())
                if (kept.none { box.iou(it) > 0.45f }) kept.add(box)
            }
            continue
        }
        if (kept.none { box.iou(it) > 0.45f }) kept.add(box)
    }
    return kept
}

/**
 * Split a merged double-lobe / snowman speech-bubble box in letterbox space (0..side) using:
 * 1. Text segmentation mask valleys (`seg >= 0.35f`) separating distinct text clusters.
 * 2. Physical double-lobe cues inside the valley:
 *    - Dark bubble-contour pinch wall invading a bright speech-bubble interior (`strongPinchWall`),
 *    - Same-sign diagonal stagger of the two lobes along the perpendicular axis (`strongStagger`), or
 *    - Wide empty valley >= 2.8x intra-lobe spacing (`hugeValley`).
 * Checked symmetrically along X (side-by-side / diagonal twin bubbles) and Y (stacked twin bubbles).
 * Normal multi-column JA and multi-line EN single bubbles lack all three cues and stay intact.
 */
internal fun splitDoubleLobe(
    box: Box,
    side: Int,
    segMask: (x: Int, y: Int) -> Float,
    luma: (x: Int, y: Int) -> Float,
    depth: Int = 0
): List<Box> {
    if (depth >= 2) return listOf(box)
    val x0 = box.x0.coerceIn(0, side)
    val y0 = box.y0.coerceIn(0, side)
    val x1 = box.x1.coerceIn(x0, side)
    val y1 = box.y1.coerceIn(y0, side)
    val bw = x1 - x0
    val bh = y1 - y0
    if (bw < 36 || bh < 36) return listOf(box)

    // Try horizontal (X) split first (classic side-by-side / diagonal manga snowman bubbles),
    // then vertical (Y) split (top/bottom stacked snowman bubbles).
    splitAlongAxis(box, x0, y0, x1, y1, splitX = true, segMask = segMask, luma = luma)?.let { (a, b) ->
        return splitDoubleLobe(a, side, segMask, luma, depth + 1) +
            splitDoubleLobe(b, side, segMask, luma, depth + 1)
    }
    splitAlongAxis(box, x0, y0, x1, y1, splitX = false, segMask = segMask, luma = luma)?.let { (a, b) ->
        return splitDoubleLobe(a, side, segMask, luma, depth + 1) +
            splitDoubleLobe(b, side, segMask, luma, depth + 1)
    }
    return listOf(box)
}

private class SegRun(val start: Int, val end: Int, val minCross: Int, val maxCross: Int, val segSum: Int)

private fun splitAlongAxis(
    box: Box,
    x0: Int,
    y0: Int,
    x1: Int,
    y1: Int,
    splitX: Boolean,
    segMask: (x: Int, y: Int) -> Float,
    luma: (x: Int, y: Int) -> Float
): Pair<Box, Box>? {
    val mainOrigin = if (splitX) x0 else y0
    val mainLen = if (splitX) x1 - x0 else y1 - y0
    val crossStart = if (splitX) y0 else x0
    val crossEnd = if (splitX) y1 else x1

    val sliceSeg = IntArray(mainLen)
    val sliceMin = IntArray(mainLen) { Int.MAX_VALUE }
    val sliceMax = IntArray(mainLen) { -1 }
    var totalSeg = 0
    for (d in 0 until mainLen) {
        val m = mainOrigin + d
        for (c in crossStart until crossEnd) {
            val s = if (splitX) segMask(m, c) else segMask(c, m)
            if (s >= 0.35f) {
                sliceSeg[d]++
                if (c < sliceMin[d]) sliceMin[d] = c
                if (c > sliceMax[d]) sliceMax[d] = c
                totalSeg++
            }
        }
    }
    if (totalSeg < 60) return null

    val active = BooleanArray(mainLen) { sliceSeg[it] >= 2 }
    // Bridge 1px single-stroke noise gaps inside glyphs.
    for (d in 1 until mainLen - 1) {
        if (!active[d] && active[d - 1] && active[d + 1]) active[d] = true
    }
    val runs = mutableListOf<SegRun>()
    var i = 0
    while (i < mainLen) {
        if (!active[i]) {
            i++
            continue
        }
        val start = i
        var mn = Int.MAX_VALUE
        var mx = -1
        var sum = 0
        while (i < mainLen && active[i]) {
            if (sliceMin[i] < mn) mn = sliceMin[i]
            if (sliceMax[i] > mx) mx = sliceMax[i]
            sum += sliceSeg[i]
            i++
        }
        if (i - start >= 3 && sum >= 15 && mx >= mn) {
            runs.add(SegRun(start, i, mn, mx, sum))
        }
    }
    if (runs.size < 2) return null

    var minGap = Int.MAX_VALUE
    for (k in 0 until runs.size - 1) {
        val g = runs[k + 1].start - runs[k].end
        if (g < minGap) minGap = g
    }

    var bestK = -1
    var bestScore = 0f
    for (k in 0 until runs.size - 1) {
        val gapStart = runs[k].end
        val gapEnd = runs[k + 1].start
        val gapW = gapEnd - gapStart
        if (gapW < 6) continue

        var aMin = Int.MAX_VALUE
        var aMax = -1
        var aSeg = 0
        for (j in 0..k) {
            aMin = min(aMin, runs[j].minCross)
            aMax = max(aMax, runs[j].maxCross)
            aSeg += runs[j].segSum
        }
        var bMin = Int.MAX_VALUE
        var bMax = -1
        var bSeg = 0
        for (j in k + 1 until runs.size) {
            bMin = min(bMin, runs[j].minCross)
            bMax = max(bMax, runs[j].maxCross)
            bSeg += runs[j].segSum
        }
        if (aSeg < 35 || bSeg < 35) continue

        val unionMin = min(aMin, bMin)
        val unionMax = max(aMax, bMax)
        val unionCross = max(1, unionMax - unionMin + 1)

        // Adjacent run overlap along the perpendicular axis.
        val rA = runs[k]
        val rB = runs[k + 1]
        val adjOverlap = max(0, min(rA.maxCross, rB.maxCross) - max(rA.minCross, rB.minCross) + 1)
        val adjMinLen = max(1, min(rA.maxCross - rA.minCross + 1, rB.maxCross - rB.minCross + 1))
        val adjOverlapRatio = adjOverlap.toFloat() / adjMinLen

        // Same-sign shift of BOTH ends along the perpendicular axis (rules out top- or center-aligned short lines).
        val startShift = bMin - aMin
        val endShift = bMax - aMax
        val sameSignStagger = (startShift > 0 && endShift > 0) || (startShift < 0 && endShift < 0)
        val minShiftFrac = if (sameSignStagger) min(kotlin.math.abs(startShift), kotlin.math.abs(endShift)).toFloat() / unionCross else 0f
        val centerShiftFrac = kotlin.math.abs(((bMin + bMax) - (aMin + aMax)) * 0.5f) / unionCross

        // Measure dark bubble-outline pinch wall inside the valley + verify bright bubble interior.
        var maxDarkSlice = 0
        var maxDarkRun = 0
        for (d in gapStart until gapEnd) {
            val m = mainOrigin + d
            var darkCount = 0
            var curRun = 0
            var bestRun = 0
            for (c in unionMin..unionMax) {
                val lum = if (splitX) luma(m, c) else luma(c, m)
                if (lum < 0.35f) {
                    darkCount++
                    curRun++
                    if (curRun > bestRun) bestRun = curRun
                } else {
                    curRun = 0
                }
            }
            if (darkCount > maxDarkSlice) maxDarkSlice = darkCount
            if (bestRun > maxDarkRun) maxDarkRun = bestRun
        }
        var brightSamples = 0
        var totalSamples = 0
        val sampleStart = runs.first().start
        val sampleEnd = runs.last().end
        var d = sampleStart
        while (d < sampleEnd) {
            if (d !in gapStart until gapEnd) {
                val m = mainOrigin + d
                var c = unionMin
                while (c <= unionMax) {
                    val segVal = if (splitX) segMask(m, c) else segMask(c, m)
                    if (segVal < 0.25f) {
                        val lum = if (splitX) luma(m, c) else luma(c, m)
                        if (lum > 0.72f) brightSamples++
                        totalSamples++
                    }
                    c += 2
                }
            }
            d += 2
        }
        val brightBgFrac = if (totalSamples > 0) brightSamples.toFloat() / totalSamples else 0f
        val wallFrac = maxDarkSlice.toFloat() / unionCross
        val darkRunFrac = maxDarkRun.toFloat() / unionCross

        val strongPinchWall = brightBgFrac >= 0.55f && gapW >= 10 && (wallFrac >= 0.24f || darkRunFrac >= 0.18f)
        val strongStagger = sameSignStagger && gapW >= 12 && minShiftFrac >= 0.14f && centerShiftFrac >= 0.24f &&
            (adjOverlapRatio <= 0.35f || wallFrac >= 0.12f)
        val hugeValley = gapW >= 32 && gapW >= minGap * 2.8f && (adjOverlapRatio <= 0.55f || wallFrac >= 0.15f)

        if (strongPinchWall || strongStagger || hugeValley) {
            val score = gapW + wallFrac * 80f + centerShiftFrac * 80f
            if (score > bestScore) {
                bestScore = score
                bestK = k
            }
        }
    }
    if (bestK < 0) return null

    var aMin = Int.MAX_VALUE
    var aMax = -1
    for (j in 0..bestK) {
        aMin = min(aMin, runs[j].minCross)
        aMax = max(aMax, runs[j].maxCross)
    }
    var bMin = Int.MAX_VALUE
    var bMax = -1
    for (j in bestK + 1 until runs.size) {
        bMin = min(bMin, runs[j].minCross)
        bMax = max(bMax, runs[j].maxCross)
    }
    val aMain0 = mainOrigin + runs.first().start
    val aMain1 = mainOrigin + runs[bestK].end
    val bMain0 = mainOrigin + runs[bestK + 1].start
    val bMain1 = mainOrigin + runs.last().end
    val gapMid = (aMain1 + bMain0) / 2
    val padMain = 6
    val padCross = 8

    val first = if (splitX) {
        Box(
            x0 = max(x0, aMain0 - padMain),
            y0 = max(y0, aMin - padCross),
            x1 = min(gapMid, aMain1 + padMain),
            y1 = min(y1, aMax + padCross),
            score = box.score
        )
    } else {
        Box(
            x0 = max(x0, aMin - padCross),
            y0 = max(y0, aMain0 - padMain),
            x1 = min(x1, aMax + padCross),
            y1 = min(gapMid, aMain1 + padMain),
            score = box.score
        )
    }
    val second = if (splitX) {
        Box(
            x0 = max(gapMid, bMain0 - padMain),
            y0 = max(y0, bMin - padCross),
            x1 = min(x1, bMain1 + padMain),
            y1 = min(y1, bMax + padCross),
            score = box.score
        )
    } else {
        Box(
            x0 = max(x0, bMin - padCross),
            y0 = max(gapMid, bMain0 - padMain),
            x1 = min(x1, bMax + padCross),
            y1 = min(y1, bMain1 + padMain),
            score = box.score
        )
    }
    if (first.width < 6 || first.height < 6 || second.width < 6 || second.height < 6) return null
    return first to second
}

private fun orderCluster(items: List<Box>, rtl: Boolean): List<Box> {
    if (items.size <= 1) return items
    // 1. Horizontal panel cut: separate vertically disjoint bands top-to-bottom.
    val byY = items.sortedBy { it.y0 }
    val bands = mutableListOf<MutableList<Box>>()
    var bandBottom = Int.MIN_VALUE
    for (b in byY) {
        val tol = (min(b.height, 24) * 0.15f).toInt()
        if (bands.isEmpty() || b.y0 >= bandBottom - tol) {
            bands.add(mutableListOf(b))
            bandBottom = b.y1
        } else {
            bands.last().add(b)
            bandBottom = max(bandBottom, b.y1)
        }
    }
    if (bands.size > 1) return bands.flatMap { orderCluster(it, rtl) }

    // 2. Vertical column cut inside a panel band: process right-to-left (JA) or left-to-right (EN/KO/ZH).
    val byX = items.sortedBy { it.x0 }
    val cols = mutableListOf<MutableList<Box>>()
    var colRight = Int.MIN_VALUE
    for (b in byX) {
        val tol = (min(b.width, 24) * 0.10f).toInt()
        if (cols.isEmpty() || b.x0 >= colRight - tol) {
            cols.add(mutableListOf(b))
            colRight = b.x1
        } else {
            cols.last().add(b)
            colRight = max(colRight, b.x1)
        }
    }
    if (cols.size > 1) {
        val orderedCols = if (rtl) cols.asReversed() else cols
        return orderedCols.flatMap { orderCluster(it, rtl) }
    }

    // 3. Indivisible overlapping cluster: order by vertical row bucket then reading direction.
    val avgH = max(1, items.sumOf { it.height } / items.size / 2)
    return if (rtl) {
        items.sortedWith(compareBy<Box> { it.y0 / avgH }.thenByDescending { it.x1 })
    } else {
        items.sortedWith(compareBy<Box> { it.y0 / avgH }.thenBy { it.x0 })
    }
}

internal fun readingOrder(boxes: List<Box>, rtl: Boolean): List<Box> =
    orderCluster(nmsBoxes(boxes), rtl)

private val preservedAcronyms = setOf(
    "OK", "TV", "HP", "MP", "XP", "NPC", "DNA", "SOS", "FBI", "CIA", "VIP", "CEO",
    "AI", "VR", "PC", "ID", "KO", "DJ", "US", "UK", "EU", "UN", "HQ", "IQ", "GG", "VS"
)
private val meaningfulPunct = setOf("?!", "!?", "!!", "??", "…", "..", "...", "—")

/** Clean OCR output: join hyphenated linebreaks, normalize ALL-CAPS EN manga text, drop isolated noise. */
internal fun cleanOcrText(raw: String, language: String): String {
    val joined = if (language == "en") {
        raw.replace(Regex("([A-Za-z])-[\\r\\n]+\\s*([A-Za-z])"), "$1$2")
            .replace(Regex("[\\r\\n]+"), " ")
    } else if (language == "zh" || language == "ja") {
        raw.replace(Regex("[\\r\\n]+"), "")
    } else {
        raw.replace(Regex("[\\r\\n]+"), " ")
    }
    val compact = joined.replace(Regex("\\s{2,}"), " ").trim()
    if (compact.isEmpty()) return ""
    val hasContent = compact.any { it.isLetterOrDigit() }
    if (!hasContent && compact !in meaningfulPunct && compact.length <= 2) return ""
    if (language != "en") return compact

    val letters = compact.filter { it in 'A'..'Z' || it in 'a'..'z' }
    if (letters.length < 4) return compact
    val upperCount = letters.count { it in 'A'..'Z' }
    if (upperCount * 100 / letters.length < 85) return compact

    // Normalize ALL-CAPS English manga lettering to natural sentence case.
    val lower = compact.lowercase()
    val out = StringBuilder(lower.length)
    var capNext = true
    var i = 0
    while (i < lower.length) {
        val ch = lower[i]
        if (ch in 'a'..'z') {
            val start = i
            while (i < lower.length && (lower[i] in 'a'..'z' || lower[i] == '\'')) i++
            val token = lower.substring(start, i)
            val upper = token.uppercase()
            val fixed = when {
                upper in preservedAcronyms -> upper
                token == "i" || token.startsWith("i'") -> "I" + token.substring(1)
                capNext -> token.replaceFirstChar { it.uppercaseChar() }
                else -> token
            }
            out.append(fixed)
            capNext = false
        } else {
            out.append(ch)
            if (ch == '.' || ch == '!' || ch == '?') capNext = true
            i++
        }
    }
    return out.toString()
}

/** True iff bubble text contains at least one letter worth sending to an LLM/MT translator. */
internal fun isTranslatableBubbleText(text: String): Boolean = text.any { it.isLetter() }

/** Pure geometric representation of an ML Kit recognized word/element in full-page pixel coordinates. */
internal data class OcrTextElement(
    val text: String,
    val box: Box
)

/** Pure geometric representation of an ML Kit recognized line (with optional word-level elements) in full-page pixel coordinates. */
internal data class OcrTextLine(
    val text: String,
    val box: Box,
    val elements: List<OcrTextElement> = emptyList(),
    val confidence: Float = 1f,
    val angle: Float = 0f
)

/** Pure geometric representation of an ML Kit recognized TextBlock in full-page pixel coordinates. */
internal data class OcrTextBlock(
    val box: Box,
    val lines: List<OcrTextLine>,
    val bgUniformity: Float = 1f
)

internal data class DirectBubble(
    val box: Box,
    val text: String
)

private data class MlKitBlockCluster(
    var box: Box,
    val lines: MutableList<OcrTextLine>,
    var avgLineHeight: Float,
    var bgUniformity: Float
)

/**
 * Build speech bubbles directly from ML Kit TextBlocks (for EN/KO/ZH) without running the heavy
 * 95 MB ComicTextDetector CNN on CPU:
 * 1. Filters empty/speckle noise lines and deduplicates overlapping blocks from webtoon tile seams.
 * 2. Conservatively merges stacked blocks belonging to the same speech bubble (strong horizontal
 *    alignment + tight vertical line spacing + similar font height).
 * 3. Pads each bubble gently so translated overlay covers the original lettering, clamping any
 *    adjacent padded edges at their raw midpoint so neighboring bubbles never overlap.
 * 4. Orders bubbles using [orderCluster] (preserving exact `(box, text)` pairing).
 */
internal fun buildMlKitDirectBubbles(
    blocks: List<OcrTextBlock>,
    pageWidth: Int,
    pageHeight: Int,
    language: String
): List<DirectBubble> {
    if (blocks.isEmpty() || pageWidth <= 0 || pageHeight <= 0) return emptyList()

    fun joinLinesText(lines: List<OcrTextLine>): String {
        if (lines.isEmpty()) return ""
        val verticalMajority = (language == "zh" || language == "ja") &&
            lines.count { it.box.height > it.box.width * 1.8f } > lines.size / 2
        val raw = if (verticalMajority) {
            lines.sortedWith(
                compareByDescending<OcrTextLine> { (it.box.x0 + it.box.x1) / 2 }.thenBy { it.box.y0 }
            ).joinToString("\n") { it.text }
        } else {
            val byCenterY = lines.sortedBy { (it.box.y0 + it.box.y1) / 2 }
            val rows = mutableListOf<MutableList<OcrTextLine>>()
            for (line in byCenterY) {
                val targetRow = rows.firstOrNull { row ->
                    val refY0 = row.minOf { it.box.y0 }
                    val refY1 = row.maxOf { it.box.y1 }
                    val refH = max(1, refY1 - refY0)
                    val overlapY = min(refY1, line.box.y1) - max(refY0, line.box.y0)
                    overlapY >= min(refH, max(1, line.box.height)) * 0.45f
                }
                if (targetRow != null) targetRow.add(line) else rows.add(mutableListOf(line))
            }
            val joinInline = if (language == "zh" || language == "ja") "" else " "
            rows.sortedBy { row -> row.minOf { it.box.y0 } }
                .joinToString("\n") { row ->
                    row.sortedBy { it.box.x0 }.joinToString(joinInline) { it.text }
                }
        }
        return cleanOcrText(raw, language)
    }

    val initial = ArrayList<MlKitBlockCluster>(blocks.size)
    for (block in blocks) {
        val validLines = block.lines.mapNotNull { line ->
            val t = line.text.trim()
            val b = Box(
                line.box.x0.coerceIn(0, pageWidth - 1),
                line.box.y0.coerceIn(0, pageHeight - 1),
                line.box.x1.coerceIn(1, pageWidth),
                line.box.y1.coerceIn(1, pageHeight)
            )
            val extremeGarbageStroke = abs(line.angle) > 45f && line.confidence < 0.55f
            if (t.isEmpty() || b.width < 3 || b.height < 4 || extremeGarbageStroke) null else line.copy(text = t, box = b)
        }
        if (validLines.isEmpty()) continue
        if (joinLinesText(validLines).isEmpty()) continue
        val tight = Box(
            x0 = validLines.minOf { it.box.x0 },
            y0 = validLines.minOf { it.box.y0 },
            x1 = validLines.maxOf { it.box.x1 },
            y1 = validLines.maxOf { it.box.y1 }
        )
        val avgH = validLines.map { max(1, it.box.height) }.average().toFloat()
        initial.add(MlKitBlockCluster(tight, validLines.toMutableList(), avgH, block.bgUniformity))
    }
    if (initial.isEmpty()) return emptyList()

    // Deduplicate overlapping blocks across webtoon tile overlap seams (keep richer/larger text).
    val deduped = mutableListOf<MlKitBlockCluster>()
    for (cand in initial.sortedByDescending { it.lines.sumOf { l -> l.text.length } * 1000L + it.box.area }) {
        val duplicate = deduped.any { existing ->
            cand.box.iou(existing.box) > 0.45f ||
                cand.box.containedIn(existing.box) > 0.72f ||
                existing.box.containedIn(cand.box) > 0.72f
        }
        if (!duplicate) deduped.add(cand)
    }

    // Conservatively merge vertically stacked blocks inside the same speech bubble.
    // Scales vertical tolerance by line height (no hard 26px cap that splits hi-res scans).
    val clusters = deduped.sortedWith(compareBy<MlKitBlockCluster> { it.box.y0 }.thenBy { it.box.x0 }).toMutableList()
    var mergedAny = true
    while (mergedAny) {
        mergedAny = false
        outer@ for (i in 0 until clusters.size) {
            val a = clusters[i]
            val angA = a.lines.map { it.angle }.average().toFloat()
            for (j in i + 1 until clusters.size) {
                val b = clusters[j]
                val avgH = (a.avgLineHeight + b.avgLineHeight) * 0.5f
                val maxH = max(a.avgLineHeight, b.avgLineHeight)
                val minH = max(1f, min(a.avgLineHeight, b.avgLineHeight))
                if (maxH / minH > 1.85f) continue
                if (max(a.box.width, b.box.width) > pageWidth * 0.85f) continue
                val angB = b.lines.map { it.angle }.average().toFloat()
                if (abs(angA - angB) > 10f) continue

                val gapY = max(b.box.y0 - a.box.y1, a.box.y0 - b.box.y1)
                val maxGapY = min(pageHeight * 0.045f, avgH * 0.85f)
                if (gapY < -avgH * 0.35f || gapY > maxGapY) continue

                val overlapX = min(a.box.x1, b.box.x1) - max(a.box.x0, b.box.x0)
                val minW = max(1, min(a.box.width, b.box.width))
                val maxW = max(1, max(a.box.width, b.box.width))
                val centerDiffX = abs(((a.box.x0 + a.box.x1) - (b.box.x0 + b.box.x1)) * 0.5f)
                val aligned = overlapX >= minW * 0.40f ||
                    (overlapX >= minW * 0.18f && centerDiffX <= maxW * 0.32f)
                if (!aligned) continue

                val union = Box(
                    x0 = min(a.box.x0, b.box.x0),
                    y0 = min(a.box.y0, b.box.y0),
                    x1 = max(a.box.x1, b.box.x1),
                    y1 = max(a.box.y1, b.box.y1)
                )
                a.lines.addAll(b.lines)
                a.box = union
                a.avgLineHeight = a.lines.map { max(1, it.box.height) }.average().toFloat()
                a.bgUniformity = max(a.bgUniformity, b.bgUniformity)
                clusters.removeAt(j)
                mergedAny = true
                break@outer
            }
        }
    }

    // Filter out standalone SFX, tilted artwork labels, katakana misreads, and margin page numbers
    // AFTER merging so legitimate short/punctuation trailing lines inside real bubbles stay attached.
    val filtered = ArrayList<MlKitBlockCluster>(clusters.size)
    for (c in clusters) {
        val text = joinLinesText(c.lines)
        if (text.isEmpty()) continue
        val lineCount = c.lines.size
        val maxConf = c.lines.maxOf { it.confidence }
        val avgConf = c.lines.map { it.confidence }.average().toFloat()
        val sortedAbsAngles = c.lines.map { abs(it.angle) }.sorted()
        val medianAbsAngle = sortedAbsAngles[sortedAbsAngles.size / 2]
        val letterCount = text.count { it.isLetter() }
        val pureDigits = text.all { it.isDigit() }

        val isMarginPageNumber = lineCount == 1 && pureDigits &&
            (c.box.y0 >= pageHeight * 0.88f || c.box.y1 <= pageHeight * 0.10f)
        val isLowConfSingleLine = lineCount == 1 && maxConf < 0.50f
        val isTiltedSingleLineSfx = lineCount == 1 && medianAbsAngle > 11f
        val isNoisyShortSfx = lineCount == 1 && letterCount <= 4 && c.bgUniformity < 0.52f && maxConf < 0.65f
        val isIsolatedSingleLatinChar = language == "en" && lineCount == 1 && letterCount == 1 &&
            text.length <= 2 && maxConf < 0.85f
        val isExtremeAngleNoise = medianAbsAngle > 45f && avgConf < 0.48f

        if (isMarginPageNumber || isLowConfSingleLine || isTiltedSingleLineSfx ||
            isNoisyShortSfx || isIsolatedSingleLatinChar || isExtremeAngleNoise
        ) {
            continue
        }
        filtered.add(c)
    }
    if (filtered.isEmpty()) return emptyList()

    // Pad tight text bounds into clean speech-bubble overlay boxes without invading neighbors.
    val rawBoxes = filtered.map { it.box }
    val padded = filtered.map { c ->
        val padX = (c.avgLineHeight * 0.35f).toInt().coerceIn(6, 20)
        val padY = (c.avgLineHeight * 0.28f).toInt().coerceIn(5, 16)
        Box(
            x0 = (c.box.x0 - padX).coerceIn(0, pageWidth - 1),
            y0 = (c.box.y0 - padY).coerceIn(0, pageHeight - 1),
            x1 = (c.box.x1 + padX).coerceIn(1, pageWidth),
            y1 = (c.box.y1 + padY).coerceIn(1, pageHeight)
        )
    }.toMutableList()

    for (i in padded.indices) {
        for (j in i + 1 until padded.size) {
            if (padded[i].intersectionArea(padded[j]) <= 0) continue
            val ra = rawBoxes[i]
            val rb = rawBoxes[j]
            if (ra.intersectionArea(rb) > 0) continue
            if (ra.x1 <= rb.x0) {
                val mid = (ra.x1 + rb.x0) / 2
                padded[i] = padded[i].copy(x1 = min(padded[i].x1, mid))
                padded[j] = padded[j].copy(x0 = max(padded[j].x0, mid))
            } else if (rb.x1 <= ra.x0) {
                val mid = (rb.x1 + ra.x0) / 2
                padded[j] = padded[j].copy(x1 = min(padded[j].x1, mid))
                padded[i] = padded[i].copy(x0 = max(padded[i].x0, mid))
            } else if (ra.y1 <= rb.y0) {
                val mid = (ra.y1 + rb.y0) / 2
                padded[i] = padded[i].copy(y1 = min(padded[i].y1, mid))
                padded[j] = padded[j].copy(y0 = max(padded[j].y0, mid))
            } else if (rb.y1 <= ra.y0) {
                val mid = (rb.y1 + ra.y0) / 2
                padded[j] = padded[j].copy(y1 = min(padded[j].y1, mid))
                padded[i] = padded[i].copy(y0 = max(padded[i].y0, mid))
            }
        }
    }

    val indexed = ArrayList<Pair<Box, String>>(filtered.size)
    for (i in filtered.indices) {
        val text = joinLinesText(filtered[i].lines)
        val box = padded[i]
        if (text.isNotEmpty() && box.width >= 6 && box.height >= 6) {
            indexed.add(box to text)
        }
    }
    if (indexed.isEmpty()) return emptyList()

    // Order via orderCluster using unique score index tags so (box, text) mapping stays exact.
    val taggedBoxes = indexed.mapIndexed { idx, (box, _) -> box.copy(score = idx.toFloat()) }
    val ordered = orderCluster(taggedBoxes, rtl = language == "ja")
    return ordered.map { orderedBox ->
        val idx = orderedBox.score.toInt()
        DirectBubble(indexed[idx].first, indexed[idx].second)
    }
}

private data class OcrFragment(val text: String, val box: Box)

/**
 * Match full-page / full-tile ML Kit recognized lines into ComicDetector speech-bubble boxes.
 * - Uses a small [marginPx] tolerance so slightly tight detector boxes still capture edge glyphs.
 * - Splits any line that spans 2+ bubbles (or sticks substantially outside its bubble) at [OcrTextElement]
 *   granularity so adjacent bubbles never contaminate each other and stray outside-bubble SFX is ignored.
 * - Sorts matched fragments top-to-bottom / left-to-right (grouping same-row fragments by vertical overlap)
 *   and runs [cleanOcrText] per bubble; returns "" for missed bubbles so callers can run targeted fallback.
 */
internal fun matchMlKitLinesToBubbles(
    bubbles: List<Box>,
    lines: List<OcrTextLine>,
    language: String,
    marginPx: Int = 8
): List<String> {
    if (bubbles.isEmpty()) return emptyList()
    if (lines.isEmpty()) return List(bubbles.size) { "" }

    val padded = bubbles.map {
        Box(it.x0 - marginPx, it.y0 - marginPx, it.x1 + marginPx, it.y1 + marginPx, it.score)
    }

    fun findBestBubble(f: Box): Int {
        if (f.area <= 0) return -1
        val cx = (f.x0 + f.x1) * 0.5f
        val cy = (f.y0 + f.y1) * 0.5f
        var bestIdx = -1
        var bestRaw = -1f
        var bestCenterRaw = false
        var bestPad = -1f
        var bestArea = Int.MAX_VALUE
        for (i in bubbles.indices) {
            val b = bubbles[i]
            val pb = padded[i]
            val padContain = f.containedIn(pb)
            if (padContain <= 0f) continue
            val rawContain = f.containedIn(b)
            val centerRaw = cx >= b.x0 && cx <= b.x1 && cy >= b.y0 && cy <= b.y1
            val centerPad = cx >= pb.x0 && cx <= pb.x1 && cy >= pb.y0 && cy <= pb.y1
            val eligible = centerRaw || rawContain >= 0.35f ||
                (centerPad && padContain >= 0.40f) || padContain >= 0.55f
            if (!eligible) continue
            val better = when {
                bestIdx < 0 -> true
                abs(rawContain - bestRaw) > 0.01f -> rawContain > bestRaw
                centerRaw != bestCenterRaw -> centerRaw
                abs(padContain - bestPad) > 0.01f -> padContain > bestPad
                else -> b.area < bestArea
            }
            if (better) {
                bestIdx = i
                bestRaw = rawContain
                bestCenterRaw = centerRaw
                bestPad = padContain
                bestArea = b.area
            }
        }
        return bestIdx
    }

    val buckets = Array(bubbles.size) { mutableListOf<OcrFragment>() }
    val joinInline = if (language == "zh" || language == "ja") "" else " "

    for (line in lines) {
        val text = line.text.trim()
        if (text.isEmpty() || line.box.area <= 0) continue

        var overlappingBubbles = 0
        var maxPadContain = 0f
        for (i in bubbles.indices) {
            val c = line.box.containedIn(padded[i])
            if (c > maxPadContain) maxPadContain = c
            if (c >= 0.08f) overlappingBubbles++
        }

        val splitElements = line.elements.isNotEmpty() &&
            (overlappingBubbles >= 2 || (line.elements.size >= 2 && maxPadContain < 0.72f))

        if (!splitElements) {
            val owner = findBestBubble(line.box)
            if (owner >= 0) {
                buckets[owner].add(OcrFragment(text, line.box))
            }
        } else {
            val grouped = LinkedHashMap<Int, MutableList<OcrTextElement>>()
            for (el in line.elements) {
                val elText = el.text.trim()
                if (elText.isEmpty() || el.box.area <= 0) continue
                val owner = findBestBubble(el.box)
                if (owner >= 0) {
                    grouped.getOrPut(owner) { mutableListOf() }.add(el.copy(text = elText))
                }
            }
            val isVerticalLine = line.box.height > line.box.width * 1.8f
            for ((owner, elems) in grouped) {
                val ordered = if (isVerticalLine) {
                    elems.sortedWith(compareBy<OcrTextElement> { it.box.y0 }.thenBy { it.box.x0 })
                } else {
                    elems.sortedWith(compareBy<OcrTextElement> { it.box.x0 }.thenBy { it.box.y0 })
                }
                val mergedText = ordered.joinToString(joinInline) { it.text }
                val mergedBox = Box(
                    x0 = ordered.minOf { it.box.x0 },
                    y0 = ordered.minOf { it.box.y0 },
                    x1 = ordered.maxOf { it.box.x1 },
                    y1 = ordered.maxOf { it.box.y1 }
                )
                buckets[owner].add(OcrFragment(mergedText, mergedBox))
            }
        }
    }

    return buckets.map { frags ->
        if (frags.isEmpty()) return@map ""
        val verticalMajority = (language == "zh" || language == "ja") &&
            frags.count { it.box.height > it.box.width * 1.8f } > frags.size / 2
        val raw = if (verticalMajority) {
            frags.sortedWith(
                compareByDescending<OcrFragment> { (it.box.x0 + it.box.x1) / 2 }.thenBy { it.box.y0 }
            ).joinToString("\n") { it.text }
        } else {
            val byCenterY = frags.sortedBy { (it.box.y0 + it.box.y1) / 2 }
            val rows = mutableListOf<MutableList<OcrFragment>>()
            for (frag in byCenterY) {
                val targetRow = rows.firstOrNull { row ->
                    val refY0 = row.minOf { it.box.y0 }
                    val refY1 = row.maxOf { it.box.y1 }
                    val refH = max(1, refY1 - refY0)
                    val overlapY = min(refY1, frag.box.y1) - max(refY0, frag.box.y0)
                    overlapY >= min(refH, max(1, frag.box.height)) * 0.45f
                }
                if (targetRow != null) targetRow.add(frag) else rows.add(mutableListOf(frag))
            }
            rows.sortBy { row -> row.sumOf { (it.box.y0 + it.box.y1) / 2 } / row.size }
            rows.joinToString("\n") { row ->
                row.sortedBy { it.box.x0 }.joinToString(joinInline) { it.text }
            }
        }
        cleanOcrText(raw, language)
    }
}

internal fun edgeColor(width: Int, height: Int, pixel: (Int, Int) -> Int): Int {
    val colors = IntArray(128)
    for (i in 0 until 32) {
        val x = (width - 1) * i / 31
        val y = (height - 1) * i / 31
        colors[i] = pixel(x, 0)
        colors[i + 32] = pixel(x, height - 1)
        colors[i + 64] = pixel(0, y)
        colors[i + 96] = pixel(width - 1, y)
    }
    val channel = IntArray(128)
    fun median(shift: Int): Int {
        for (i in 0 until 128) channel[i] = colors[i] ushr shift and 255
        Arrays.sort(channel)
        return channel[64] shl shift
    }
    return 0xff000000.toInt() or median(16) or median(8) or median(0)
}

internal data class LetterboxTransform(
    val scale: Float,
    val left: Float,
    val top: Float,
    val scaledWidth: Float,
    val scaledHeight: Float
) {
    val right: Float get() = left + scaledWidth
    val bottom: Float get() = top + scaledHeight
}

internal fun computeLetterbox(w: Int, h: Int, side: Int = ComicDetector.SIDE): LetterboxTransform {
    val scale = min(2f, side.toFloat() / max(w, h).coerceAtLeast(1))
    val scaledW = w * scale
    val scaledH = h * scale
    val left = (side - scaledW) / 2f
    val top = (side - scaledH) / 2f
    return LetterboxTransform(scale, left, top, scaledW, scaledH)
}

internal fun mapLetterboxBoxToRegion(
    lb: Box,
    region: Box,
    scale: Float,
    left: Float,
    top: Float,
    srcW: Int,
    srcH: Int
): Box {
    val invScale = 1f / scale
    fun mapX(value: Float) =
        region.x0 + ((value - left) * invScale * region.width / srcW).toInt().coerceIn(0, region.width)
    fun mapY(value: Float) =
        region.y0 + ((value - top) * invScale * region.height / srcH).toInt().coerceIn(0, region.height)
    return Box(mapX(lb.x0.toFloat()), mapY(lb.y0.toFloat()), mapX(lb.x1.toFloat()), mapY(lb.y1.toFloat()), lb.score)
}

private val BYTE_TO_FLOAT = FloatArray(256) { it / 255f }

internal fun packLetterboxPixels(letterboxPixels: IntArray, dst: FloatArray, side: Int = ComicDetector.SIDE) {
    val plane = side * side
    val plane2 = plane * 2
    val lut = BYTE_TO_FLOAT
    for (i in 0 until plane) {
        val c = letterboxPixels[i]
        dst[i] = lut[c ushr 16 and 255]
        dst[plane + i] = lut[c ushr 8 and 255]
        dst[plane2 + i] = lut[c and 255]
    }
}

internal fun fillBilinearLetterbox(
    pixels: IntArray,
    w: Int,
    h: Int,
    scale: Float,
    left: Float,
    top: Float,
    dst: FloatArray,
    side: Int = ComicDetector.SIDE,
    padVal: Float = ComicDetector.PAD_GRAY / 255f
) {
    val plane = side * side
    val plane2 = plane * 2
    val invScale = 1f / scale
    val maxX = w - 1
    val maxY = h - 1
    for (y in 0 until side) {
        val fy = (y - top) * invScale
        val rowOffset = y * side
        if (fy < 0f || fy > maxY) {
            dst.fill(padVal, rowOffset, rowOffset + side)
            dst.fill(padVal, plane + rowOffset, plane + rowOffset + side)
            dst.fill(padVal, plane2 + rowOffset, plane2 + rowOffset + side)
            continue
        }
        val y0 = fy.toInt().coerceIn(0, maxY)
        val y1 = min(y0 + 1, maxY)
        val wy = fy - y0
        val wy0 = 1f - wy
        val row0 = y0 * w
        val row1 = y1 * w
        for (x in 0 until side) {
            val fx = (x - left) * invScale
            val idx = rowOffset + x
            if (fx < 0f || fx > maxX) {
                dst[idx] = padVal
                dst[plane + idx] = padVal
                dst[plane2 + idx] = padVal
            } else {
                val x0 = fx.toInt().coerceIn(0, maxX)
                val x1 = min(x0 + 1, maxX)
                val wx = fx - x0
                val wx0 = 1f - wx
                val w00 = wx0 * wy0
                val w10 = wx * wy0
                val w01 = wx0 * wy
                val w11 = wx * wy
                val c00 = pixels[row0 + x0]
                val c10 = pixels[row0 + x1]
                val c01 = pixels[row1 + x0]
                val c11 = pixels[row1 + x1]
                val r = ((c00 ushr 16 and 255) * w00 + (c10 ushr 16 and 255) * w10 +
                    (c01 ushr 16 and 255) * w01 + (c11 ushr 16 and 255) * w11) / 255f
                val g = ((c00 ushr 8 and 255) * w00 + (c10 ushr 8 and 255) * w10 +
                    (c01 ushr 8 and 255) * w01 + (c11 ushr 8 and 255) * w11) / 255f
                val b = ((c00 and 255) * w00 + (c10 and 255) * w10 +
                    (c01 and 255) * w01 + (c11 and 255) * w11) / 255f
                dst[idx] = r
                dst[plane + idx] = g
                dst[plane2 + idx] = b
            }
        }
    }
}

internal fun decodeComicDetections(
    det: FloatBuffer,
    seg: FloatBuffer?,
    flat: FloatArray,
    side: Int,
    region: Box,
    scale: Float,
    left: Float,
    top: Float,
    srcW: Int,
    srcH: Int
): List<Box> {
    val plane = side * side
    val plane2 = plane * 2
    fun hasSegText(lx0: Float, ly0: Float, lx1: Float, ly1: Float): Boolean {
        val mask = seg ?: return true
        val ix0 = lx0.toInt().coerceIn(0, side - 1)
        val iy0 = ly0.toInt().coerceIn(0, side - 1)
        val ix1 = lx1.toInt().coerceIn(ix0 + 1, side)
        val iy1 = ly1.toInt().coerceIn(iy0 + 1, side)
        val step = max(2, min(ix1 - ix0, iy1 - iy0) / 10)
        var total = 0
        var hits = 0
        var peak = 0f
        var yy = iy0
        while (yy < iy1) {
            val base = yy * side
            var xx = ix0
            while (xx < ix1) {
                val p = mask.get(base + xx)
                if (p > peak) peak = p
                if (p >= 0.30f) hits++
                total++
                xx += step
            }
            yy += step
        }
        return peak >= 0.40f || (total > 0 && hits * 100 / total >= 2)
    }

    val letterBoxes = mutableListOf<Box>()
    while (det.remaining() >= 7) {
        val cx = det.get()
        val cy = det.get()
        val rawW = det.get()
        val rawH = det.get()
        val confidence = det.get() * max(det.get(), det.get())
        if (confidence < 0.32f) continue
        val halfW = rawW * 0.54f
        val halfH = rawH * 0.54f
        val lx0 = (cx - halfW).toInt().coerceIn(0, side - 1)
        val ly0 = (cy - halfH).toInt().coerceIn(0, side - 1)
        val lx1 = (cx + halfW).toInt().coerceIn(lx0 + 1, side)
        val ly1 = (cy + halfH).toInt().coerceIn(ly0 + 1, side)
        // Reject non-text artwork/screentone false positives via sigmoid seg text mask.
        if (seg != null && confidence < 0.62f && !hasSegText(lx0.toFloat(), ly0.toFloat(), lx1.toFloat(), ly1.toFloat())) {
            continue
        }
        if (lx1 - lx0 >= 4 && ly1 - ly0 >= 4) {
            letterBoxes.add(Box(lx0, ly0, lx1, ly1, confidence))
        }
    }
    val nmsLetter = nmsBoxes(letterBoxes)
    val finalLetter = if (seg != null) {
        val segAt: (Int, Int) -> Float = { px, py -> seg.get(py * side + px) }
        val lumaAt: (Int, Int) -> Float = { px, py ->
            val idx = py * side + px
            flat[idx] * 0.299f + flat[plane + idx] * 0.587f + flat[plane2 + idx] * 0.114f
        }
        nmsLetter.flatMap { splitDoubleLobe(it, side, segAt, lumaAt) }
    } else {
        nmsLetter
    }
    val boxes = mutableListOf<Box>()
    for (lb in finalLetter) {
        val box = mapLetterboxBoxToRegion(lb, region, scale, left, top, srcW, srcH)
        if (box.width >= 6 && box.height >= 6) boxes.add(box)
    }
    return boxes
}

internal class ComicDetector(private val session: OrtSession) {
    private val side = SIDE
    private val plane = side * side
    private val buffer = Onnx.floats(plane * 3)
    private val flat = FloatArray(plane * 3)
    private val padVal = PAD_GRAY / 255f

    fun detect(region: Box, w: Int, h: Int, rowReader: (Int, IntArray) -> Unit): List<Box> {
        val pixels = IntArray(w * h)
        val row = IntArray(w)
        for (y in 0 until h) {
            rowReader(y, row)
            System.arraycopy(row, 0, pixels, y * w, w)
        }
        return detectPixels(region, pixels, w, h)
    }

    fun detectPixels(region: Box, pixels: IntArray, w: Int, h: Int): List<Box> {
        val lb = computeLetterbox(w, h, side)
        fillBilinearLetterbox(pixels, w, h, lb.scale, lb.left, lb.top, flat, side, padVal)
        return runInference(region, lb.scale, lb.left, lb.top, w, h)
    }

    /**
     * Fast native-scaled letterbox path: accepts a pre-scaled 1024x1024 ARGB_8888 letterbox pixel buffer
     * (e.g. rendered by Android Skia Canvas with FILTER_BITMAP_FLAG) and converts it to planar CHW floats
     * without running the Kotlin bilinear interpolation loop.
     */
    fun detectScaledLetterbox(
        region: Box,
        letterboxPixels1024: IntArray,
        scale: Float,
        left: Float,
        top: Float,
        srcW: Int,
        srcH: Int
    ): List<Box> {
        require(letterboxPixels1024.size >= plane) { "Expected at least $plane pixels for ${side}x${side} letterbox" }
        packLetterboxPixels(letterboxPixels1024, flat, side)
        return runInference(region, scale, left, top, srcW, srcH)
    }

    private fun runInference(
        region: Box,
        scale: Float,
        left: Float,
        top: Float,
        srcW: Int,
        srcH: Int
    ): List<Box> {
        buffer.clear()
        buffer.put(flat)
        buffer.rewind()
        return Onnx.image(buffer, side).use { input ->
            Onnx.shrinkCpuArenaRunOptions().use { runOptions ->
                session.run(mapOf("images" to input), setOf("blk", "seg"), runOptions).use { output ->
                    val det = (output.get("blk").orElse(null) as? OnnxTensor)?.floatBuffer
                        ?: (output[0] as OnnxTensor).floatBuffer
                    val seg = (output.get("seg").orElse(null) as? OnnxTensor)?.floatBuffer
                    decodeComicDetections(det, seg, flat, side, region, scale, left, top, srcW, srcH)
                }
            }
        }
    }

    companion object {
        const val SIDE = 1024
        const val PAD_GRAY = 114
    }
}

internal class JapaneseOcr(
    folder: File, private val encoder: OrtSession, decoder: OrtSession
) {
    private val vocab = File(folder, "vocab.txt").readLines()
    private val greedy = Onnx.Greedy(decoder, 6144, 160)
    private val pixels = Onnx.floats(SIDE * SIDE * 3)
    private val flat = FloatArray(SIDE * SIDE * 3)

    suspend fun read(colors: IntArray): String {
        val size = SIDE * SIDE
        val size2 = size * 2
        for (i in colors.indices) {
            val p = colors[i]
            val grey = ((p ushr 16 and 255) * 0.299f + (p ushr 8 and 255) * 0.587f + (p and 255) * 0.114f) / 127.5f - 1f
            flat[i] = grey
            flat[size + i] = grey
            flat[size2 + i] = grey
        }
        pixels.clear()
        pixels.put(flat)
        pixels.rewind()
        return Onnx.image(pixels, SIDE).use { input ->
            encoder.run(mapOf("pixel_values" to input)).use { output ->
                val hidden = output[0] as OnnxTensor
                val ids = greedy.decode(mapOf("encoder_hidden_states" to hidden), longArrayOf(2), 3)
                val raw = ids.filter { it in 5 until vocab.size }
                    .joinToString("") { vocab[it].removePrefix("##") }
                cleanOcrText(raw, "ja")
            }
        }
    }

    companion object {
        const val SIDE = 224
    }
}

