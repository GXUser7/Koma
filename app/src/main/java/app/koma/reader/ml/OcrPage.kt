package app.koma.reader.ml

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import com.google.android.gms.common.moduleinstall.InstallStatusListener
import com.google.android.gms.common.moduleinstall.ModuleInstall
import com.google.android.gms.common.moduleinstall.ModuleInstallRequest
import com.google.android.gms.common.moduleinstall.ModuleInstallStatusUpdate.InstallState
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Staged Burst-OCR runner:
 * - For JA (`japanese != null`): loads ComicDetector once across a burst of pages, closes it,
 *   then runs Manga-OCR (`encoder_int8` + `decoder_int8`) with disk-cached `.ort` graphs.
 * - For EN/KO/ZH (`japanese == null`): runs cached ML Kit TextRecognizer DIRECTLY once per page
 *   on a fixed 1600x1600 canvas (skipping the 95 MB CPU ComicDetector completely for 5-15x speedup
 *   and zero XNNPACK interpreter rebuilds).
 * - Giant webtoons stream bounded tiles via BitmapRegionDecoder so 20,000px strips never OOM.
 */
internal class OcrPage(
    private val app: Context,
    private val detectorDir: File?,
    private val japanese: File?,
    private val language: String
) : AutoCloseable {
    private var detection = if (detectorDir != null) {
        Onnx.open(
            File(detectorDir, "comic-text-detector.onnx"),
            cacheDir = app.cacheDir
        )
    } else {
        null
    }
    private var released = false

    private class DetectedScan(
        val file: File,
        val width: Int,
        val height: Int,
        val boxes: List<Box>,
        val colors: IntArray?,
        val isNormal: Boolean
    )

    private data class CanvasPlacement(
        val scale: Float,
        val offsetX: Float,
        val offsetY: Float
    )

    suspend fun scan(
        file: File,
        onProgress: ((stage: String, done: Int, total: Int) -> Unit)? = null
    ): TranslatedPage = scanBurst(listOf(file), onProgress = onProgress).single()

    @Suppress("DEPRECATION")
    suspend fun scanBurst(
        files: List<File>,
        onPageReady: (suspend (index: Int, page: TranslatedPage) -> Unit)? = null,
        onProgress: ((stage: String, done: Int, total: Int) -> Unit)? = null
    ): List<TranslatedPage> {
        if (files.isEmpty()) return emptyList()
        val filterPaint = Paint(Paint.FILTER_BITMAP_FLAG)

        // Fast direct ML Kit path for EN/KO/ZH: skip the 95 MB FP32 CPU ComicDetector completely!
        if (japanese == null && detection == null) {
            return scanMlKitDirectBurst(
                files = files,
                filterPaint = filterPaint,
                onPageReady = onPageReady,
                onProgress = onProgress
            )
        }

        // Keep the single decoded bitmap across Pass 1 -> Pass 2 for 1-page Reader scans to avoid a 2nd disk decode.
        var keptSinglePageBitmap: Bitmap? = null
        val detected = ArrayList<DetectedScan>(files.size)

        try {
            // Pass 1: Detect boxes for all pages in the burst using ONE ComicDetector session + reusable 1024x1024 Skia canvas.
            val letterboxBitmap = Bitmap.createBitmap(
                ComicDetector.SIDE, ComicDetector.SIDE, Bitmap.Config.ARGB_8888
            )
            val letterboxCanvas = Canvas(letterboxBitmap)
            val letterboxPixels = IntArray(ComicDetector.SIDE * ComicDetector.SIDE)
            try {
                val detector = ComicDetector(requireNotNull(detection) { "ComicDetector session not initialized" })
                for ((fileIdx, file) in files.withIndex()) {
                    currentCoroutineContext().ensureActive()
                    onProgress?.invoke("detect", fileIdx, files.size)
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFile(file.path, bounds)
                    if (isNormalPage(bounds.outWidth, bounds.outHeight)) {
                        val pageBitmap = decodeFullPage(file)
                        var keep = false
                        try {
                            val boxes = detectFromBitmap(
                                detector, pageBitmap, letterboxBitmap, letterboxCanvas, letterboxPixels, filterPaint
                            )
                            val colors = IntArray(boxes.size) { edgeColorFromBitmap(pageBitmap, boxes[it]) }
                            detected.add(
                                DetectedScan(
                                    file = file,
                                    width = pageBitmap.width,
                                    height = pageBitmap.height,
                                    boxes = boxes,
                                    colors = colors,
                                    isNormal = true
                                )
                            )
                            if (files.size == 1 && boxes.isNotEmpty()) {
                                keptSinglePageBitmap = pageBitmap
                                keep = true
                            }
                        } finally {
                            if (!keep) pageBitmap.recycle()
                        }
                    } else {
                        val source = requireNotNull(BitmapRegionDecoder.newInstance(file.path, false)) {
                            "Формат страницы не поддерживается"
                        }
                        try {
                            val boxes = detectFromRegionDecoder(
                                detector, source, letterboxBitmap, letterboxCanvas, letterboxPixels, filterPaint
                            )
                            detected.add(
                                DetectedScan(
                                    file = file,
                                    width = source.width,
                                    height = source.height,
                                    boxes = boxes,
                                    colors = null,
                                    isNormal = false
                                )
                            )
                        } finally {
                            source.recycle()
                        }
                    }
                }
            } finally {
                letterboxBitmap.recycle()
                // Free 95 MB detector before opening 134 MB Manga-OCR or running ML Kit.
                close()
            }

            // Pass 2: Recognize all bubbles across the burst.
            val results = ArrayList<TranslatedPage>(detected.size)
            val hasAnyBoxes = detected.any { it.boxes.isNotEmpty() }
            if (!hasAnyBoxes) {
                for ((idx, scan) in detected.withIndex()) {
                    val page = TranslatedPage(scan.width, scan.height, language, emptyList())
                    results.add(page)
                    onPageReady?.invoke(idx, page)
                }
                return results
            }

            fun takePageBitmap(idx: Int, file: File): Bitmap {
                if (idx == 0) {
                    val kept = keptSinglePageBitmap
                    if (kept != null) {
                        keptSinglePageBitmap = null
                        return kept
                    }
                }
                return decodeFullPage(file)
            }

            if (japanese != null) {
                recognizeJapaneseBurst(
                    detected = detected,
                    filterPaint = filterPaint,
                    takePageBitmap = ::takePageBitmap,
                    results = results,
                    onPageReady = onPageReady,
                    onProgress = onProgress
                )
            } else {
                recognizeMlKitBurst(
                    detected = detected,
                    filterPaint = filterPaint,
                    takePageBitmap = ::takePageBitmap,
                    results = results,
                    onPageReady = onPageReady,
                    onProgress = onProgress
                )
            }
            return results
        } finally {
            keptSinglePageBitmap?.recycle()
            keptSinglePageBitmap = null
        }
    }

    @Suppress("DEPRECATION")
    private suspend fun recognizeJapaneseBurst(
        detected: List<DetectedScan>,
        filterPaint: Paint,
        takePageBitmap: (Int, File) -> Bitmap,
        results: MutableList<TranslatedPage>,
        onPageReady: (suspend (index: Int, page: TranslatedPage) -> Unit)?,
        onProgress: ((stage: String, done: Int, total: Int) -> Unit)?
    ) {
        val jaDir = requireNotNull(japanese)
        Onnx.open(File(jaDir, "encoder_int8.onnx"), cacheDir = app.cacheDir).use { encoder ->
            Onnx.open(File(jaDir, "decoder_int8.onnx"), cacheDir = app.cacheDir).use { decoder ->
                val ocr = JapaneseOcr(jaDir, encoder, decoder)
                val side = JapaneseOcr.SIDE
                val scaled224 = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
                val canvas224 = Canvas(scaled224)
                val pixels = IntArray(side * side)
                val dstRect = Rect(0, 0, side, side)
                try {
                    for ((idx, scan) in detected.withIndex()) {
                        currentCoroutineContext().ensureActive()
                        if (scan.boxes.isEmpty()) {
                            val page = TranslatedPage(scan.width, scan.height, language, emptyList())
                            results.add(page)
                            onPageReady?.invoke(idx, page)
                            continue
                        }
                        val bubbles = mutableListOf<SpeechBubble>()
                        val width = scan.width.toFloat()
                        val height = scan.height.toFloat()
                        val totalBoxes = scan.boxes.size
                        if (scan.isNormal) {
                            val pageBitmap = takePageBitmap(idx, scan.file)
                            try {
                                for ((boxIdx, box) in scan.boxes.withIndex()) {
                                    currentCoroutineContext().ensureActive()
                                    onProgress?.invoke("ocr", boxIdx + 1, totalBoxes)
                                    val srcRect = clampedRect(box, pageBitmap.width, pageBitmap.height) ?: continue
                                    canvas224.drawColor(Color.WHITE)
                                    canvas224.drawBitmap(pageBitmap, srcRect, dstRect, filterPaint)
                                    scaled224.getPixels(pixels, 0, side, 0, 0, side, side)
                                    val text = ocr.read(pixels).trim()
                                    if (text.isNotEmpty()) {
                                        val color = scan.colors?.getOrNull(boxIdx) ?: edgeColorFromBitmap(pageBitmap, box)
                                        bubbles.add(
                                            SpeechBubble(
                                                bubbles.size,
                                                box.x0 / width, box.y0 / height,
                                                box.x1 / width, box.y1 / height,
                                                color, text
                                            )
                                        )
                                    }
                                }
                            } finally {
                                pageBitmap.recycle()
                            }
                        } else {
                            val source = requireNotNull(BitmapRegionDecoder.newInstance(scan.file.path, false)) {
                                "Формат страницы не поддерживается"
                            }
                            try {
                                for ((boxIdx, box) in scan.boxes.withIndex()) {
                                    currentCoroutineContext().ensureActive()
                                    onProgress?.invoke("ocr", boxIdx + 1, totalBoxes)
                                    source.withTile(box) { crop ->
                                        canvas224.drawColor(Color.WHITE)
                                        canvas224.drawBitmap(
                                            crop,
                                            Rect(0, 0, crop.width, crop.height),
                                            dstRect,
                                            filterPaint
                                        )
                                        scaled224.getPixels(pixels, 0, side, 0, 0, side, side)
                                        val text = ocr.read(pixels).trim()
                                        if (text.isNotEmpty()) {
                                            bubbles.add(
                                                SpeechBubble(
                                                    bubbles.size,
                                                    box.x0 / width, box.y0 / height,
                                                    box.x1 / width, box.y1 / height,
                                                    edgeColor(crop.width, crop.height, crop::getPixel), text
                                                )
                                            )
                                        }
                                    }
                                }
                            } finally {
                                source.recycle()
                            }
                        }
                        val page = TranslatedPage(scan.width, scan.height, language, bubbles)
                        results.add(page)
                        onPageReady?.invoke(idx, page)
                    }
                } finally {
                    scaled224.recycle()
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private suspend fun recognizeMlKitBurst(
        detected: List<DetectedScan>,
        filterPaint: Paint,
        takePageBitmap: (Int, File) -> Bitmap,
        results: MutableList<TranslatedPage>,
        onPageReady: (suspend (index: Int, page: TranslatedPage) -> Unit)?,
        onProgress: ((stage: String, done: Int, total: Int) -> Unit)?
    ) {
        val (script, recognizer) = acquireRecognizer(language)
        var pageCanvasBitmap: Bitmap? = null
        try {
            val canvasBitmap = Bitmap.createBitmap(MLKIT_CANVAS_SIDE, MLKIT_CANVAS_SIDE, Bitmap.Config.ARGB_8888)
            pageCanvasBitmap = canvasBitmap
            val pageCanvas = Canvas(canvasBitmap)

            // Batched missed-bubble fallback on the EXACT SAME 1600x1600 canvas (1x1 / 1x2 / 2x2 grid)
            // so ML Kit never sees changing input WxH and never rebuilds its XNNPACK TFLite interpreter.
            suspend fun recognizeFallbackBatch(
                items: List<Pair<Bitmap, Rect>>
            ): List<String> {
                if (items.isEmpty()) return emptyList()
                val out = ArrayList<String>(items.size)
                val fullCanvasRegion = Box(0, 0, MLKIT_CANVAS_SIDE, MLKIT_CANVAS_SIDE)
                val identityPlacement = CanvasPlacement(1f, 0f, 0f)
                for (chunk in items.chunked(4)) {
                    currentCoroutineContext().ensureActive()
                    val cols = if (chunk.size <= 2) 1 else 2
                    val rows = if (chunk.size == 1) 1 else 2
                    val cellW = MLKIT_CANVAS_SIDE / cols
                    val cellH = MLKIT_CANVAS_SIDE / rows
                    val pad = if (chunk.size == 1) 80 else 48
                    val availW = (cellW - pad * 2).coerceAtLeast(1)
                    val availH = (cellH - pad * 2).coerceAtLeast(1)
                    pageCanvas.drawColor(Color.WHITE)
                    val cellBoxes = ArrayList<Box>(chunk.size)
                    for ((pos, pair) in chunk.withIndex()) {
                        val (srcBmp, srcRect) = pair
                        val col = pos % cols
                        val row = pos / cols
                        val cx0 = col * cellW
                        val cy0 = row * cellH
                        val srcW = srcRect.width().coerceAtLeast(1)
                        val srcH = srcRect.height().coerceAtLeast(1)
                        val scale = minOf(
                            MLKIT_FALLBACK_MAX_SCALE,
                            availW.toFloat() / srcW,
                            availH.toFloat() / srcH
                        )
                        val dstW = srcW * scale
                        val dstH = srcH * scale
                        val ox = cx0 + (cellW - dstW) / 2f
                        val oy = cy0 + (cellH - dstH) / 2f
                        pageCanvas.drawBitmap(srcBmp, srcRect, RectF(ox, oy, ox + dstW, oy + dstH), filterPaint)
                        val gutter = if (chunk.size == 1) 0 else 16
                        cellBoxes.add(Box(cx0 + gutter, cy0 + gutter, cx0 + cellW - gutter, cy0 + cellH - gutter))
                    }
                    // ML Kit retains the bitmap until its Task completes, including after user cancellation.
                    val visionText = withContext(NonCancellable) {
                        recognizer.process(InputImage.fromBitmap(canvasBitmap, 0)).await()
                    }
                    val lines = extractMlKitLines(
                        visionText = visionText,
                        region = fullCanvasRegion,
                        srcW = MLKIT_CANVAS_SIDE,
                        srcH = MLKIT_CANVAS_SIDE,
                        placement = identityPlacement
                    )
                    out.addAll(matchMlKitLinesToBubbles(cellBoxes, lines, language, marginPx = 12))
                }
                return out
            }

            ensureRecognizerInstalled(script, recognizer)
            for ((idx, scan) in detected.withIndex()) {
                currentCoroutineContext().ensureActive()
                if (scan.boxes.isEmpty()) {
                    val page = TranslatedPage(scan.width, scan.height, language, emptyList())
                    results.add(page)
                    onPageReady?.invoke(idx, page)
                    continue
                }
                val totalBoxes = scan.boxes.size
                onProgress?.invoke("ocr", 0, totalBoxes)
                val width = scan.width.toFloat()
                val height = scan.height.toFloat()
                val bubbles = mutableListOf<SpeechBubble>()

                if (scan.isNormal) {
                    val pageBitmap = takePageBitmap(idx, scan.file)
                    try {
                        val fullRect = Rect(0, 0, pageBitmap.width, pageBitmap.height)
                        val placement = drawIntoFixedCanvas(
                            canvas = pageCanvas,
                            canvasSide = MLKIT_CANVAS_SIDE,
                            pad = MLKIT_PAGE_PAD,
                            maxScale = MLKIT_PAGE_MAX_SCALE,
                            source = pageBitmap,
                            srcRect = fullRect,
                            paint = filterPaint
                        )
                        val visionText = withContext(NonCancellable) {
                            recognizer.process(InputImage.fromBitmap(canvasBitmap, 0)).await()
                        }
                        val lines = extractMlKitLines(
                            visionText = visionText,
                            region = Box(0, 0, scan.width, scan.height),
                            srcW = pageBitmap.width,
                            srcH = pageBitmap.height,
                            placement = placement
                        )
                        val matched = matchMlKitLinesToBubbles(scan.boxes, lines, language).toMutableList()
                        val missedIndices = mutableListOf<Int>()
                        val missedItems = mutableListOf<Pair<Bitmap, Rect>>()
                        for ((boxIdx, box) in scan.boxes.withIndex()) {
                            if (matched[boxIdx].isEmpty()) {
                                val srcRect = clampedRect(box, pageBitmap.width, pageBitmap.height) ?: continue
                                missedIndices.add(boxIdx)
                                missedItems.add(pageBitmap to srcRect)
                            }
                        }
                        if (missedItems.isNotEmpty()) {
                            val recovered = recognizeFallbackBatch(missedItems)
                            for ((pos, boxIdx) in missedIndices.withIndex()) {
                                matched[boxIdx] = recovered[pos]
                            }
                        }
                        onProgress?.invoke("ocr", totalBoxes, totalBoxes)
                        for ((boxIdx, box) in scan.boxes.withIndex()) {
                            val text = matched[boxIdx].trim()
                            if (text.isNotEmpty()) {
                                val color = scan.colors?.getOrNull(boxIdx) ?: edgeColorFromBitmap(pageBitmap, box)
                                bubbles.add(
                                    SpeechBubble(
                                        bubbles.size,
                                        box.x0 / width, box.y0 / height,
                                        box.x1 / width, box.y1 / height,
                                        color, text
                                    )
                                )
                            }
                        }
                    } finally {
                        pageBitmap.recycle()
                    }
                } else {
                    // Tall webtoon: assign each bubble to its single best overlapping tile to avoid duplicate lines.
                    val source = requireNotNull(BitmapRegionDecoder.newInstance(scan.file.path, false)) {
                        "Формат страницы не поддерживается"
                    }
                    try {
                        val pageTiles = tiles(scan.width, scan.height)
                        val tileToIndices = LinkedHashMap<Int, MutableList<Int>>()
                        for ((boxIdx, box) in scan.boxes.withIndex()) {
                            val bestTileIdx = selectBestTileForBox(box, pageTiles)
                            tileToIndices.getOrPut(bestTileIdx) { mutableListOf() }.add(boxIdx)
                        }
                        val matched = Array(scan.boxes.size) { "" }
                        val colors = IntArray(scan.boxes.size) { Color.WHITE }
                        var processedCount = 0
                        for ((tileIdx, indices) in tileToIndices) {
                            currentCoroutineContext().ensureActive()
                            val tile = pageTiles[tileIdx]
                            source.withTile(tile) { tileBitmap ->
                                val tileRect = Rect(0, 0, tileBitmap.width, tileBitmap.height)
                                val placement = drawIntoFixedCanvas(
                                    canvas = pageCanvas,
                                    canvasSide = MLKIT_CANVAS_SIDE,
                                    pad = MLKIT_PAGE_PAD,
                                    maxScale = MLKIT_PAGE_MAX_SCALE,
                                    source = tileBitmap,
                                    srcRect = tileRect,
                                    paint = filterPaint
                                )
                                val visionText = withContext(NonCancellable) {
                                    recognizer.process(InputImage.fromBitmap(canvasBitmap, 0)).await()
                                }
                                val tileLines = extractMlKitLines(
                                    visionText = visionText,
                                    region = tile,
                                    srcW = tileBitmap.width,
                                    srcH = tileBitmap.height,
                                    placement = placement
                                )
                                val tileBoxes = indices.map { scan.boxes[it] }
                                val tileMatched = matchMlKitLinesToBubbles(tileBoxes, tileLines, language)
                                val inTileMissedIndices = mutableListOf<Int>()
                                val inTileMissedItems = mutableListOf<Pair<Bitmap, Rect>>()
                                val outTileMissedIndices = mutableListOf<Int>()
                                for ((pos, origIdx) in indices.withIndex()) {
                                    val box = scan.boxes[origIdx]
                                    val insideTile = box.x0 >= tile.x0 && box.y0 >= tile.y0 &&
                                        box.x1 <= tile.x1 && box.y1 <= tile.y1
                                    val localRect = if (insideTile) {
                                        val sx = tileBitmap.width.toFloat() / tile.width.coerceAtLeast(1)
                                        val sy = tileBitmap.height.toFloat() / tile.height.coerceAtLeast(1)
                                        val localBox = Box(
                                            ((box.x0 - tile.x0) * sx).toInt(),
                                            ((box.y0 - tile.y0) * sy).toInt(),
                                            ((box.x1 - tile.x0) * sx).roundToInt(),
                                            ((box.y1 - tile.y0) * sy).roundToInt()
                                        )
                                        clampedRect(localBox, tileBitmap.width, tileBitmap.height)
                                    } else {
                                        null
                                    }
                                    if (localRect != null) {
                                        colors[origIdx] = edgeColorFromRect(tileBitmap, localRect)
                                    } else {
                                        source.withTile(box) { crop ->
                                            colors[origIdx] = edgeColor(crop.width, crop.height, crop::getPixel)
                                        }
                                    }
                                    val initial = tileMatched[pos]
                                    if (initial.isNotEmpty()) {
                                        matched[origIdx] = initial
                                    } else if (localRect != null && tileBitmap.width == tile.width) {
                                        inTileMissedIndices.add(origIdx)
                                        inTileMissedItems.add(tileBitmap to localRect)
                                    } else {
                                        outTileMissedIndices.add(origIdx)
                                    }
                                    processedCount++
                                }
                                if (inTileMissedItems.isNotEmpty()) {
                                    val recovered = recognizeFallbackBatch(inTileMissedItems)
                                    for ((pos, origIdx) in inTileMissedIndices.withIndex()) {
                                        matched[origIdx] = recovered[pos]
                                    }
                                }
                                for (origIdx in outTileMissedIndices) {
                                    currentCoroutineContext().ensureActive()
                                    val box = scan.boxes[origIdx]
                                    source.withTile(box) { crop ->
                                        matched[origIdx] = recognizeFallbackBatch(
                                            listOf(crop to Rect(0, 0, crop.width, crop.height))
                                        ).single()
                                    }
                                }
                                onProgress?.invoke("ocr", processedCount, totalBoxes)
                            }
                        }
                        for ((boxIdx, box) in scan.boxes.withIndex()) {
                            val text = matched[boxIdx].trim()
                            if (text.isNotEmpty()) {
                                bubbles.add(
                                    SpeechBubble(
                                        bubbles.size,
                                        box.x0 / width, box.y0 / height,
                                        box.x1 / width, box.y1 / height,
                                        colors[boxIdx], text
                                    )
                                )
                            }
                        }
                    } finally {
                        source.recycle()
                    }
                }

                val page = TranslatedPage(scan.width, scan.height, language, bubbles)
                results.add(page)
                onPageReady?.invoke(idx, page)
            }
        } finally {
            pageCanvasBitmap?.recycle()
            releaseRecognizer()
        }
    }

    private fun selectBestTileForBox(box: Box, pageTiles: List<Box>): Int {
        val bcx = (box.x0 + box.x1) * 0.5f
        val bcy = (box.y0 + box.y1) * 0.5f
        var bestIdx = 0
        var bestContain = -1f
        var bestDist2 = Float.MAX_VALUE
        for (i in pageTiles.indices) {
            val t = pageTiles[i]
            val c = box.containedIn(t)
            val dx = (t.x0 + t.x1) * 0.5f - bcx
            val dy = (t.y0 + t.y1) * 0.5f - bcy
            val d2 = dx * dx + dy * dy
            if (c > bestContain + 1e-4f || (abs(c - bestContain) <= 1e-4f && d2 < bestDist2)) {
                bestIdx = i
                bestContain = c
                bestDist2 = d2
            }
        }
        return bestIdx
    }

    private fun drawIntoFixedCanvas(
        canvas: Canvas,
        canvasSide: Int,
        pad: Int,
        maxScale: Float,
        source: Bitmap,
        srcRect: Rect,
        paint: Paint
    ): CanvasPlacement {
        val srcW = srcRect.width().coerceAtLeast(1)
        val srcH = srcRect.height().coerceAtLeast(1)
        val avail = (canvasSide - pad * 2).coerceAtLeast(1)
        val scale = minOf(maxScale, avail.toFloat() / maxOf(srcW, srcH))
        val dstW = srcW * scale
        val dstH = srcH * scale
        val offsetX = (canvasSide - dstW) / 2f
        val offsetY = (canvasSide - dstH) / 2f
        canvas.drawColor(Color.WHITE)
        canvas.drawBitmap(source, srcRect, RectF(offsetX, offsetY, offsetX + dstW, offsetY + dstH), paint)
        return CanvasPlacement(scale, offsetX, offsetY)
    }

    private fun extractMlKitLines(
        visionText: Text,
        region: Box,
        srcW: Int,
        srcH: Int,
        placement: CanvasPlacement
    ): List<OcrTextLine> {
        val invScale = 1f / placement.scale
        val scaleX = invScale * region.width / srcW.coerceAtLeast(1)
        val scaleY = invScale * region.height / srcH.coerceAtLeast(1)
        fun mapRect(r: Rect): Box? {
            val x0 = region.x0 + ((r.left - placement.offsetX) * scaleX).roundToInt().coerceIn(0, region.width)
            val y0 = region.y0 + ((r.top - placement.offsetY) * scaleY).roundToInt().coerceIn(0, region.height)
            val x1 = region.x0 + ((r.right - placement.offsetX) * scaleX).roundToInt().coerceIn(0, region.width)
            val y1 = region.y0 + ((r.bottom - placement.offsetY) * scaleY).roundToInt().coerceIn(0, region.height)
            return if (x1 > x0 && y1 > y0) Box(x0, y0, x1, y1) else null
        }
        val out = mutableListOf<OcrTextLine>()
        for (block in visionText.textBlocks) {
            for (line in block.lines) {
                val lineRect = line.boundingBox ?: continue
                val lineBox = mapRect(lineRect) ?: continue
                val lineText = line.text.trim()
                if (lineText.isEmpty()) continue
                val elements = ArrayList<OcrTextElement>(line.elements.size)
                for (el in line.elements) {
                    val elRect = el.boundingBox ?: continue
                    val elBox = mapRect(elRect) ?: continue
                    val elText = el.text.trim()
                    if (elText.isNotEmpty()) {
                        elements.add(OcrTextElement(elText, elBox))
                    }
                }
                out.add(OcrTextLine(lineText, lineBox, elements))
            }
        }
        return out
    }

    // Sideloaded APKs do not benefit from install-time Play Store prefetch.
    // Wait for the module before scanning so a pending download cannot cache empty OCR.
    private suspend fun ensureRecognizerInstalled(script: String, recognizer: TextRecognizer) {
        if (synchronized(recognizerLock) { script in installedScripts && cachedRecognizers[script] === recognizer }) {
            return
        }
        val installer = ModuleInstall.getClient(app)
        if (installer.areModulesAvailable(recognizer).await().areModulesAvailable()) {
            synchronized(recognizerLock) {
                if (cachedRecognizers[script] === recognizer) installedScripts.add(script)
            }
            return
        }
        val installed = CompletableDeferred<Unit>()
        val listener = InstallStatusListener { update ->
            when (update.installState) {
                InstallState.STATE_COMPLETED -> installed.complete(Unit)
                InstallState.STATE_CANCELED, InstallState.STATE_FAILED ->
                    installed.completeExceptionally(IOException("Ошибка модуля OCR · ${update.errorCode}"))
            }
        }
        val request = ModuleInstallRequest.newBuilder().addApi(recognizer).setListener(listener).build()
        try {
            val result = installer.installModules(request).await()
            if (!result.areModulesAlreadyInstalled()) {
                withTimeoutOrNull(300_000L) { installed.await() }
                    ?: throw IOException("Google Play ещё загружает OCR · повтори позже")
            }
            synchronized(recognizerLock) {
                if (cachedRecognizers[script] === recognizer) installedScripts.add(script)
            }
        } finally {
            installer.unregisterListener(listener)
        }
    }

    private suspend fun detectFromBitmap(
        detector: ComicDetector,
        pageBitmap: Bitmap,
        letterboxBitmap: Bitmap,
        letterboxCanvas: Canvas,
        letterboxPixels: IntArray,
        filterPaint: Paint
    ): List<Box> {
        val all = mutableListOf<Box>()
        val srcRect = Rect()
        val dstRect = RectF()
        for (tile in tiles(pageBitmap.width, pageBitmap.height)) {
            currentCoroutineContext().ensureActive()
            val srcW = tile.width
            val srcH = tile.height
            val lb = computeLetterbox(srcW, srcH, ComicDetector.SIDE)
            srcRect.set(tile.x0, tile.y0, tile.x1, tile.y1)
            dstRect.set(lb.left, lb.top, lb.right, lb.bottom)
            letterboxCanvas.drawColor(DETECTOR_PAD_COLOR)
            letterboxCanvas.drawBitmap(pageBitmap, srcRect, dstRect, filterPaint)
            letterboxBitmap.getPixels(
                letterboxPixels, 0, ComicDetector.SIDE, 0, 0, ComicDetector.SIDE, ComicDetector.SIDE
            )
            all.addAll(
                detector.detectScaledLetterbox(tile, letterboxPixels, lb.scale, lb.left, lb.top, srcW, srcH)
            )
        }
        return readingOrder(all, rtl = language == "ja")
    }

    private suspend fun detectFromRegionDecoder(
        detector: ComicDetector,
        source: BitmapRegionDecoder,
        letterboxBitmap: Bitmap,
        letterboxCanvas: Canvas,
        letterboxPixels: IntArray,
        filterPaint: Paint
    ): List<Box> {
        val all = mutableListOf<Box>()
        val srcRect = Rect()
        val dstRect = RectF()
        for (tile in tiles(source.width, source.height)) {
            currentCoroutineContext().ensureActive()
            source.withTile(tile) { bitmap ->
                val lb = computeLetterbox(bitmap.width, bitmap.height, ComicDetector.SIDE)
                srcRect.set(0, 0, bitmap.width, bitmap.height)
                dstRect.set(lb.left, lb.top, lb.right, lb.bottom)
                letterboxCanvas.drawColor(DETECTOR_PAD_COLOR)
                letterboxCanvas.drawBitmap(bitmap, srcRect, dstRect, filterPaint)
                letterboxBitmap.getPixels(
                    letterboxPixels, 0, ComicDetector.SIDE, 0, 0, ComicDetector.SIDE, ComicDetector.SIDE
                )
                all.addAll(
                    detector.detectScaledLetterbox(
                        tile, letterboxPixels, lb.scale, lb.left, lb.top, bitmap.width, bitmap.height
                    )
                )
            }
        }
        return readingOrder(all, rtl = language == "ja")
    }

    private fun decodeFullPage(file: File): Bitmap {
        val options = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inScaled = false
        }
        return requireNotNull(BitmapFactory.decodeFile(file.path, options)) {
            "Формат страницы не поддерживается"
        }
    }

    private fun clampedRect(box: Box, maxW: Int, maxH: Int): Rect? {
        if (maxW <= 0 || maxH <= 0) return null
        val l = box.x0.coerceIn(0, maxW - 1)
        val t = box.y0.coerceIn(0, maxH - 1)
        val r = box.x1.coerceIn(l + 1, maxW)
        val b = box.y1.coerceIn(t + 1, maxH)
        return if (r > l && b > t) Rect(l, t, r, b) else null
    }

    private fun edgeColorFromBitmap(bitmap: Bitmap, box: Box): Int {
        val rect = clampedRect(box, bitmap.width, bitmap.height) ?: return Color.WHITE
        return edgeColorFromRect(bitmap, rect)
    }

    private fun edgeColorFromRect(bitmap: Bitmap, rect: Rect): Int {
        val x0 = rect.left
        val y0 = rect.top
        return edgeColor(rect.width(), rect.height()) { dx, dy -> bitmap.getPixel(x0 + dx, y0 + dy) }
    }

    /**
     * Direct full-page / full-tile ML Kit OCR for EN/KO/ZH: skips the 95 MB CPU ComicDetector CNN
     * completely, using ML Kit's own layout detector on a fixed 1600x1600 canvas (zero XNNPACK
     * interpreter rebuilds) and [buildMlKitDirectBubbles] for bubble clustering, padding & ordering.
     */
    @Suppress("DEPRECATION")
    private suspend fun scanMlKitDirectBurst(
        files: List<File>,
        filterPaint: Paint,
        onPageReady: (suspend (index: Int, page: TranslatedPage) -> Unit)?,
        onProgress: ((stage: String, done: Int, total: Int) -> Unit)?
    ): List<TranslatedPage> {
        val (script, recognizer) = acquireRecognizer(language)
        var pageCanvasBitmap: Bitmap? = null
        val results = ArrayList<TranslatedPage>(files.size)
        try {
            ensureRecognizerInstalled(script, recognizer)
            val canvasBitmap = Bitmap.createBitmap(MLKIT_CANVAS_SIDE, MLKIT_CANVAS_SIDE, Bitmap.Config.ARGB_8888)
            pageCanvasBitmap = canvasBitmap
            val pageCanvas = Canvas(canvasBitmap)

            for ((idx, file) in files.withIndex()) {
                currentCoroutineContext().ensureActive()
                onProgress?.invoke("detect", idx, files.size)
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(file.path, bounds)
                val page: TranslatedPage = if (isNormalPage(bounds.outWidth, bounds.outHeight)) {
                    val pageBitmap = decodeFullPage(file)
                    try {
                        val pageW = pageBitmap.width
                        val pageH = pageBitmap.height
                        val placement = drawIntoFixedCanvas(
                            canvas = pageCanvas,
                            canvasSide = MLKIT_CANVAS_SIDE,
                            pad = MLKIT_PAGE_PAD,
                            maxScale = MLKIT_PAGE_MAX_SCALE,
                            source = pageBitmap,
                            srcRect = Rect(0, 0, pageW, pageH),
                            paint = filterPaint
                        )
                        val visionText = withContext(NonCancellable) {
                            recognizer.process(InputImage.fromBitmap(canvasBitmap, 0)).await()
                        }
                        val blocks = extractMlKitBlocks(
                            visionText = visionText,
                            region = Box(0, 0, pageW, pageH),
                            srcW = pageW,
                            srcH = pageH,
                            placement = placement,
                            sourceBitmap = pageBitmap
                        )
                        val direct = buildMlKitDirectBubbles(blocks, pageW, pageH, language)
                        onProgress?.invoke("ocr", direct.size, direct.size)
                        val wf = pageW.toFloat()
                        val hf = pageH.toFloat()
                        val bubbles = direct.mapIndexed { bubbleIdx, item ->
                            val color = edgeColorFromBitmap(pageBitmap, item.box)
                            SpeechBubble(
                                bubbleIdx,
                                item.box.x0 / wf, item.box.y0 / hf,
                                item.box.x1 / wf, item.box.y1 / hf,
                                color, item.text
                            )
                        }
                        TranslatedPage(pageW, pageH, language, bubbles)
                    } finally {
                        pageBitmap.recycle()
                    }
                } else {
                    val source = requireNotNull(BitmapRegionDecoder.newInstance(file.path, false)) {
                        "Формат страницы не поддерживается"
                    }
                    try {
                        val pageW = source.width
                        val pageH = source.height
                        val allBlocks = mutableListOf<OcrTextBlock>()
                        for (tile in tiles(pageW, pageH)) {
                            currentCoroutineContext().ensureActive()
                            source.withTile(tile) { tileBitmap ->
                                val placement = drawIntoFixedCanvas(
                                    canvas = pageCanvas,
                                    canvasSide = MLKIT_CANVAS_SIDE,
                                    pad = MLKIT_PAGE_PAD,
                                    maxScale = MLKIT_PAGE_MAX_SCALE,
                                    source = tileBitmap,
                                    srcRect = Rect(0, 0, tileBitmap.width, tileBitmap.height),
                                    paint = filterPaint
                                )
                                val visionText = withContext(NonCancellable) {
                                    recognizer.process(InputImage.fromBitmap(canvasBitmap, 0)).await()
                                }
                                allBlocks.addAll(
                                    extractMlKitBlocks(
                                        visionText = visionText,
                                        region = tile,
                                        srcW = tileBitmap.width,
                                        srcH = tileBitmap.height,
                                        placement = placement,
                                        sourceBitmap = tileBitmap
                                    )
                                )
                            }
                        }
                        val direct = buildMlKitDirectBubbles(allBlocks, pageW, pageH, language)
                        onProgress?.invoke("ocr", direct.size, direct.size)
                        val wf = pageW.toFloat()
                        val hf = pageH.toFloat()
                        val bubbles = direct.mapIndexed { bubbleIdx, item ->
                            var color = Color.WHITE
                            source.withTile(item.box) { crop ->
                                color = edgeColor(crop.width, crop.height, crop::getPixel)
                            }
                            SpeechBubble(
                                bubbleIdx,
                                item.box.x0 / wf, item.box.y0 / hf,
                                item.box.x1 / wf, item.box.y1 / hf,
                                color, item.text
                            )
                        }
                        TranslatedPage(pageW, pageH, language, bubbles)
                    } finally {
                        source.recycle()
                    }
                }
                results.add(page)
                onPageReady?.invoke(idx, page)
            }
            return results
        } finally {
            pageCanvasBitmap?.recycle()
            releaseRecognizer()
        }
    }

    /**
     * Measure dominant-color share along a thin 1-ring border around [localBox] in [bitmap] (0f..1f).
     * Works for ANY solid speech-bubble color (white, black, JoJo red/magenta/orange/peach) while
     * scoring low on textured artwork/crosshatching/flames behind SFX.
     */
    private fun borderUniformity(bitmap: Bitmap, localBox: Box): Float {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 2 || h <= 2) return 1f
        val pad = minOf(14, maxOf(4, minOf(localBox.width, localBox.height) / 4))
        val x0 = (localBox.x0 - pad).coerceIn(0, w - 1)
        val y0 = (localBox.y0 - pad).coerceIn(0, h - 1)
        val x1 = (localBox.x1 + pad).coerceIn(x0, w - 1)
        val y1 = (localBox.y1 + pad).coerceIn(y0, h - 1)
        val samples = IntArray(32)
        var n = 0
        for (k in 0 until 8) {
            val tx = x0 + (x1 - x0) * k / 7
            val ty = y0 + (y1 - y0) * k / 7
            samples[n++] = bitmap.getPixel(tx, y0)
            samples[n++] = bitmap.getPixel(tx, y1)
            samples[n++] = bitmap.getPixel(x0, ty)
            samples[n++] = bitmap.getPixel(x1, ty)
        }
        var bestCount = 0
        for (i in 0 until n) {
            val c = samples[i]
            val r = Color.red(c)
            val g = Color.green(c)
            val b = Color.blue(c)
            var close = 0
            for (j in 0 until n) {
                val o = samples[j]
                if (abs(r - Color.red(o)) <= 28 &&
                    abs(g - Color.green(o)) <= 28 &&
                    abs(b - Color.blue(o)) <= 28
                ) {
                    close++
                }
            }
            if (close > bestCount) bestCount = close
        }
        return bestCount.toFloat() / n
    }

    private fun extractMlKitBlocks(
        visionText: Text,
        region: Box,
        srcW: Int,
        srcH: Int,
        placement: CanvasPlacement,
        sourceBitmap: Bitmap? = null
    ): List<OcrTextBlock> {
        val invScale = 1f / placement.scale
        val scaleX = invScale * region.width / srcW.coerceAtLeast(1)
        val scaleY = invScale * region.height / srcH.coerceAtLeast(1)
        fun mapRect(r: Rect): Box? {
            val x0 = region.x0 + ((r.left - placement.offsetX) * scaleX).roundToInt().coerceIn(0, region.width)
            val y0 = region.y0 + ((r.top - placement.offsetY) * scaleY).roundToInt().coerceIn(0, region.height)
            val x1 = region.x0 + ((r.right - placement.offsetX) * scaleX).roundToInt().coerceIn(0, region.width)
            val y1 = region.y0 + ((r.bottom - placement.offsetY) * scaleY).roundToInt().coerceIn(0, region.height)
            return if (x1 > x0 && y1 > y0) Box(x0, y0, x1, y1) else null
        }
        val out = ArrayList<OcrTextBlock>(visionText.textBlocks.size)
        for (block in visionText.textBlocks) {
            val blockLines = ArrayList<OcrTextLine>(block.lines.size)
            for (line in block.lines) {
                val lineRect = line.boundingBox ?: continue
                val lineBox = mapRect(lineRect) ?: continue
                val lineText = line.text.trim()
                if (lineText.isEmpty()) continue
                val elements = ArrayList<OcrTextElement>(line.elements.size)
                for (el in line.elements) {
                    val elRect = el.boundingBox ?: continue
                    val elBox = mapRect(elRect) ?: continue
                    val elText = el.text.trim()
                    if (elText.isNotEmpty()) {
                        elements.add(OcrTextElement(elText, elBox))
                    }
                }
                val conf = line.confidence.takeIf { it.isFinite() && it >= 0f } ?: 1f
                val ang = line.angle.takeIf { it.isFinite() } ?: 0f
                blockLines.add(OcrTextLine(lineText, lineBox, elements, confidence = conf, angle = ang))
            }
            if (blockLines.isEmpty()) continue
            val blockBox = block.boundingBox?.let(::mapRect) ?: Box(
                blockLines.minOf { it.box.x0 },
                blockLines.minOf { it.box.y0 },
                blockLines.maxOf { it.box.x1 },
                blockLines.maxOf { it.box.y1 }
            )
            val unif = if (sourceBitmap != null) {
                val sx = sourceBitmap.width.toFloat() / region.width.coerceAtLeast(1)
                val sy = sourceBitmap.height.toFloat() / region.height.coerceAtLeast(1)
                val localBox = Box(
                    x0 = ((blockBox.x0 - region.x0) * sx).roundToInt(),
                    y0 = ((blockBox.y0 - region.y0) * sy).roundToInt(),
                    x1 = ((blockBox.x1 - region.x0) * sx).roundToInt(),
                    y1 = ((blockBox.y1 - region.y0) * sy).roundToInt()
                )
                borderUniformity(sourceBitmap, localBox)
            } else {
                1f
            }
            out.add(OcrTextBlock(blockBox, blockLines, bgUniformity = unif))
        }
        return out
    }

    override fun close() {
        if (!released) {
            released = true
            detection?.close()
            detection = null
        }
    }

    private inline fun BitmapRegionDecoder.withTile(box: Box, block: (Bitmap) -> Unit) {
        val options = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inSampleSize = 1
            while (maxOf(box.width, box.height) / inSampleSize > 2048) inSampleSize *= 2
        }
        val rect = Rect(box.x0, box.y0, box.x1, box.y1)
        val bitmap = requireNotNull(decodeRegion(rect, options)) { "Не удалось прочесть фрагмент страницы" }
        try {
            block(bitmap)
        } finally {
            bitmap.recycle()
        }
    }

    companion object {
        private const val MAX_NORMAL_PAGE_PIXELS = 6_500_000L
        private const val MAX_NORMAL_PAGE_EDGE = 3200
        private const val MLKIT_CANVAS_SIDE = 1600
        private const val MLKIT_PAGE_PAD = 16
        private const val MLKIT_PAGE_MAX_SCALE = 1.5f
        private const val MLKIT_FALLBACK_MAX_SCALE = 6.0f
        private val DETECTOR_PAD_COLOR =
            0xff000000.toInt() or (ComicDetector.PAD_GRAY shl 16) or (ComicDetector.PAD_GRAY shl 8) or ComicDetector.PAD_GRAY

        private val recognizerLock = Any()
        private val cachedRecognizers = HashMap<String, TextRecognizer>(3)
        private val installedScripts = HashSet<String>(3)
        private var activeRecognizerUses = 0
        private var pendingCloseAll = false

        private fun isNormalPage(width: Int, height: Int): Boolean =
            width > 0 && height > 0 &&
                width.toLong() * height.toLong() <= MAX_NORMAL_PAGE_PIXELS &&
                maxOf(width, height) <= MAX_NORMAL_PAGE_EDGE

        private fun recognizerScriptKey(language: String): String = when (language.lowercase().substringBefore('-')) {
            "ko" -> "ko"
            "zh" -> "zh"
            else -> "en"
        }

        private fun acquireRecognizer(language: String): Pair<String, TextRecognizer> {
            val script = recognizerScriptKey(language)
            val rec = synchronized(recognizerLock) {
                val client = cachedRecognizers.getOrPut(script) {
                    when (script) {
                        "ko" -> TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build())
                        "zh" -> TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
                        else -> TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
                    }
                }
                activeRecognizerUses++
                client
            }
            return script to rec
        }

        private fun releaseRecognizer() {
            val toClose: List<TextRecognizer> = synchronized(recognizerLock) {
                activeRecognizerUses = (activeRecognizerUses - 1).coerceAtLeast(0)
                if (activeRecognizerUses == 0 && pendingCloseAll) {
                    pendingCloseAll = false
                    installedScripts.clear()
                    val list = cachedRecognizers.values.toList()
                    cachedRecognizers.clear()
                    list
                } else {
                    emptyList()
                }
            }
            for (rec in toClose) {
                runCatching { rec.close() }
            }
        }

        /**
         * Release cached ML Kit TextRecognizer instances ONLY under urgent OS memory pressure
         * (TRIM_MEMORY_COMPLETE / onLowMemory), deferring safely if a scan is currently in flight.
         */
        fun closeCachedRecognizers() {
            val toClose: List<TextRecognizer> = synchronized(recognizerLock) {
                if (activeRecognizerUses > 0) {
                    pendingCloseAll = true
                    return
                }
                pendingCloseAll = false
                installedScripts.clear()
                val list = cachedRecognizers.values.toList()
                cachedRecognizers.clear()
                list
            }
            for (rec in toClose) {
                runCatching { rec.close() }
            }
        }
    }
}
