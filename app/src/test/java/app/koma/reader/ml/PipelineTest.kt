package app.koma.reader.ml

import android.os.PowerManager
import java.io.File
import java.nio.FloatBuffer
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test

class PipelineTest {
    private val lines = listOf(
        SpeechBubble(7, 0.6f, 0.1f, 0.8f, 0.3f, -1, "Hello"),
        SpeechBubble(19, 0.2f, 0.1f, 0.4f, 0.3f, -1, "Hi")
    )
    private val page = TranslatedPage(640, 900, "en", lines)

    @Test fun grammarAndJsonKeepOriginalIdsAndBounds() {
        val grammar = Batch.grammar(lines)
        assertTrue(grammar.contains("""ws ::= [ \t\n]{0,4}"""))
        assertTrue(grammar.contains(""" "\"id\"" ws ":" ws "7" """))
        assertTrue(grammar.contains(""" "\"id\"" ws ":" ws "19" """))
        assertTrue(grammar.contains("char{1,240}"))
        val reply = """[{"id":19,"ru":"Здравствуй!"},{"id":7,"ru":"Привет!"}]"""
        val result = Batch.parse(reply, lines)
        assertEquals(listOf(7, 19), result.map { it.id })
        assertEquals(listOf("Привет!", "Здравствуй!"), result.map { it.ru })
        assertEquals(lines.map { it.original }, result.map { it.original })
    }

    @Test fun parseStripsReasoningAndMarkdownFences() {
        val noisy = "<think>\nreasoning\n</think>\n```json\n[{\"id\":7,\"ru\":\"Привет!\"},{\"id\":19,\"ru\":\"Хай!\"}]\n```"
        val result = Batch.parse(noisy, lines)
        assertEquals(listOf("Привет!", "Хай!"), result.map { it.ru })
    }

    @Test fun promptFormattingGemma4HyMt3AndPlamo3AndLiteRt() {
        val jaLines = listOf(
            SpeechBubble(0, 0.8f, 0.1f, 0.9f, 0.3f, -1, "その時間"),
            SpeechBubble(1, 0.1f, 0.1f, 0.2f, 0.3f, -1, "わずか1分!!<script>")
        )
        val ctx = TranslationContext(
            mangaKey = "rawkuma:1",
            title = "Test Manga",
            genres = listOf("Action", "Drama"),
            glossary = listOf(GlossaryTerm("シェリダン", "Шеридан", "муж.")),
            previousLines = listOf("前のセリフ" to "Предыдущая реплика")
        )

        val gemmaSubPlan = Batch.plan(ModelFamily.GEMMA4_SUB, "ja", jaLines, ctx, isLiteRt = false)
        assertTrue(gemmaSubPlan.prefix.startsWith("<|turn>system\n"))
        assertTrue(gemmaSubPlan.prefix.endsWith("<turn|>\n"))
        assertFalse(gemmaSubPlan.prefix.contains("<bos>"))
        assertFalse(gemmaSubPlan.prefix.contains("<|think|>"))
        assertTrue(gemmaSubPlan.prefix.contains("TASK: Translate Japanese subtitles into Russian."))
        assertTrue(gemmaSubPlan.prefix.contains("シェリダン => Шеридан (муж.)"))
        assertTrue(gemmaSubPlan.prefix.contains("Test Manga"))
        assertTrue(gemmaSubPlan.prefix.contains("STYLE: friendly."))
        assertEquals("", gemmaSubPlan.grammar)
        assertEquals(0.15f, gemmaSubPlan.sampling.temp, 1e-4f)
        assertEquals(0.85f, gemmaSubPlan.sampling.topP, 1e-4f)
        assertEquals(1.02f, gemmaSubPlan.sampling.repeatPenalty, 1e-4f)
        assertEquals(0.05f, gemmaSubPlan.sampling.minP, 1e-4f)
        assertEquals(20, gemmaSubPlan.sampling.topK)
        assertEquals(160, gemmaSubPlan.sampling.maxTokens)
        assertEquals(42, gemmaSubPlan.sampling.seed)
        assertTrue(gemmaSubPlan.dynamic.startsWith("<|turn>user\n"))
        assertTrue(gemmaSubPlan.dynamic.endsWith("<turn|>\n<|turn>model\n"))
        assertFalse(gemmaSubPlan.dynamic.contains("<|channel>thought"))
        assertTrue(gemmaSubPlan.dynamic.contains("[PREVIOUS_SOURCE]\n前のセリフ"))
        assertTrue(gemmaSubPlan.dynamic.contains("[PREVIOUS_TRANSLATION]\nПредыдущая реплика"))
        assertTrue(gemmaSubPlan.dynamic.contains("[CURRENT_SOURCE]\nその時間"))

        val hymtPlan = Batch.plan(ModelFamily.HYMT, "ja", jaLines, ctx, isLiteRt = false)
        assertTrue(hymtPlan.prefix.startsWith(Batch.HY_BOS))
        assertTrue(hymtPlan.prefix.endsWith(Batch.HY_SYS_END))
        assertFalse(hymtPlan.prefix.contains("You are a skilled Russian manga localization translator"))
        assertTrue(hymtPlan.prefix.contains("Translate manga speech bubbles from Japanese"))
        assertTrue(hymtPlan.prefix.contains("シェリダン => Шеридан (муж.)"))
        assertTrue(hymtPlan.prefix.contains("Test Manga"))
        assertTrue(hymtPlan.prefix.contains("""{"id":0,"ru":"""))
        assertTrue(hymtPlan.prefix.contains("Preserve exact numbers, time units, negations"))
        assertTrue(hymtPlan.prefix.contains("never add profanity that is not in the source"))
        assertTrue(hymtPlan.prefix.contains("勝手に行くなよ"))
        assertEquals(0.35f, hymtPlan.sampling.temp, 1e-4f)
        assertEquals(0.60f, hymtPlan.sampling.topP, 1e-4f)
        assertEquals(1.03f, hymtPlan.sampling.repeatPenalty, 1e-4f)
        assertTrue(hymtPlan.dynamic.startsWith(Batch.HY_USER))
        assertTrue(hymtPlan.dynamic.endsWith(Batch.HY_ASSISTANT))
        assertTrue(hymtPlan.dynamic.contains("前のセリフ -> Предыдущая реплика"))
        assertFalse(hymtPlan.dynamic.contains("<script>"))
        assertTrue(hymtPlan.dynamic.contains("\\u003cscript>"))
        assertTrue(hymtPlan.prefix.contains('\uFF5C'))
        assertTrue(hymtPlan.prefix.contains('\u2581'))

        val hymt7bPlan = Batch.plan(ModelFamily.HYMT_7B, "ja", jaLines, ctx, isLiteRt = false)
        assertTrue(hymt7bPlan.prefix.startsWith("<|startoftext|>"))
        assertTrue(hymt7bPlan.prefix.endsWith("<|extra_4|>"))
        assertFalse(hymt7bPlan.prefix.contains("You are a skilled Russian manga localization translator"))
        assertTrue(hymt7bPlan.dynamic.endsWith("<|extra_0|>"))
        assertFalse(hymt7bPlan.dynamic.startsWith(Batch.HY_USER))
        assertEquals(0.35f, hymt7bPlan.sampling.temp, 1e-4f)
        assertEquals(0.60f, hymt7bPlan.sampling.topP, 1e-4f)
        assertEquals(1.03f, hymt7bPlan.sampling.repeatPenalty, 1e-4f)

        val litePlan = Batch.plan(ModelFamily.HYMT, "ja", jaLines, ctx, isLiteRt = true)
        assertFalse(litePlan.prefix.contains("<|im_start|>"))
        assertFalse(litePlan.prefix.contains(Batch.HY_BOS))
        assertFalse(litePlan.dynamic.contains(Batch.HY_USER))
        assertEquals(0.35f, litePlan.sampling.temp, 1e-4f)
        assertEquals(0.60f, litePlan.sampling.topP, 1e-4f)
        assertTrue(litePlan.jsonSchema.contains("\"minItems\":2"))
        assertTrue(litePlan.jsonSchema.contains("\"maxItems\":2"))

        val liteRetryPlan = Batch.plan(
            ModelFamily.HYMT, "ja", jaLines, ctx, isLiteRt = true,
            repeatPenaltyBoost = 0.12f, tempBoost = 0.10f,
            presencePenaltyBoost = 0.25f, frequencyPenaltyBoost = 0.15f, seed = 1337
        )
        assertFalse(liteRetryPlan.prefix.contains("<|turn>"))
        assertFalse(liteRetryPlan.dynamic.contains("<|channel>"))
        assertEquals(0.45f, liteRetryPlan.sampling.temp, 1e-4f)
        assertEquals(1.15f, liteRetryPlan.sampling.repeatPenalty, 1e-4f)
        assertEquals(0.25f, liteRetryPlan.sampling.presencePenalty, 1e-4f)
        assertEquals(0.15f, liteRetryPlan.sampling.frequencyPenalty, 1e-4f)
        assertEquals(1337, liteRetryPlan.sampling.seed)

        val plamoPlan = Batch.plan(ModelFamily.PLAMO3, "ja", jaLines, ctx, isLiteRt = false)
        assertEquals(Batch.PLAMO3_PREFIX, plamoPlan.prefix)
        assertEquals("", plamoPlan.grammar)
        assertEquals(0.0f, plamoPlan.sampling.temp, 1e-4f)
        assertEquals(1, plamoPlan.sampling.topK)
    }

    @Test fun legacyProfileMigrationIsSafe() {
        assertEquals("plamo3_2b", normalizeProfile("qwen"))
        assertEquals("plamo3_2b", normalizeProfile("qwen35_2b"))
        assertEquals("plamo3_2b", normalizeProfile("qwen35_4b"))
        assertEquals("plamo3_2b", normalizeProfile("qwen35_abliterated"))
        assertEquals("litert_hymt3", normalizeProfile("litert_qwen35_4b"))
        assertEquals("litert_hymt3", normalizeProfile("gemma"))
        assertEquals("litert_hymt3", normalizeProfile("litert_gemma4_e4b"))
        assertEquals("litert_hymt3", normalizeProfile("litert_gemma4_e2b"))
        assertEquals("hymt3", normalizeProfile("hymt2"))
        assertEquals("hymt3", normalizeProfile("nllb"))
        assertEquals("litert_hymt3", normalizeProfile("litert_hymt2"))
        assertEquals("litert_hymt3", normalizeProfile("litert_qwen35_2b"))
        assertEquals("fast", normalizeProfile("fast"))
        assertEquals("gemma4_sub_e4b", normalizeProfile("gemma4_sub_e4b"))
        assertEquals("plamo3_2b", normalizeProfile("plamo3_2b"))
        assertEquals("hymt3_7b", normalizeProfile("hymt3_7b"))
        assertEquals("litert_hymt3", normalizeProfile("litert_hymt3"))
        assertEquals("hymt3", normalizeProfile("hymt3"))
        assertEquals("litert_hymt3", normalizeProfile("unknown_legacy"))
    }

    @Test fun malformedOrIncompleteBatchRetriesEachLine() {
        for (bad in listOf(
            "обрезано", """[{"id":7,"ru":"А"}]""",
            """[{"id":7,"ru":"А"},{"id":7,"ru":"Б"}]""",
            """[{"id":19,"ru":" "},{"id":7,"ru":"Б"}]"""
        )) {
            val calls = mutableListOf<List<Int>>()
            val result = Batch.translate(lines) { request ->
                calls.add(request.map { it.id })
                if (request.size == 2) bad else """[{"id":${request.single().id},"ru":"Привет!"}]"""
            }
            assertEquals(listOf(listOf(7, 19), listOf(7), listOf(19)), calls)
            assertEquals(listOf("Привет!", "Привет!"), result.map { it.ru })
        }
    }

    @Test fun badSingleResponseIsNotSavedAsTranslation() {
        assertThrows(IllegalArgumentException::class.java) {
            Batch.translate(lines.take(1)) { "[]" }
        }
    }

    @Test fun persistsOriginalThenClosesSessionsBeforeTranslation() = runBlocking {
        val events = mutableListOf<String>()
        val done = Stages.process(
            null, "en", "hymt2",
            beforeOcr = { events.add("unload-llm") },
            open = { events.add("load"); AutoCloseable { events.add("close") } },
            recognize = { events.add("ocr"); page },
            translate = {
                check(events.last() == "close")
                events.add("llm")
                it.bubbles.map { line -> line.copy(ru = "Привет!") }
            },
            save = { events.add("save ${it.profile}") }
        )
        assertEquals(listOf("unload-llm", "load", "ocr", "save ", "close", "llm", "save hymt2"), events)
        val again = Stages.process<AutoCloseable>(
            done, "en", "hymt2",
            open = { error("cached") }, recognize = { error("cached") },
            translate = { error("cached") }, save = { error("cached") }
        )
        assertEquals(done, again)
    }

    @Test fun cacheCheckInsideGateAvoidsDuplicateWork() = runBlocking {
        var ocrRuns = 0
        var saved: TranslatedPage? = null
        val first = Stages.process(
            cached = null, language = "en", profile = "hymt2",
            loadCached = { saved },
            open = { AutoCloseable {} },
            recognize = { ocrRuns++; page },
            translate = { it.bubbles.map { b -> b.copy(ru = "Ок") } },
            save = { saved = it }
        )
        // Second caller arrives with stale cached=null, but loadCached inside gate sees saved page.
        val second = Stages.process<AutoCloseable>(
            cached = null, language = "en", profile = "hymt2",
            loadCached = { saved },
            open = { error("must not reopen OCR") },
            recognize = { error("must not re-OCR") },
            translate = { error("must not re-translate") },
            save = { error("must not re-save") }
        )
        assertEquals(1, ocrRuns)
        assertEquals(first, second)
    }

    @Test fun burstOcrRunsOneSessionForUncachedPagesOnly() = runBlocking {
        val events = mutableListOf<String>()
        val store = mutableMapOf<Int, TranslatedPage>(
            0 to page.copy(profile = "hymt2")
        )
        val result = Stages.burstOcr(
            items = listOf(0, 1, 2),
            language = "en",
            loadCached = { store[it] },
            beforeOcr = { events.add("unload") },
            open = { events.add("open"); AutoCloseable { events.add("close") } },
            recognizeAll = { _, missing, onReady ->
                events.add("scan:$missing")
                for (m in missing) onReady(m, page)
            },
            save = { idx, p -> store[idx] = p; events.add("save:$idx") }
        )
        assertEquals(listOf("unload", "open", "scan:[1, 2]", "save:1", "save:2", "close"), events)
        assertEquals(setOf(0, 1, 2), result.keys)
    }

    @Test fun failedPersistenceStillUnloadsAndUnlocks() = runBlocking {
        var closed = false
        val failure = runCatching {
            Stages.process(null, "en", "fast",
                open = { AutoCloseable { closed = true } }, recognize = { page },
                translate = { error("must not start") }, save = { throw IllegalStateException("disk full") }
            )
        }
        assertEquals("disk full", failure.exceptionOrNull()?.message)
        assertTrue(closed)
        val result = Stages.process<AutoCloseable>(
            page, "en", "fast", open = { error("cached") }, recognize = { error("cached") },
            translate = { emptyList() }, save = {}
        )
        assertEquals("fast", result.profile)
    }

    @Test fun workersAndReaderCannotOverlap() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var otherStarted = false
        val reader = async {
            Stages.process<AutoCloseable>(
                page, "en", "hymt2", open = { error("cached") }, recognize = { error("cached") },
                translate = { entered.complete(Unit); release.await(); emptyList() }, save = {}
            )
        }
        entered.await()
        val worker = async {
            Stages.process(
                null, "en", "fast", open = { otherStarted = true; AutoCloseable {} },
                recognize = { page }, translate = { emptyList() }, save = {}
            )
        }
        yield()
        assertFalse(otherStarted)
        release.complete(Unit)
        reader.await()
        worker.await()
        assertTrue(otherStarted)
    }

    @Test fun tallImageCoveredAndOverlappingBlocksMergedInJapaneseOrder() {
        val all = tiles(720, 19_000)
        assertEquals(0, all.first().y0)
        assertEquals(19_000, all.last().y1)
        assertTrue(all.zipWithNext().all { (a, b) -> a.y1 > b.y0 && a.y0 < b.y0 })
        val right = Box(220, 50, 350, 280, 0.98f)
        val left = Box(10, 28, 95, 135, 0.7f)
        val lower = Box(20, 300, 115, 420, 0.85f)
        val boxes = listOf(right.copy(y0 = 60, score = 0.5f), lower, left, right)
        assertEquals(listOf(right, left, lower), readingOrder(boxes, true))
        assertEquals(listOf(left, right, lower), readingOrder(boxes, false))
    }

    @Test fun nmsPreservesFullBubbleOverHigherScoreInnerSubBox() {
        val innerLine = Box(110, 100, 150, 260, 0.95f) // 1 column inside a 3-column bubble
        val fullBubble = Box(80, 90, 240, 270, 0.82f)  // full bubble enclosing innerLine
        val kept = nmsBoxes(listOf(innerLine, fullBubble))
        assertEquals(listOf(fullBubble), kept)
    }

    @Test fun nmsDoesNotSwallowTwoDisjointBubblesWithLowerScoreMegaBox() {
        val leftBubble = Box(140, 771, 216, 992, 0.86f)
        val rightBubble = Box(289, 772, 405, 989, 0.81f)
        val megaBox = Box(130, 765, 416, 998, 0.55f)
        val kept = nmsBoxes(listOf(leftBubble, rightBubble, megaBox))
        assertEquals(listOf(leftBubble, rightBubble), kept)
    }

    @Test fun splitDoubleLobeSeparatesSnowmanBubbleWithoutSplittingNormalMultiColumnBubble() {
        val side = 256
        val seg = FloatArray(side * side)
        val luma = FloatArray(side * side) { 0.98f }
        fun fillSeg(x0: Int, y0: Int, x1: Int, y1: Int) {
            for (y in y0 until y1) for (x in x0 until x1) seg[y * side + x] = 0.9f
        }
        fun fillDark(x0: Int, y0: Int, x1: Int, y1: Int) {
            for (y in y0 until y1) for (x in x0 until x1) luma[y * side + x] = 0.05f
        }

        // 1. Snowman double-lobe bubble (like Yani Neko): left-upper 3 cols + black waist wall + right-lower 2 cols.
        fillSeg(20, 20, 32, 130)
        fillSeg(40, 20, 52, 100)
        fillSeg(60, 22, 72, 100)
        fillDark(84, 15, 88, 120) // vertical pinch outline wall in the waist
        fillSeg(96, 105, 108, 175)
        fillSeg(116, 105, 128, 195)
        val mergedSnowman = Box(12, 12, 138, 205, 0.96f)
        val split = splitDoubleLobe(
            mergedSnowman, side,
            segMask = { x, y -> seg[y * side + x] },
            luma = { x, y -> luma[y * side + x] }
        )
        assertEquals(2, split.size)
        assertTrue("Left lobe must stay left of waist: ${split[0]}", split[0].x1 <= 86 && split[0].y0 <= 24)
        assertTrue("Right lobe must stay right of waist: ${split[1]}", split[1].x0 >= 82 && split[1].y0 >= 95)

        // 2. Normal 3-column single Japanese bubble (top-aligned, white interior, short final line) must NOT split.
        seg.fill(0f)
        luma.fill(0.98f)
        fillSeg(20, 20, 32, 85)   // shorter leftmost last line, still top-aligned
        fillSeg(40, 20, 52, 145)
        fillSeg(60, 20, 72, 145)
        val normalBubble = Box(12, 12, 82, 155, 0.95f)
        val intact = splitDoubleLobe(
            normalBubble, side,
            segMask = { x, y -> seg[y * side + x] },
            luma = { x, y -> luma[y * side + x] }
        )
        assertEquals(listOf(normalBubble), intact)
    }

    @Test fun readingOrderRespectsTwoColumnMangaPanels() {
        val rightTop = Box(600, 50, 740, 180, 0.9f)
        val rightBot = Box(600, 220, 740, 360, 0.9f)
        val leftTall = Box(100, 70, 240, 350, 0.9f)
        assertEquals(listOf(rightTop, rightBot, leftTall), readingOrder(listOf(leftTall, rightBot, rightTop), rtl = true))
        assertEquals(listOf(leftTall, rightTop, rightBot), readingOrder(listOf(leftTall, rightBot, rightTop), rtl = false))
    }

    @Test fun cleanOcrTextNormalizesAllCapsAndHyphens() {
        assertEquals("What the hell?! I'm OK, it's on TV!", cleanOcrText("WHAT THE HELL?!\nI'M OK, IT'S ON TV!", "en"))
        assertEquals("This is a problem!", cleanOcrText("THIS IS A PRO-\nBLEM!", "en"))
        assertEquals("", cleanOcrText(".", "ja"))
        assertEquals("?!", cleanOcrText("?!", "ja"))
        assertEquals("その時間", cleanOcrText("その\n時間", "ja"))
    }

    @Test fun manifestUrlsAndHashesAreWellFormed() {
        val hex40 = Regex("[0-9a-f]{40}")
        val hex64 = Regex("[0-9a-f]{64}")
        for ((id, bundle) in manifest) {
            assertEquals(id, bundle.spec.id)
            assertEquals(bundle.files.sumOf { it.bytes }, bundle.spec.bytes)
            for (file in bundle.files) {
                val url = bundle.url(file)
                val rev = url.substringAfter("/resolve/").substringBefore('/')
                assertTrue("Invalid commit SHA for $id: $rev", hex40.matches(rev))
                assertTrue("Invalid SHA-256 for $id/${file.name}", hex64.matches(file.sha256))
                assertTrue("Invalid byte size for $id/${file.name}", file.bytes > 0L)
            }
        }
    }

    @Test fun translationStatusStatesAndGemma4Routing() {
        val missing = TranslationStatus.ModelMissing("gemma4_sub_e4b", "TranslateGemma4 Sub · E4B", 5_126_307_008L, 0)
        val partial = TranslationStatus.ModelIncomplete("gemma4_sub_e4b", "TranslateGemma4 Sub · E4B", 67, 3_434_625_695L, 5_126_307_008L, 0)
        val downloading = TranslationStatus.DownloadingModel("gemma4_sub_e4b", "TranslateGemma4 Sub · E4B", 67, 3_434_625_695L, 5_126_307_008L, 0)
        val translating = TranslationStatus.Translating("TranslateGemma4 Sub · E4B", "Vulkan GPU", 4, 24, 0, "Перевожу")
        assertEquals(67, partial.percent)
        assertEquals(67, downloading.percent)
        assertEquals(24, translating.generatedTokens)
        assertEquals("gemma4_sub_e4b", missing.profileId)

        val gemmaSubSpec = modelSpecOrNull("gemma4_sub_e4b")
        assertNotNull(gemmaSubSpec)
        assertEquals(ModelFamily.GEMMA4_SUB, gemmaSubSpec!!.family)
        assertFalse(gemmaSubSpec.isLiteRt)
        assertTrue(gemmaSubSpec.isTranslator)

        // Batch.parse strips any leaked <|channel>thought...<channel|> block cleanly.
        val leakedGemmaReply = "<|channel>thought\nplanning...\n<channel|>[{\"id\":7,\"ru\":\"Привет!\"},{\"id\":19,\"ru\":\"Хай!\"}]"
        assertEquals(listOf("Привет!", "Хай!"), Batch.parse(leakedGemmaReply, lines).map { it.ru })

        // Proven GPU + CPU winners sit in exact catalog order; removed Gemma4 LiteRT / Qwen3.5 / Hy-MT2 entries are gone.
        assertEquals(
            listOf(
                "gemma4_sub_e4b",
                "plamo3_2b",
                "hymt3_7b",
                "litert_hymt3",
                "hymt3",
                "fast"
            ),
            translatorProfiles
        )
        assertNull(manifest["litert_gemma4_e4b"])
        assertNull(manifest["litert_gemma4_e2b"])
        assertNull(manifest["litert_qwen35_4b"])
        assertNull(manifest["qwen35_4b"])
        assertNull(manifest["qwen35_2b"])
        assertNull(manifest["litert_qwen35_2b"])
        assertNull(manifest["qwen35_abliterated"])
        assertNull(manifest["hymt2"])
        assertNull(manifest["litert_hymt2"])
        val plamoBundle = requireNotNull(manifest["plamo3_2b"])
        assertEquals(ModelFamily.PLAMO3, plamoBundle.spec.family)
        assertFalse(plamoBundle.spec.isLiteRt)
        assertTrue(plamoBundle.spec.isTranslator)
        assertEquals(1_807_203_040L, plamoBundle.spec.bytes)
        assertEquals(6.0, plamoBundle.spec.minRamGb, 1e-6)
        assertEquals(2.2, plamoBundle.spec.estRamGb, 1e-6)
        assertEquals(
            "1ffd9073afcc70e35ccc942428aa2b73d7aa2b9ea779bf504b775369e0276c13",
            plamoBundle.files.single().sha256
        )
        assertEquals(ModelFamily.HYMT_7B, modelSpecOrNull("hymt3_7b")?.family)
        assertTrue(modelSpecOrNull("litert_hymt3")?.isLiteRt == true)
    }

    @Test fun lifecycleGuardProtectsActiveWorkerFromBackgroundUnloadUntilExit() {
        var unloads = 0
        val guard = LifecycleUnloadGuard { unloads++ }

        // No worker active -> ON_STOP / UI_HIDDEN immediately reclaims RAM.
        assertTrue(guard.onAppBackground(urgent = false))
        assertEquals(1, unloads)

        // App returns to foreground, background chapter worker starts.
        guard.onAppForeground()
        guard.enterWorker()
        assertTrue(guard.hasActiveWorker)

        // User locks screen / switches apps while worker is active -> MUST NOT unload!
        assertFalse(guard.onAppBackground(urgent = false))
        assertEquals(1, unloads)

        // Worker finishes while app is still in background -> MUST unload immediately!
        assertTrue(guard.exitWorker())
        assertFalse(guard.hasActiveWorker)
        assertEquals(2, unloads)

        // Worker finishes after returning to foreground -> MUST NOT unload warm model.
        guard.onAppForeground()
        guard.enterWorker()
        assertFalse(guard.exitWorker())
        assertEquals(2, unloads)

        // Urgent memory pressure (onLowMemory / TRIM_MEMORY_RUNNING_CRITICAL / MODERATE+) unloads even with active worker.
        guard.enterWorker()
        assertTrue(guard.onAppBackground(urgent = true))
        assertEquals(3, unloads)
        // Exiting while still in background cleans up safely (idempotent unload).
        assertTrue(guard.exitWorker())
        assertEquals(4, unloads)
    }

    @Test fun readerPrefetchProcessesVisiblePageFirstAndPromotesOnSwipe() = runBlocking {
        val ready = mutableSetOf<Int>()
        val order = mutableListOf<Int>()
        var page1Started = CompletableDeferred<Unit>()
        var releasePage1 = CompletableDeferred<Unit>()
        var promotedFlag: Boolean? = null
        var aborts = 0
        val allDone = CompletableDeferred<Unit>()

        val core = ReaderPrefetchCore(
            scope = this,
            isReady = { _, p, _, _ -> p in ready },
            processPage = { _, p, _, _, isPrefetchNow ->
                order.add(p)
                if (p == 1) {
                    assertTrue("Page 1 must start as prefetch while user is on page 0", isPrefetchNow())
                    page1Started.complete(Unit)
                    releasePage1.await()
                    promotedFlag = isPrefetchNow()
                }
                ready.add(p)
                if (ready.containsAll(listOf(0, 1, 2, 3))) allDone.complete(Unit)
            },
            onAbortCurrent = { aborts++ }
        )

        // User opens page 0 -> page 0 MUST finish BEFORE page 1 starts!
        core.request(ReaderPrefetchCore.Demand("ch1", totalPages = 6, visiblePage = 0, language = "ja", profile = "litert_hymt3"))
        page1Started.await()
        assertEquals(listOf(0, 1), order)
        assertTrue("Visible page 0 must be ready before lookahead page 1 runs", 0 in ready)

        // User swipes to page 1 WHILE page 1 is actively prefetching -> MUST promote in-place, ZERO aborts!
        core.request(ReaderPrefetchCore.Demand("ch1", totalPages = 6, visiblePage = 1, language = "ja", profile = "litert_hymt3"))
        assertEquals(0, aborts)
        releasePage1.complete(Unit)
        allDone.await()
        assertEquals(false, promotedFlag)
        assertEquals(listOf(0, 1, 2, 3), order)
        core.stop()
    }

    @Test fun zeroBubblePureArtPageCachedAndSkippedOnSubsequentPass() = runBlocking {
        val artPage = TranslatedPage(1127, 1600, "ja", emptyList())
        var ocrCalls = 0
        var llmCalls = 0
        var saved: TranslatedPage? = null

        val first = Stages.process(
            cached = null, language = "ja", profile = "litert_hymt3",
            loadCached = { saved },
            open = { AutoCloseable {} },
            recognize = { ocrCalls++; artPage },
            translate = { llmCalls++; error("must not call LLM for 0-bubble page") },
            save = { saved = it }
        )
        assertEquals("litert_hymt3", first.profile)
        assertTrue(first.bubbles.isEmpty())
        assertEquals(1, ocrCalls)
        assertEquals(0, llmCalls)

        // Re-running on the same pure-art page must hit cache and skip both OCR and LLM.
        val second = Stages.process<AutoCloseable>(
            cached = null, language = "ja", profile = "litert_hymt3",
            loadCached = { saved },
            open = { error("must not re-OCR 0-bubble art page") },
            recognize = { error("must not re-OCR 0-bubble art page") },
            translate = { error("must not call LLM") },
            save = { error("must not re-save") }
        )
        assertEquals(first, second)
    }

    @Test fun repetitionLoopDetectorCatchesLoopsWithoutFalsePositives() {
        // Real Qwen3.5-4B GPU loops caught on Yani Neko p.6 + stutter loops:
        assertTrue(Batch.hasRepetitionLoop("Кхм-кхм, кхм-кхм, кхм-кхм, кхм-кхм!..."))
        assertTrue(Batch.hasRepetitionLoop("Раз в полгода, почти раз в полгода"))
        assertTrue(Batch.hasRepetitionLoop("Раз в полгода, почти раз в полгода, почти раз в полгода!"))
        assertTrue(Batch.hasRepetitionLoop("Да-да-да-да-да-да-да!"))
        assertTrue(Batch.hasRepetitionLoop("Не-й-й-й-й-й-й"))

        // Normal expressive manga lines MUST NOT false-positive:
        assertFalse(Batch.hasRepetitionLoop("Всего 1 минуту!!"))
        assertFalse(Batch.hasRepetitionLoop("Ха-ха!"))
        assertFalse(Batch.hasRepetitionLoop("Ха-ха-ха!"))
        assertFalse(Batch.hasRepetitionLoop("Эй, эй!"))
        assertFalse(Batch.hasRepetitionLoop("Стой, стой!"))
        assertFalse(Batch.hasRepetitionLoop("А-а-а-а!"))
        assertFalse(Batch.hasRepetitionLoop("Нет, нет, я не об этом!"))
        assertFalse(Batch.hasRepetitionLoop("Куда он делся, мяу~!"))
    }

    @Test fun batchTranslateRetriesOnlyLoopedBubblesOnce() {
        val retriedIds = mutableListOf<List<Int>>()
        val result = Batch.translate(
            bubbles = lines,
            retryGenerate = { bad ->
                retriedIds.add(bad.map { it.id })
                """[{"id":${bad.single().id},"ru":"Мой сфинктер на пределе!"}]"""
            },
            generate = {
                """[{"id":7,"ru":"Куда он делся?!"},{"id":19,"ru":"Кхм-кхм, кхм-кхм, кхм-кхм, кхм-кхм!..."}]"""
            }
        )
        assertEquals(listOf(listOf(19)), retriedIds)
        assertEquals(listOf("Куда он делся?!", "Мой сфинктер на пределе!"), result.map { it.ru })
    }

    @Test fun lifecycleGuardShouldUnloadNowPreventsStaleBackgroundBounceUnload() {
        var unloads = 0
        val guard = LifecycleUnloadGuard { unloads++ }
        assertTrue(guard.onAppBackground(urgent = false))
        assertTrue(guard.shouldUnloadNow())

        // User bounces back to foreground before queued Stages.exclusive unload acquires lock -> MUST NOT unload!
        guard.onAppForeground()
        assertFalse(guard.shouldUnloadNow())

        // Worker starts while app goes back to background -> MUST NOT unload!
        guard.enterWorker()
        assertFalse(guard.onAppBackground(urgent = false))
        assertFalse(guard.shouldUnloadNow())
        assertTrue(guard.exitWorker())
        assertTrue(guard.shouldUnloadNow())
    }

    @Test fun prefetchHonestPromotionForegroundDemandAndFailureRecovery() = runBlocking {
        val ready = mutableSetOf(0)
        val promotedPages = mutableListOf<Int>()
        val foregroundHistory = mutableListOf<Boolean>()
        val reportedPrefetchPages = mutableListOf<Int?>()
        val page1Running = CompletableDeferred<Unit>()
        val releasePage1 = CompletableDeferred<Unit>()
        val page2Done = CompletableDeferred<Unit>()
        val page1RetriedAfterSwipe = CompletableDeferred<Unit>()
        var failNextPage1 = false
        var page1Calls = 0

        val core = ReaderPrefetchCore(
            scope = this,
            isReady = { _, p, _, _ -> p in ready },
            processPage = { _, p, _, _, isPrefetchNow ->
                if (p == 1) {
                    page1Calls++
                    if (failNextPage1) {
                        failNextPage1 = false
                        return@ReaderPrefetchCore // Simulate transient prefetch failure without saving to ready!
                    }
                    if (page1Calls == 1) {
                        page1Running.complete(Unit)
                        releasePage1.await()
                        assertFalse("Promoted page 1 must flip isPrefetchNow to false without restart", isPrefetchNow())
                        ready.add(1)
                    } else {
                        ready.add(1)
                        page1RetriedAfterSwipe.complete(Unit)
                    }
                } else {
                    ready.add(p)
                    if (p == 2) page2Done.complete(Unit)
                }
            },
            onState = { _, _, _, prefetching -> reportedPrefetchPages.add(prefetching) },
            onForegroundDemand = { foregroundHistory.add(it) },
            onPromoteInFlight = { promotedPages.add(it) }
        )

        // 1. Page 0 is ready -> core starts prefetching page 1 WITHOUT prematurely faking prefetchingPage before Stages.gate!
        core.request(ReaderPrefetchCore.Demand("ch", totalPages = 5, visiblePage = 0, language = "ja", profile = "litert_hymt3"))
        page1Running.await()
        assertTrue("Prefetch core must not emit premature non-null prefetchingPage before active work", reportedPrefetchPages.all { it == null })
        assertEquals(false, foregroundHistory.last())

        // 2. User swipes onto page 1 mid-flight -> MUST promote in-place, trigger onPromoteInFlight(1),
        //    AND raise onForegroundDemand(true) immediately so background workers yield!
        core.request(ReaderPrefetchCore.Demand("ch", totalPages = 5, visiblePage = 1, language = "ja", profile = "litert_hymt3"))
        assertEquals(listOf(1), promotedPages)
        assertEquals(true, foregroundHistory.last())
        releasePage1.complete(Unit)
        page2Done.await()
        assertEquals("Page 1 must NOT be restarted from 0 on swipe promotion", 1, page1Calls)

        // 3. Adversarial check: if page 1 fails transiently during background prefetch, core MUST skip to page 2
        //    instead of deadlocking, AND automatically retry page 1 when user navigates onto page 1!
        core.stop()
        ready.clear()
        ready.add(0)
        failNextPage1 = true
        val page2AfterFail = CompletableDeferred<Unit>()
        val core2 = ReaderPrefetchCore(
            scope = this,
            isReady = { _, p, _, _ -> p in ready },
            processPage = { _, p, _, _, _ ->
                if (p == 1 && failNextPage1) {
                    failNextPage1 = false
                    return@ReaderPrefetchCore
                }
                ready.add(p)
                if (p == 2) page2AfterFail.complete(Unit)
                if (p == 1) page1RetriedAfterSwipe.complete(Unit)
            }
        )
        core2.request(ReaderPrefetchCore.Demand("ch", totalPages = 5, visiblePage = 0, language = "ja", profile = "litert_hymt3"))
        page2AfterFail.await()
        assertTrue("Page 2 must still prefetch even if page 1 failed transiently", 2 in ready)
        assertFalse(1 in ready)
        core2.request(ReaderPrefetchCore.Demand("ch", totalPages = 5, visiblePage = 1, language = "ja", profile = "litert_hymt3"))
        page1RetriedAfterSwipe.await()
        assertTrue("Navigating onto failed prefetch page 1 must immediately retry and succeed", 1 in ready)
        core2.stop()
    }

    @Test fun duplicateAdjacentBubbleGuardDetectsAndRecoversSplitSentenceCloneWithoutFalsePositives() {
        // 1. Prompt rule explicitly instructs Hy-MT3 7B and Hy-MT3 1.8B not to steal/repeat adjacent bubbles.
        val hymt7bPrompt = Batch.buildSystemPrompt("ja", TranslationContext(), ModelFamily.HYMT_7B)
        val hymtPrompt = Batch.buildSystemPrompt("ja", TranslationContext(), ModelFamily.HYMT)
        assertTrue(hymt7bPrompt.contains("without stealing or repeating the next bubble's words"))
        assertTrue(hymtPrompt.contains("without stealing or repeating the next bubble's words"))

        // 2. Exact Henkyou Ch.1 p.1 Gemma 4 E4B failure: distinct split-sentence boxes produced cloned Russian.
        val henkyouBubbles = listOf(
            SpeechBubble(0, 0.7f, 0.1f, 0.9f, 0.4f, -1, "慈愛と献身の心をもって"),
            SpeechBubble(1, 0.4f, 0.1f, 0.6f, 0.4f, -1, "人々に尽くす者"),
            SpeechBubble(2, 0.1f, 0.1f, 0.3f, 0.4f, -1, "それが聖女")
        )
        val clonedOutputs = listOf(
            "Тот, кто служит людям с любовью и преданностью,",
            "...тот, кто служит людям с любовью и преданностью.",
            "Такова святая."
        )
        assertEquals(
            setOf(0, 1),
            Batch.findDuplicateAdjacentBubbles(henkyouBubbles.map { it.original }, clonedOutputs)
        )

        // Containment >= 80% variant (one bubble swallows the other + extra words) must also be detected.
        assertEquals(
            setOf(0, 1),
            Batch.findDuplicateAdjacentBubbles(
                listOf("慈愛と献身の心をもって", "人々に尽くす者"),
                listOf(
                    "Тот, кто с любовью и преданностью служит людям каждый день,",
                    "С любовью и преданностью служит людям."
                )
            )
        )

        // 3. Batch.translate MUST retry colliding boxes individually (never together, never untouched bubble 2).
        val retryCalls = mutableListOf<List<Int>>()
        val recovered = Batch.translate(
            bubbles = henkyouBubbles,
            retryGenerate = { batch ->
                retryCalls.add(batch.map { it.id })
                when (batch.single().id) {
                    0 -> """[{"id":0,"ru":"С любовью и преданностью в сердце..."}]"""
                    1 -> """[{"id":1,"ru":"...тот, кто служит людям."}]"""
                    else -> error("Must not retry untouched bubble ${batch.single().id}")
                }
            },
            generate = {
                """[{"id":0,"ru":"Тот, кто служит людям с любовью и преданностью,"},{"id":1,"ru":"...тот, кто служит людям с любовью и преданностью."},{"id":2,"ru":"Такова святая."}]"""
            }
        )
        assertEquals(listOf(listOf(0), listOf(1)), retryCalls)
        assertEquals(
            listOf(
                "С любовью и преданностью в сердце...",
                "...тот, кто служит людям.",
                "Такова святая."
            ),
            recovered.map { it.ru }
        )

        // 4. Zero false positives:
        //    - Identical originals (echo/chorus, ignoring punctuation differences)
        assertEquals(
            emptySet<Int>(),
            Batch.findDuplicateAdjacentBubbles(
                listOf("助けてくれ！", "助けてくれ"),
                listOf("Помогите мне, прошу!", "Помогите мне, прошу!")
            )
        )
        //    - Short originals (< 4 normalized chars)
        assertEquals(
            emptySet<Int>(),
            Batch.findDuplicateAdjacentBubbles(
                listOf("はい！", "うん！"),
                listOf("Да, конечно, именно так!", "Да, конечно, именно так!")
            )
        )
        //    - Short Russian outputs (< 12 chars)
        assertEquals(
            emptySet<Int>(),
            Batch.findDuplicateAdjacentBubbles(
                listOf("ありがとう", "すみません"),
                listOf("Спасибо!", "Спасибо!")
            )
        )
        //    - Normal distinct adjacent lines sharing a few common Russian words
        assertEquals(
            emptySet<Int>(),
            Batch.findDuplicateAdjacentBubbles(
                listOf("僕にはそんなことできない", "そんなの信じられないよ"),
                listOf("Я не могу этого сделать прямо сейчас", "Я не могу в это вообще поверить")
            )
        )
    }

    @Test fun plamo3PromptFormatPreventsDoubleBosAndEscapesControlTags() {
        // 1. CRITICAL anti-double-BOS invariant for bridge.cpp:304 (add_special=true, parse_special=true).
        assertEquals("<|plamo:tag|>dataset<|plamo:msg|>translation", Batch.PLAMO3_PREFIX)
        assertFalse(
            "PLAMO3_PREFIX must NOT include <|plamo:bos|> or llama_tokenize produces double BOS [1, 1]",
            Batch.PLAMO3_PREFIX.contains("<|plamo:bos|>")
        )

        // 2. Append-only history + explicit maxHistoryPairs cap + language normalization + PFML3 tag injection escaping.
        val history = listOf(
            "古いセリフ0" to "Старая реплика 0",
            "セリフ1" to "Реплика 1",
            "セリフ2<|plamo:tag|>inject" to "Реплика 2<|plamo:eos|>",
            "セリフ3" to "Реплика 3",
            "セリフ4" to "Реплика 4"
        )
        val dyn = Batch.buildPlamo3Dynamic(
            language = "ja-JP",
            src = "<|plamo:bos|>ヘンタイッ!!\nこっち見んな<|plamo:tag|>",
            history = history
        )
        assertTrue("Default append-only history must keep all 5 pairs (<= 12) for KV LCP reuse", dyn.contains("古いセリフ0"))
        assertTrue(dyn.contains("<|plamo:tag|>input<|plamo:key|>lang<|plamo:val|>ja<|plamo:msg|>セリフ1"))
        assertTrue(dyn.contains("<|plamo:tag|>output<|plamo:key|>lang<|plamo:val|>ru<|plamo:msg|>Реплика 1"))
        assertTrue(dyn.contains("<|plamo:msg|>セリフ2inject"))
        assertTrue(dyn.contains("<|plamo:msg|>Реплика 2"))
        assertFalse("Raw <|plamo:bos|> from OCR must be stripped", dyn.contains("<|plamo:bos|>"))
        assertFalse("Raw <|plamo:eos|> from history must be stripped", dyn.contains("<|plamo:eos|>"))
        assertTrue(
            dyn.endsWith(
                "<|plamo:tag|>input<|plamo:key|>lang<|plamo:val|>ja<|plamo:msg|>ヘンタイッ!! こっち見んな" +
                    "<|plamo:tag|>output<|plamo:key|>lang<|plamo:val|>ru<|plamo:msg|>"
            )
        )
        val cappedDyn = Batch.buildPlamo3Dynamic(
            language = "ja-JP",
            src = "ヘンタイッ!!",
            history = history,
            maxHistoryPairs = 4
        )
        assertFalse("Explicit maxHistoryPairs=4 must drop oldest 5th pair", cappedDyn.contains("古いセリフ0"))
        assertTrue(cappedDyn.contains("セリフ1"))

        // 3. Sampling configs: greedy first pass, stochastic retry pass.
        val greedy = Batch.plamo3Sampling(retry = false)
        assertEquals(0.0f, greedy.temp, 1e-4f)
        assertEquals(1, greedy.topK)
        assertEquals(1.0f, greedy.topP, 1e-4f)
        assertEquals(0.0f, greedy.minP, 1e-4f)
        assertEquals(1.0f, greedy.repeatPenalty, 1e-4f)
        assertEquals(128, greedy.maxTokens)

        val retry = Batch.plamo3Sampling(retry = true)
        assertEquals(0.25f, retry.temp, 1e-4f)
        assertEquals(20, retry.topK)
        assertEquals(0.85f, retry.topP, 1e-4f)
        assertEquals(1.08f, retry.repeatPenalty, 1e-4f)
        assertEquals(128, retry.maxTokens)
        assertEquals(1337, retry.seed)

        // 4. Output parsing & CJK leak detection.
        assertEquals("Хентай!! Не пялься!", Batch.parsePlamo3Output("  \"Хентай!!\nНе пялься!\" <|plamo:tag|>input"))
        assertEquals("«Эй», — сказал он.", Batch.parsePlamo3Output("«Эй», — сказал он."))
        assertTrue(Batch.hasCjkLeak("Мой 括約筋 на пределе!"))
        assertTrue(Batch.hasCjkLeak("Привет あ"))
        assertTrue(Batch.hasCjkLeak("Катана カ"))
        assertTrue(Batch.hasCjkLeak("Привет 바гни!!"))
        assertFalse(Batch.hasCjkLeak("Всего 1 минуту!! Хентай! (100%)"))
    }

    @Test fun plamo3PerBubbleTranslationRecoversFromCjkLeakLoopAndBlankWithoutPoisoningHistory() {
        val pageBubbles = listOf(
            SpeechBubble(0, 0.8f, 0.1f, 0.9f, 0.3f, -1, "その時間"),
            SpeechBubble(1, 0.6f, 0.1f, 0.7f, 0.3f, -1, "俺の括約筋が限界だ"),
            SpeechBubble(2, 0.4f, 0.1f, 0.5f, 0.3f, -1, "ヘンタイッ!!"),
            SpeechBubble(3, 0.2f, 0.1f, 0.3f, 0.3f, -1, "あっち行け")
        )
        val seenCalls = mutableListOf<Pair<String, SamplingConfig>>()
        val bubbleStarts = mutableListOf<Int>()
        val result = Batch.translatePlamo3(
            language = "ja",
            bubbles = pageBubbles,
            previousLines = listOf("前のセリフ" to "Предыдущая реплика"),
            onBubbleStart = { idx, _ -> bubbleStarts.add(idx) }
        ) { dynamicPrompt, sampling ->
            seenCalls.add(dynamicPrompt to sampling)
            val isRetry = sampling.seed == 1337
            val tail = "<|plamo:tag|>output<|plamo:key|>lang<|plamo:val|>ru<|plamo:msg|>"
            when {
                dynamicPrompt.endsWith("その時間$tail") -> "То самое время."
                dynamicPrompt.endsWith("俺の括約筋が限界だ$tail") ->
                    if (!isRetry) "Мой 括約筋 на пределе!" else "Мой сфинктер на пределе!"
                dynamicPrompt.endsWith("ヘンタイッ!!$tail") ->
                    if (!isRetry) "Кхм-кхм, кхм-кхм, кхм-кхм, кхм-кхм!" else "Извращенец!!"
                dynamicPrompt.endsWith("あっち行け$tail") ->
                    if (!isRetry) "   <|plamo:tag|>" else "Проваливай!"
                else -> error("Unexpected PLaMo-3 prompt: $dynamicPrompt")
            }
        }

        assertEquals(listOf(0, 1, 2, 3), bubbleStarts)
        assertEquals(
            listOf("То самое время.", "Мой сфинктер на пределе!", "Извращенец!!", "Проваливай!"),
            result.map { it.ru }
        )
        // Bubble 0: 1 greedy pass; Bubbles 1, 2, 3: 1 greedy + 1 retry each = 7 calls total.
        assertEquals(7, seenCalls.size)
        assertEquals(0.0f, seenCalls[0].second.temp, 1e-4f)
        assertEquals(0.25f, seenCalls[2].second.temp, 1e-4f)
        assertEquals(1337, seenCalls[2].second.seed)

        // Bubble 3 prompt MUST carry clean recovered history from prev page + bubbles 0..2 (NO CJK leak / NO loop!).
        val bubble3Prompt = seenCalls[5].first
        assertTrue(bubble3Prompt.contains("前のセリフ"))
        assertTrue(bubble3Prompt.contains("То самое время."))
        assertTrue(bubble3Prompt.contains("Мой сфинктер на пределе!"))
        assertTrue(bubble3Prompt.contains("Извращенец!!"))
        assertFalse(bubble3Prompt.contains("Мой 括約筋"))
        assertFalse(bubble3Prompt.contains("Кхм-кхм, кхм-кхм"))
    }

    @Test fun modelManagerPruneRemovedModelsDeletesOrphansAndKeepsActiveManifest() {
        val tempRoot = Files.createTempDirectory("koma-prune-test").toFile()
        try {
            fun putDummy(dirName: String, fileName: String, size: Int): File {
                val dir = File(tempRoot, dirName).apply { mkdirs() }
                return File(dir, fileName).apply { writeBytes(ByteArray(size) { 7 }) }
            }
            // Orphaned legacy model dirs (removed from manifest):
            putDummy("qwen35_4b", "Qwen3.5-4B-Q4_K_M.gguf", 1024)
            putDummy("litert_qwen35_4b", "Qwen3.5-4B.litertlm", 2048)
            putDummy("litert_gemma4_e4b", "gemma-4-E4B-it.litertlm", 1536)
            putDummy("litert_gemma4_e2b", "gemma-4-E2B-it.litertlm", 768)
            putDummy("hymt2", "Hy-MT2-1.8B.gguf", 512)
            // Active manifest dirs (MUST be preserved!):
            val keepPlamo = putDummy("plamo3_2b", "plamo-3-translate-2b-Q4_K_M.gguf", 4096)
            val keepGemmaSub = putDummy("gemma4_sub_e4b", "translate_gemma4_sub-E4B-Q4_K_XL.gguf", 3072)
            val keepDetector = putDummy("detector", "comic-text-detector.onnx", 256)

            val freed = ModelManager.pruneRemovedModels(tempRoot)
            assertEquals(1024L + 2048L + 1536L + 768L + 512L, freed)
            assertFalse(File(tempRoot, "qwen35_4b").exists())
            assertFalse(File(tempRoot, "litert_qwen35_4b").exists())
            assertFalse(File(tempRoot, "litert_gemma4_e4b").exists())
            assertFalse(File(tempRoot, "litert_gemma4_e2b").exists())
            assertFalse(File(tempRoot, "hymt2").exists())
            assertTrue(keepPlamo.exists() && keepPlamo.length() == 4096L)
            assertTrue(keepGemmaSub.exists() && keepGemmaSub.length() == 3072L)
            assertTrue(keepDetector.exists() && keepDetector.length() == 256L)

            // Second call is idempotent -> 0 bytes freed.
            assertEquals(0L, ModelManager.pruneRemovedModels(tempRoot))
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test fun lifecycleGuardHeadlessDefaultOptionBHandoffAndDecoupledMemoryPressure() {
        // 1. Headless cold-start defaults to appInBackground=true so finishing a worker unloads immediately.
        var unloads = 0
        val headless = LifecycleUnloadGuard { unloads++ }
        assertTrue(headless.isAppInBackground)
        headless.enterWorker()
        assertFalse(headless.shouldUnloadNow())
        assertTrue(headless.exitWorker(invokeCallback = false))
        assertTrue(headless.shouldUnloadNow())
        assertEquals("invokeCallback=false lets caller unload synchronously", 0, unloads)

        // 2. Option B handoff: enterWorker -> background -> exitWorker triggers immediate unload;
        //    if user returns to foreground BEFORE exitWorker, model stays warm.
        val guard = LifecycleUnloadGuard(initialInBackground = false) { unloads++ }
        assertFalse(guard.isAppInBackground)
        guard.enterWorker() // enterBackgroundHandoff()
        assertFalse(guard.onAppBackground(urgent = false))
        assertTrue(guard.isAppInBackground)
        assertEquals(0, unloads)
        assertTrue(guard.exitWorker(invokeCallback = false))
        assertTrue(guard.shouldUnloadNow())

        // Foreground bounce before handoff exit keeps warm model resident.
        guard.onAppForeground()
        assertFalse(guard.isAppInBackground)
        guard.enterWorker()
        assertFalse(guard.onAppBackground(urgent = false))
        guard.onAppForeground() // user returned before handoff completed
        assertFalse(guard.exitWorker(invokeCallback = false))
        assertFalse(guard.shouldUnloadNow())

        // 3. onMemoryPressure (e.g. foreground TRIM_MEMORY_RUNNING_CRITICAL) MUST NEVER flip appInBackground!
        assertFalse(guard.isAppInBackground)
        assertTrue(guard.onMemoryPressure(urgentAbortWorker = false, unloadIfIdle = true))
        assertFalse("Memory pressure must never corrupt appInBackground", guard.isAppInBackground)
        assertTrue(guard.shouldUnloadNow())
        guard.clearUrgentUnload()
        assertFalse(guard.shouldUnloadNow())

        // Active worker under non-critical pressure is NOT aborted; critical pressure aborts without flipping background.
        guard.enterWorker()
        assertFalse(guard.onMemoryPressure(urgentAbortWorker = false, unloadIfIdle = true))
        assertFalse(guard.isAppInBackground)
        assertTrue(guard.onMemoryPressure(urgentAbortWorker = true))
        assertFalse("Critical memory pressure must never corrupt appInBackground", guard.isAppInBackground)
        assertTrue(guard.shouldUnloadNow())
        guard.clearUrgentUnload()
        assertFalse(guard.exitWorker(invokeCallback = false))
    }

    @Test fun readerPrefetchHasPendingWorkPreOcrBatchResumeAndCancelCleanup() = runBlocking {
        val ready = mutableSetOf<Int>()
        val preOcrCalls = mutableListOf<List<Int>>()
        val translatedOrder = mutableListOf<Int>()
        val allReadySignal = CompletableDeferred<Unit>()
        var failPage0Once = true
        val pausedAfterFatal = CompletableDeferred<Unit>()
        var sawPage0Attempt = false

        val core = ReaderPrefetchCore(
            scope = this,
            isReady = { _, p, _, _ -> p in ready },
            processPage = { _, p, _, _, _ ->
                if (p == 0 && failPage0Once) {
                    failPage0Once = false
                    sawPage0Attempt = true
                    return@ReaderPrefetchCore // Simulate fatal foreground failure (page 0 not saved)
                }
                translatedOrder.add(p)
                ready.add(p)
            },
            onState = { _, _, inFlight, _ ->
                if (sawPage0Attempt && inFlight == null && ready.isEmpty()) {
                    pausedAfterFatal.complete(Unit)
                }
            },
            onAllReady = { allReadySignal.complete(Unit) },
            preOcrWindow = { _, pageIndices, _ ->
                preOcrCalls.add(pageIndices)
            }
        )

        assertFalse(core.hasPendingWork())
        core.request(ReaderPrefetchCore.Demand("ch", totalPages = 5, visiblePage = 0, language = "ja", profile = "litert_hymt3"))
        assertTrue("Pending work must be synchronously true right after request()", core.hasPendingWork())

        // Page 0 fails fatally -> preOcrWindow ran ONCE for [0, 1, 2], then loop parked with hasPendingWork == false.
        pausedAfterFatal.await()
        assertEquals(listOf(listOf(0, 1, 2)), preOcrCalls)
        assertFalse("Fatal foreground failure must pause without claiming pending work", core.hasPendingWork())

        // resumeIfNeeded() wakes parked loop and finishes [0, 1, 2] without re-running preOcrWindow!
        core.resumeIfNeeded()
        assertTrue(core.hasPendingWork())
        allReadySignal.await()
        assertFalse("hasPendingWork must be false once onAllReady fires", core.hasPendingWork())
        assertEquals(listOf(0, 1, 2), translatedOrder)
        assertEquals("preOcrWindow must be invoked once for the [0, 1, 2] batch", 1, preOcrCalls.size)
        core.stop()

        // Scope cancellation without stop() MUST still reset onForegroundDemand(false) in runLoop finally!
        val fgStates = mutableListOf<Boolean>()
        val entered = CompletableDeferred<Unit>()
        val childScope = CoroutineScope(coroutineContext + Job())
        val coreCancel = ReaderPrefetchCore(
            scope = childScope,
            isReady = { _, _, _, _ -> false },
            processPage = { _, _, _, _, _ ->
                entered.complete(Unit)
                CompletableDeferred<Unit>().await()
            },
            onForegroundDemand = { fgStates.add(it) }
        )
        coreCancel.request(ReaderPrefetchCore.Demand("ch2", totalPages = 3, visiblePage = 0, language = "ja", profile = "litert_hymt3"))
        entered.await()
        assertEquals(true, fgStates.last())
        childScope.cancel()
        childScope.coroutineContext[Job]?.join()
        assertEquals("runLoop finally must release foreground demand on cancellation", false, fgStates.last())
    }

    @Test fun batchRetryRethrowsCancellationAndMemoryPressureExceptions() {
        assertThrows(CancellationException::class.java) {
            Batch.translate(
                bubbles = lines,
                retryGenerate = { throw CancellationException("cancelled during retry") },
                generate = {
                    """[{"id":7,"ru":"Куда он делся?!"},{"id":19,"ru":"Кхм-кхм, кхм-кхм, кхм-кхм, кхм-кхм!..."}]"""
                }
            )
        }
        assertThrows(MemoryPressureException::class.java) {
            Batch.translate(
                bubbles = lines,
                retryGenerate = { throw MemoryPressureException("low mem") },
                generate = {
                    """[{"id":7,"ru":"Куда он делся?!"},{"id":19,"ru":"Кхм-кхм, кхм-кхм, кхм-кхм, кхм-кхм!..."}]"""
                }
            )
        }
        assertThrows(CancellationException::class.java) {
            Batch.translatePlamo3(
                language = "ja",
                bubbles = listOf(SpeechBubble(0, 0f, 0f, 1f, 1f, -1, "テスト"))
            ) { _, sampling ->
                if (sampling.seed == 1337) throw CancellationException("cancelled retry") else ""
            }
        }
    }

    @Test fun plamo3IntraPageAppendOnlyPrefixStabilityAcrossTenBubbles() {
        val prevPage = listOf(
            "前ページ0" to "Прошлая 0",
            "前ページ1" to "Прошлая 1",
            "前ページ2" to "Прошлая 2",
            "前ページ3" to "Прошлая 3"
        )
        val tenBubbles = (0 until 10).map { i ->
            SpeechBubble(i, 0f, i * 0.08f, 0.5f, (i + 1) * 0.08f, -1, "台詞番号$i です")
        }
        val expectedRu = (0 until 10).map { i -> "Реплика номер $i!" }
        val prompts = mutableListOf<String>()
        var callIdx = 0

        val translated = Batch.translatePlamo3(
            language = "ja",
            bubbles = tenBubbles,
            previousLines = prevPage
        ) { dynamicPrompt, sampling ->
            assertEquals("Clean bubbles must stay on greedy first pass", 0.0f, sampling.temp, 1e-4f)
            assertEquals(1, sampling.topK)
            prompts.add(dynamicPrompt)
            expectedRu[callIdx++]
        }

        assertEquals(expectedRu, translated.map { it.ru })
        assertEquals(10, prompts.size)
        // Only the last 2 pairs from previousLines seed a new page (preserving headroom for intra-page append-only growth).
        assertFalse("Older previousLines beyond takeLast(2) must not seed page", prompts[0].contains("前ページ0"))
        assertFalse("Older previousLines beyond takeLast(2) must not seed page", prompts[0].contains("前ページ1"))
        assertTrue(prompts[0].contains("前ページ2"))
        assertTrue(prompts[0].contains("前ページ3"))

        // CRITICAL KV LCP invariant: prompt for bubble k starts VERBATIM with prompt[k-1] + ru[k-1] across all 10 bubbles!
        for (k in 1 until 10) {
            val expectedPrefix = prompts[k - 1] + expectedRu[k - 1]
            assertTrue(
                "Bubble $k prompt must extend bubble ${k - 1} prompt verbatim for KV LCP reuse",
                prompts[k].startsWith(expectedPrefix)
            )
        }
        // Final bubble carries both previous-page seeds AND all 9 preceding intra-page translations.
        assertTrue(prompts[9].contains("Прошлая 2"))
        assertTrue(prompts[9].contains("Прошлая 3"))
        for (k in 0 until 9) {
            assertTrue("Bubble 9 prompt must retain bubble $k translation", prompts[9].contains(expectedRu[k]))
        }

        // Adversarial check: stochastic retry on bubble 4 reuses exact prompt[4], and bubble 5 extends prompt[4] + clean retry!
        val retryPrompts = mutableListOf<Pair<String, Int>>()
        val retryResult = Batch.translatePlamo3(
            language = "ja",
            bubbles = tenBubbles.take(6),
            previousLines = prevPage.takeLast(2)
        ) { dynamicPrompt, sampling ->
            retryPrompts.add(dynamicPrompt to sampling.seed)
            val tail = "<|plamo:tag|>output<|plamo:key|>lang<|plamo:val|>ru<|plamo:msg|>"
            val idx = tenBubbles.indexOfFirst { dynamicPrompt.endsWith("${it.original}$tail") }
            if (idx == 4 && sampling.seed == 0) "Утечка 漢字!" else expectedRu[idx]
        }
        assertEquals(expectedRu.take(6), retryResult.map { it.ru })
        assertEquals(7, retryPrompts.size) // 6 bubbles + 1 retry on bubble 4
        assertEquals("Retry prompt must match greedy prompt verbatim for KV LCP reuse", retryPrompts[4].first, retryPrompts[5].first)
        assertEquals(1337, retryPrompts[5].second)
        assertTrue(
            "Bubble 5 must extend bubble 4 prompt + clean retry output verbatim",
            retryPrompts[6].first.startsWith(retryPrompts[4].first + expectedRu[4])
        )
    }

    @Test fun plamo3ContextBudgetCapTrimsSafelyOnHugePages() {
        // 1. Pair-count cap (> 12 pairs): 16 bubbles + 2 previousLines -> append-only up to bubble 10 (12 pairs),
        //    single compaction to last 2 pairs before bubble 11, then append-only again for bubbles 12..15!
        val sixteenBubbles = (0 until 16).map { i ->
            SpeechBubble(i, 0f, 0f, 1f, 1f, -1, "短い台詞$i")
        }
        val sixteenRu = (0 until 16).map { i -> "Короткая реплика $i" }
        val prompts16 = mutableListOf<String>()
        var idx16 = 0
        Batch.translatePlamo3(
            language = "ja",
            bubbles = sixteenBubbles,
            previousLines = listOf("前A" to "Пред A", "前B" to "Пред B")
        ) { dynamicPrompt, _ ->
            prompts16.add(dynamicPrompt)
            sixteenRu[idx16++]
        }
        assertEquals(16, prompts16.size)
        for (k in 1..10) {
            assertTrue(
                "Bubbles 0..10 (up to 12 history pairs) must stay append-only at k=$k",
                prompts16[k].startsWith(prompts16[k - 1] + sixteenRu[k - 1])
            )
        }
        // Bubble 11 triggered one-shot compaction down to last 2 turns (bubbles 9 & 10).
        assertFalse("Compacted bubble 11 must drop oldest seed 前A", prompts16[11].contains("前A"))
        assertTrue("Compacted bubble 11 must retain recent bubble 9", prompts16[11].contains(sixteenRu[9]))
        assertTrue("Compacted bubble 11 must retain recent bubble 10", prompts16[11].contains(sixteenRu[10]))
        for (k in 12..15) {
            assertTrue(
                "Post-compaction bubbles must resume append-only KV prefix stability at k=$k",
                prompts16[k].startsWith(prompts16[k - 1] + sixteenRu[k - 1])
            )
        }
        for ((i, p) in prompts16.withIndex()) {
            val turnCount = Regex("<\\|plamo:tag\\|>input").findAll(p).count() - 1 // exclude current bubble input
            assertTrue("Bubble $i history turns ($turnCount) must stay <= ${Batch.PLAMO3_MAX_HISTORY_PAIRS}", turnCount <= Batch.PLAMO3_MAX_HISTORY_PAIRS)
        }

        // 2. Char-budget cap (> PLAMO3_MAX_HISTORY_CHARS): 12 long monologue bubbles must never overflow n_ctx=2048.
        val longBubbles = (0 until 12).map { i ->
            SpeechBubble(
                i, 0f, 0f, 1f, 1f, -1,
                "長い独白$i：昨夜から降り続いた雨は明け方になっても止まず、古い商店街の石畳を静かに濡らしていた。約束の時間まであと数分しかないのに、彼はまだ角の喫茶店の前で立ち尽くしている。"
            )
        }
        val longPrompts = mutableListOf<String>()
        var longIdx = 0
        Batch.translatePlamo3(language = "ja", bubbles = longBubbles) { dynamicPrompt, _ ->
            longPrompts.add(dynamicPrompt)
            "Длинный монолог ${longIdx++}: ночной ливень так и не утих к рассвету, тихо умывая старую брусчатку торговой улицы, пока герой ждал у кофейни."
        }
        assertEquals(12, longPrompts.size)
        var sawCharCompaction = false
        for ((i, p) in longPrompts.withIndex()) {
            // History prefix + single current bubble turn must always remain well under n_ctx=2048 tokens.
            val currentTurnStart = p.lastIndexOf("<|plamo:tag|>input<|plamo:key|>lang<|plamo:val|>ja<|plamo:msg|>")
            assertTrue(
                "Bubble $i history chars ($currentTurnStart) must stay <= ${Batch.PLAMO3_MAX_HISTORY_CHARS}",
                currentTurnStart <= Batch.PLAMO3_MAX_HISTORY_CHARS
            )
            if (i > 0 && p.length < longPrompts[i - 1].length) sawCharCompaction = true
        }
        assertTrue("Char-budget compaction must actually trigger across 12 long monologue bubbles", sawCharCompaction)

        // 3. Direct buildPlamo3Dynamic with oversized 20-pair history and 500-char current src stays safely bounded.
        val hugeHistory = (0 until 20).map { i ->
            ("過去の台詞$i" + "あ".repeat(120)) to ("Прошлая реплика $i " + "б".repeat(120))
        }
        val hugeCurrent = "現在の超長文" + "漢".repeat(500)
        val directPrompt = Batch.buildPlamo3Dynamic("ja", hugeCurrent, hugeHistory)
        val directHistoryLen = directPrompt.lastIndexOf("<|plamo:tag|>input<|plamo:key|>lang<|plamo:val|>ja<|plamo:msg|>")
        val expectedMaxWithHeadroom = Batch.PLAMO3_MAX_HISTORY_CHARS - (hugeCurrent.length - Batch.PLAMO3_HISTORY_ITEM_MAX_CHARS)
        assertTrue(
            "Direct buildPlamo3Dynamic must bound history ($directHistoryLen <= $expectedMaxWithHeadroom) when current bubble is oversized",
            directHistoryLen in 1..expectedMaxWithHeadroom
        )
        assertTrue("Direct buildPlamo3Dynamic must still include the current bubble", directPrompt.contains(hugeCurrent))
    }

    @Test fun gpuPacingPolicyAndLlamaTokenDelayResolution() {
        // 1. Foreground visible page on GPU: 0ms when cool, scaling cleanly under thermal pressure.
        for (gpuBackend in listOf(BackendKind.LLAMA_VULKAN, BackendKind.LLAMA_OPENCL)) {
            val fgCool = computeGpuPacing(gpuBackend, PowerMode.FOREGROUND, isPrefetch = false, PowerManager.THERMAL_STATUS_NONE)
            assertEquals(GpuPacingPlan.ZERO, fgCool)

            val fgLight = computeGpuPacing(gpuBackend, PowerMode.FOREGROUND, isPrefetch = false, PowerManager.THERMAL_STATUS_LIGHT)
            assertEquals(GpuPacingPlan(tokenDelayMs = 2, interBubblePauseMs = 35L, interPageCooldownMs = 0L), fgLight)

            val fgMod = computeGpuPacing(gpuBackend, PowerMode.FOREGROUND, isPrefetch = false, PowerManager.THERMAL_STATUS_MODERATE)
            assertEquals(GpuPacingPlan(tokenDelayMs = 5, interBubblePauseMs = 100L, interPageCooldownMs = 0L), fgMod)

            val fgSev = computeGpuPacing(gpuBackend, PowerMode.FOREGROUND, isPrefetch = false, PowerManager.THERMAL_STATUS_SEVERE)
            val fgCrit = computeGpuPacing(gpuBackend, PowerMode.FOREGROUND, isPrefetch = false, PowerManager.THERMAL_STATUS_CRITICAL)
            assertEquals(GpuPacingPlan(tokenDelayMs = 10, interBubblePauseMs = 250L, interPageCooldownMs = 0L), fgSev)
            assertEquals(fgSev, fgCrit)
        }

        // 2. Foreground lookahead prefetch on GPU: gentle pacing even when cool + monotonic thermal scaling.
        val pfCool = computeGpuPacing(BackendKind.LLAMA_VULKAN, PowerMode.FOREGROUND, isPrefetch = true, PowerManager.THERMAL_STATUS_NONE)
        val pfLight = computeGpuPacing(BackendKind.LLAMA_VULKAN, PowerMode.FOREGROUND, isPrefetch = true, PowerManager.THERMAL_STATUS_LIGHT)
        val pfMod = computeGpuPacing(BackendKind.LLAMA_VULKAN, PowerMode.FOREGROUND, isPrefetch = true, PowerManager.THERMAL_STATUS_MODERATE)
        val pfSev = computeGpuPacing(BackendKind.LLAMA_VULKAN, PowerMode.FOREGROUND, isPrefetch = true, PowerManager.THERMAL_STATUS_SEVERE)
        assertEquals(GpuPacingPlan(tokenDelayMs = 3, interBubblePauseMs = 60L, interPageCooldownMs = 300L), pfCool)
        assertTrue(pfCool.tokenDelayMs < pfLight.tokenDelayMs && pfLight.tokenDelayMs < pfMod.tokenDelayMs && pfMod.tokenDelayMs < pfSev.tokenDelayMs)
        assertTrue(pfCool.interBubblePauseMs < pfLight.interBubblePauseMs && pfLight.interBubblePauseMs < pfMod.interBubblePauseMs && pfMod.interBubblePauseMs < pfSev.interBubblePauseMs)
        assertTrue(pfCool.interPageCooldownMs < pfLight.interPageCooldownMs && pfLight.interPageCooldownMs < pfMod.interPageCooldownMs && pfMod.interPageCooldownMs < pfSev.interPageCooldownMs)

        // Foreground promotion (isPrefetch true -> false) drops delay back to foreground speed immediately.
        val promoted = computeGpuPacing(BackendKind.LLAMA_VULKAN, PowerMode.FOREGROUND, isPrefetch = false, PowerManager.THERMAL_STATUS_NONE)
        assertEquals(0, promoted.tokenDelayMs)
        assertEquals(0L, promoted.interBubblePauseMs)
        assertEquals(0L, promoted.interPageCooldownMs)

        // 3. BACKGROUND_ECO on GPU: eco delay when cool (~8ms) scaling up to 20ms on severe thermal + inter-bubble pause.
        val ecoCool = computeGpuPacing(BackendKind.LLAMA_VULKAN, PowerMode.BACKGROUND_ECO, isPrefetch = false, PowerManager.THERMAL_STATUS_NONE)
        val ecoLight = computeGpuPacing(BackendKind.LLAMA_VULKAN, PowerMode.BACKGROUND_ECO, isPrefetch = true, PowerManager.THERMAL_STATUS_LIGHT)
        val ecoMod = computeGpuPacing(BackendKind.LLAMA_VULKAN, PowerMode.BACKGROUND_ECO, isPrefetch = true, PowerManager.THERMAL_STATUS_MODERATE)
        val ecoSev = computeGpuPacing(BackendKind.LLAMA_VULKAN, PowerMode.BACKGROUND_ECO, isPrefetch = true, PowerManager.THERMAL_STATUS_SEVERE)
        assertEquals(8, ecoCool.tokenDelayMs)
        assertTrue(ecoCool.interBubblePauseMs > 0L)
        assertEquals(0L, ecoCool.interPageCooldownMs) // inter-page cooldown in eco is owned by paceForBackgroundEco()
        assertTrue(ecoCool.tokenDelayMs < ecoLight.tokenDelayMs && ecoLight.tokenDelayMs < ecoMod.tokenDelayMs && ecoMod.tokenDelayMs < ecoSev.tokenDelayMs)
        assertEquals(20, ecoSev.tokenDelayMs)

        // 4. Non-llama-GPU backends ALWAYS get zero GPU pacing (reset/no-op).
        for (nonGpu in listOf(BackendKind.LLAMA_CPU, BackendKind.LITERT_GPU, BackendKind.LITERT_CPU, BackendKind.LITERT_NPU)) {
            assertEquals(
                GpuPacingPlan.ZERO,
                computeGpuPacing(nonGpu, PowerMode.BACKGROUND_ECO, isPrefetch = true, PowerManager.THERMAL_STATUS_CRITICAL)
            )
            assertEquals(
                GpuPacingPlan.ZERO,
                computeGpuPacing(nonGpu, PowerMode.FOREGROUND, isPrefetch = true, PowerManager.THERMAL_STATUS_SEVERE)
            )
        }

        // 5. LlamaEngine token-delay resolution: default eco fallback when unoverridden, explicit clamp, 0 on CPU.
        assertEquals(0, LlamaEngine.resolveLlamaGpuTokenDelayMs(BackendKind.LLAMA_VULKAN, PowerMode.FOREGROUND, explicitDelayMs = null))
        assertEquals(8, LlamaEngine.resolveLlamaGpuTokenDelayMs(BackendKind.LLAMA_VULKAN, PowerMode.BACKGROUND_ECO, explicitDelayMs = null))
        assertEquals(8, LlamaEngine.resolveLlamaGpuTokenDelayMs(BackendKind.LLAMA_OPENCL, PowerMode.BACKGROUND_ECO, explicitDelayMs = null))
        assertEquals(0, LlamaEngine.resolveLlamaGpuTokenDelayMs(BackendKind.LLAMA_CPU, PowerMode.BACKGROUND_ECO, explicitDelayMs = null))
        assertEquals(3, LlamaEngine.resolveLlamaGpuTokenDelayMs(BackendKind.LLAMA_VULKAN, PowerMode.FOREGROUND, explicitDelayMs = 3))
        assertEquals(0, LlamaEngine.resolveLlamaGpuTokenDelayMs(BackendKind.LLAMA_VULKAN, PowerMode.BACKGROUND_ECO, explicitDelayMs = 0))
        assertEquals(0, LlamaEngine.resolveLlamaGpuTokenDelayMs(BackendKind.LLAMA_VULKAN, PowerMode.FOREGROUND, explicitDelayMs = -10))
        assertEquals(200, LlamaEngine.resolveLlamaGpuTokenDelayMs(BackendKind.LLAMA_VULKAN, PowerMode.FOREGROUND, explicitDelayMs = 500))
        assertEquals(0, LlamaEngine.resolveLlamaGpuTokenDelayMs(BackendKind.LLAMA_CPU, PowerMode.FOREGROUND, explicitDelayMs = 15))
    }

    @Test fun tilesReturnsSingleTileForNormalMangaAndSpreadsAndCleanStripsForWebtoons() {
        // Normal manga pages and standard double-page spreads must NOT be split into redundant overlapping tiles.
        assertEquals(listOf(Box(0, 0, 1000, 1600)), tiles(1000, 1600))
        assertEquals(listOf(Box(0, 0, 1125, 1600)), tiles(1125, 1600))
        assertEquals(listOf(Box(0, 0, 2000, 1500)), tiles(2000, 1500))
        assertEquals(listOf(Box(0, 0, 2200, 1600)), tiles(2200, 1600))

        // Tall webtoons must be covered end-to-end by overlapping strips without tiny >85% overlap trailing slivers.
        val webtoon = tiles(800, 6000)
        assertTrue("Webtoon 800x6000 must produce multiple vertical tiles", webtoon.size >= 5)
        assertEquals(0, webtoon.first().y0)
        assertEquals(6000, webtoon.last().y1)
        assertTrue(webtoon.all { it.x0 == 0 && it.x1 == 800 })
        for ((a, b) in webtoon.zipWithNext()) {
            assertTrue("Adjacent tiles must advance monotonically: $a -> $b", b.y0 > a.y0)
            assertTrue("Adjacent tiles must overlap so seam bubbles are never cut: $a -> $b", a.y1 > b.y0)
            val overlapFrac = (a.y1 - b.y0).toFloat() / a.height
            assertTrue("Overlap must be >= 25% ($overlapFrac) for $a -> $b", overlapFrac >= 0.24f)
            assertTrue("Overlap must stay <= 85% (no tiny trailing sliver, got $overlapFrac) for $a -> $b", overlapFrac <= 0.85f)
        }

        // Giant 19,000px webtoon also stays free of >85% trailing slivers.
        val giant = tiles(720, 19_000)
        assertEquals(0, giant.first().y0)
        assertEquals(19_000, giant.last().y1)
        for ((a, b) in giant.zipWithNext()) {
            val overlapFrac = (a.y1 - b.y0).toFloat() / a.height
            assertTrue("Giant webtoon overlap must stay in [0.24, 0.85], got $overlapFrac", overlapFrac in 0.24f..0.85f)
        }
    }

    @Test fun matchMlKitLinesToBubblesHandlesMultiLineSplitAdjacentElementsAndFallback() {
        val leftBubble = Box(50, 100, 220, 260, 0.92f)
        val rightBubble = Box(236, 100, 420, 260, 0.90f)
        val missedBubble = Box(500, 400, 560, 460, 0.85f)
        val tightBubble = Box(80, 320, 220, 390, 0.88f)
        val bubbles = listOf(leftBubble, rightBubble, missedBubble, tightBubble)

        val lines = listOf(
            // Single ML Kit line accidentally spanning BOTH leftBubble and rightBubble -> must split by elements!
            OcrTextLine(
                text = "HOLD ON! NOT SO FAST!",
                box = Box(62, 120, 408, 148),
                elements = listOf(
                    OcrTextElement("HOLD", Box(62, 121, 125, 148)),
                    OcrTextElement("ON!", Box(132, 120, 178, 147)),
                    OcrTextElement("NOT", Box(246, 120, 294, 147)),
                    OcrTextElement("SO", Box(300, 121, 332, 148)),
                    OcrTextElement("FAST!", Box(338, 120, 408, 148))
                )
            ),
            // Second & third lines inside leftBubble with hyphenated linebreak + slight Y jitter across same row.
            OcrTextLine("THIS IS A PRO-", Box(64, 162, 205, 188)),
            OcrTextLine("BLEM!", Box(78, 196, 165, 222)),
            // Second line inside rightBubble merged with stray outside SFX element -> stray SFX must be dropped!
            OcrTextLine(
                text = "RUN AWAY! BOOM",
                box = Box(250, 165, 580, 195),
                elements = listOf(
                    OcrTextElement("RUN", Box(250, 166, 300, 193)),
                    OcrTextElement("AWAY!", Box(308, 165, 395, 194)),
                    OcrTextElement("BOOM", Box(510, 168, 580, 195))
                )
            ),
            // Slightly tight detector box: text overhangs left edge by 5px (within 8px tolerance margin).
            OcrTextLine("I'M OK!", Box(75, 340, 215, 370)),
            // Pure background SFX far outside every bubble -> must be ignored.
            OcrTextLine("MENACING", Box(650, 50, 780, 90))
        )

        val matched = matchMlKitLinesToBubbles(bubbles, lines, language = "en")
        assertEquals(4, matched.size)
        assertEquals("Hold on! This is a problem!", matched[0])
        assertEquals("Not so fast! Run away!", matched[1])
        assertEquals("Unmatched bubble must return empty string to trigger fixed-canvas fallback", "", matched[2])
        assertEquals("I'm OK!", matched[3])

        // Vertical spanning line across two stacked bubbles must also split cleanly by elements.
        val topBubble = Box(100, 50, 220, 180, 0.9f)
        val botBubble = Box(100, 210, 220, 340, 0.9f)
        val verticalSpan = listOf(
            OcrTextLine(
                text = "你好世界",
                box = Box(145, 70, 175, 320),
                elements = listOf(
                    OcrTextElement("你", Box(145, 70, 175, 110)),
                    OcrTextElement("好", Box(145, 118, 175, 160)),
                    OcrTextElement("世", Box(145, 225, 175, 268)),
                    OcrTextElement("界", Box(145, 275, 175, 320))
                )
            )
        )
        assertEquals(
            listOf("你好", "世界"),
            matchMlKitLinesToBubbles(listOf(topBubble, botBubble), verticalSpan, language = "zh")
        )
    }

    @Test fun detectScaledLetterboxMatchesDetectPixelsPlanarInputAndCoordinates() {
        // 1. Verify exact planar CHW equivalence on a 1:1 1024x768 tile (top/bottom padded with PAD_GRAY=114).
        val srcW = 1024
        val srcH = 768
        val srcPixels = IntArray(srcW * srcH) { idx ->
            val x = idx % srcW
            val y = idx / srcW
            val r = (x * 255) / (srcW - 1)
            val g = (y * 255) / (srcH - 1)
            val b = ((x + y) * 127) / (srcW + srcH - 2)
            (0xff shl 24) or (r shl 16) or (g shl 8) or b
        }
        val lb = computeLetterbox(srcW, srcH, ComicDetector.SIDE)
        assertEquals(1.0f, lb.scale, 1e-6f)
        assertEquals(0.0f, lb.left, 1e-6f)
        assertEquals(128.0f, lb.top, 1e-6f)

        val padArgb = (0xff shl 24) or (ComicDetector.PAD_GRAY shl 16) or (ComicDetector.PAD_GRAY shl 8) or ComicDetector.PAD_GRAY
        val letterbox1024 = IntArray(ComicDetector.SIDE * ComicDetector.SIDE) { padArgb }
        for (y in 0 until srcH) {
            System.arraycopy(srcPixels, y * srcW, letterbox1024, (y + 128) * ComicDetector.SIDE, srcW)
        }

        val flatBilinear = FloatArray(ComicDetector.SIDE * ComicDetector.SIDE * 3)
        val flatPacked = FloatArray(ComicDetector.SIDE * ComicDetector.SIDE * 3)
        fillBilinearLetterbox(srcPixels, srcW, srcH, lb.scale, lb.left, lb.top, flatBilinear, ComicDetector.SIDE)
        packLetterboxPixels(letterbox1024, flatPacked, ComicDetector.SIDE)
        for (i in flatBilinear.indices) {
            assertEquals("Planar mismatch at index $i", flatBilinear[i], flatPacked[i], 1e-5f)
        }

        // 2. Verify decodeComicDetections produces identical page-coordinate Boxes for both paths,
        //    including non-zero tile offsets and subsampled regions.
        val detData = floatArrayOf(
            // High-confidence bubble 1 at letterbox center (320, 400), size 180x120
            320f, 400f, 180f, 120f, 0.95f, 0.90f, 0.10f,
            // High-confidence bubble 2 at letterbox center (760, 620), size 140x200
            760f, 620f, 140f, 200f, 0.92f, 0.12f, 0.88f,
            // Low-confidence noise box below 0.32 -> must be filtered out
            500f, 500f, 80f, 80f, 0.20f, 0.50f, 0.50f
        )
        val region = Box(100, 2400, 2148, 3936) // 2x subsampled region (2048x1536 -> 1024x768)
        val boxesFromBilinear = decodeComicDetections(
            det = FloatBuffer.wrap(detData),
            seg = null,
            flat = flatBilinear,
            side = ComicDetector.SIDE,
            region = region,
            scale = lb.scale,
            left = lb.left,
            top = lb.top,
            srcW = srcW,
            srcH = srcH
        )
        val boxesFromScaled = decodeComicDetections(
            det = FloatBuffer.wrap(detData),
            seg = null,
            flat = flatPacked,
            side = ComicDetector.SIDE,
            region = region,
            scale = lb.scale,
            left = lb.left,
            top = lb.top,
            srcW = srcW,
            srcH = srcH
        )
        assertEquals(2, boxesFromBilinear.size)
        assertEquals(boxesFromBilinear, boxesFromScaled)

        // 3. Verify coordinate round-trip across portrait (1000x1600), spread (2200x1600), and upscaled small tile (400x300).
        for ((w, h) in listOf(1000 to 1600, 2200 to 1600, 400 to 300)) {
            val t = computeLetterbox(w, h, ComicDetector.SIDE)
            val fullRegion = Box(0, 0, w, h)
            val pageBox = Box(w / 5, h / 4, w * 4 / 5, h * 3 / 4, 0.9f)
            val inLetterbox = Box(
                (t.left + pageBox.x0 * t.scale).toInt(),
                (t.top + pageBox.y0 * t.scale).toInt(),
                (t.left + pageBox.x1 * t.scale).toInt(),
                (t.top + pageBox.y1 * t.scale).toInt(),
                0.9f
            )
            val mappedBack = mapLetterboxBoxToRegion(inLetterbox, fullRegion, t.scale, t.left, t.top, w, h)
            assertTrue("Mapped x0 (${mappedBack.x0}) near ${pageBox.x0} for ${w}x$h", kotlin.math.abs(mappedBack.x0 - pageBox.x0) <= 3)
            assertTrue("Mapped y0 (${mappedBack.y0}) near ${pageBox.y0} for ${w}x$h", kotlin.math.abs(mappedBack.y0 - pageBox.y0) <= 3)
            assertTrue("Mapped x1 (${mappedBack.x1}) near ${pageBox.x1} for ${w}x$h", kotlin.math.abs(mappedBack.x1 - pageBox.x1) <= 3)
            assertTrue("Mapped y1 (${mappedBack.y1}) near ${pageBox.y1} for ${w}x$h", kotlin.math.abs(mappedBack.y1 - pageBox.y1) <= 3)
        }
    }

    @Test fun onnxOptCacheKeyInvalidatesOnFileChangeAndArgmaxFindsExactWinner() {
        val tempDir = Files.createTempDirectory("koma-onnx-cache-test").toFile()
        try {
            val cacheDir = File(tempDir, "cache")
            val detector = File(tempDir, "comic-text-detector.onnx").apply { writeBytes(ByteArray(64) { 3 }) }
            val model = File(tempDir, "encoder_int8.onnx").apply { writeBytes(ByteArray(128) { 1 }) }
            val decoder = File(tempDir, "decoder_int8.onnx").apply { writeBytes(ByteArray(128) { 4 }) }
            assertFalse("ComicDetector CNN must skip ORT disk cache (XNNPACK com.ms.internal.nhwc::Conv)", Onnx.supportsOrtDiskCache(detector))
            assertTrue(Onnx.supportsOrtDiskCache(model))
            assertTrue(Onnx.supportsOrtDiskCache(decoder))

            val key1 = Onnx.optCacheFile(model, cacheDir, large = false)
            assertEquals("onnx_opt", key1.parentFile?.name)
            assertTrue(key1.name.endsWith(".ort"))
            assertTrue(key1.name.contains("128"))
            assertTrue(key1.name.contains("v2_all_cpu"))

            // Size change invalidates cache filename.
            model.writeBytes(ByteArray(256) { 2 })
            val key2 = Onnx.optCacheFile(model, cacheDir, large = false)
            assertNotEquals(key1.name, key2.name)

            // Opt mode difference (large BASIC vs small ALL+CPU) produces distinct cache files.
            val keyLarge = Onnx.optCacheFile(model, cacheDir, large = true)
            assertNotEquals(key2.name, keyLarge.name)
            assertTrue(keyLarge.name.contains("v2_basic"))

            // Bulk-read Greedy argmax helper picks exact winner across negative and positive logits.
            assertEquals(0, Onnx.argmax(floatArrayOf(5.0f, 1.0f, -2.0f)))
            assertEquals(2, Onnx.argmax(floatArrayOf(-9.5f, -3.2f, -1.1f, -4.0f)))
            assertEquals(3, Onnx.argmax(floatArrayOf(0.0f, 1.2f, 1.2f, 4.75f)))
            assertEquals(0, Onnx.argmax(floatArrayOf(-12.3f)))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun directMlKitBubblesMergeSameBubbleClampNeighborPaddingAndDeduplicateTiles() {
        val blocks = listOf(
            // Two tightly stacked blocks inside the SAME speech bubble -> should merge into 1 bubble.
            OcrTextBlock(
                box = Box(100, 100, 260, 130),
                lines = listOf(OcrTextLine("WAIT A", Box(100, 100, 260, 130)))
            ),
            OcrTextBlock(
                box = Box(110, 138, 250, 168),
                lines = listOf(OcrTextLine("SECOND!", Box(110, 138, 250, 168)))
            ),
            // Duplicate of the first block from an overlapping webtoon tile -> should be deduplicated.
            OcrTextBlock(
                box = Box(102, 101, 259, 131),
                lines = listOf(OcrTextLine("WAIT A", Box(102, 101, 259, 131)))
            ),
            // Closely neighboring right bubble (only 12px horizontal gap) -> must stay separate & non-overlapping after pad.
            OcrTextBlock(
                box = Box(272, 105, 420, 165),
                lines = listOf(
                    OcrTextLine("WHO ARE", Box(272, 105, 420, 132)),
                    OcrTextLine("YOU?!", Box(290, 136, 400, 165))
                )
            ),
            // Isolated noise punctuation -> dropped.
            OcrTextBlock(
                box = Box(600, 600, 610, 614),
                lines = listOf(OcrTextLine(".", Box(600, 600, 610, 614)))
            )
        )

        val bubbles = buildMlKitDirectBubbles(blocks, pageWidth = 1000, pageHeight = 1400, language = "en")
        assertEquals(2, bubbles.size)
        assertEquals("Wait a second!", bubbles[0].text)
        assertEquals("Who are you?!", bubbles[1].text)
        // Clamped padding guarantees zero overlap between the two adjacent bubbles.
        assertEquals(0, bubbles[0].box.intersectionArea(bubbles[1].box))
        assertTrue(bubbles[0].box.x1 <= bubbles[1].box.x0)
    }

    @Test
    fun onnxExecPolicyAvoidsLittleCoreStarvationWhenCoolInBackground() {
        // Cool foreground: full perf threads, default priority (0).
        val fgCool = Onnx.resolveExecPolicy(perfCores = 4, backgroundEco = false, thermalStatus = 0)
        assertEquals(4, fgCool.threads)
        assertEquals(0, fgCool.threadPriority)

        // Cool background (Pixel at 49C, Thermal Status 0): 4 threads, gentle priority +4 (NOT +10 bg cgroup!).
        val bgCool = Onnx.resolveExecPolicy(perfCores = 4, backgroundEco = true, thermalStatus = 0)
        assertTrue(bgCool.threads >= 3)
        assertTrue(bgCool.threadPriority in 1..6)

        // Moderate/Severe background: throttles down to 1-2 threads and THREAD_PRIORITY_BACKGROUND (+10).
        val bgMod = Onnx.resolveExecPolicy(perfCores = 4, backgroundEco = true, thermalStatus = 2)
        assertEquals(2, bgMod.threads)
        assertEquals(10, bgMod.threadPriority)

        val bgSev = Onnx.resolveExecPolicy(perfCores = 4, backgroundEco = true, thermalStatus = 3)
        assertEquals(1, bgSev.threads)
        assertEquals(10, bgSev.threadPriority)
    }

    @Test
    fun directMlKitFiltersSfxKatakanaNoiseAndPageNumbersWhilePreservingShortRealBubbles() {
        val blocks = listOf(
            // Real 1-line colored bubble ("DAMN..."), solid bg, normal conf, straight angle -> KEEP.
            OcrTextBlock(
                box = Box(200, 60, 270, 80),
                lines = listOf(OcrTextLine("DAMN...", Box(200, 60, 270, 80), confidence = 0.67f, angle = 0f)),
                bgUniformity = 1.0f
            ),
            // Real bubble whose trailing punctuation line has low confidence -> MUST merge before noise filter!
            OcrTextBlock(
                box = Box(460, 1085, 536, 1170),
                lines = listOf(
                    OcrTextLine("WHAT'RE", Box(462, 1085, 536, 1126), confidence = 0.73f, angle = 0f),
                    OcrTextLine("DOING", Box(470, 1135, 530, 1152), confidence = 0.73f, angle = 0f)
                ),
                bgUniformity = 1.0f
            ),
            OcrTextBlock(
                box = Box(492, 1158, 512, 1176),
                lines = listOf(OcrTextLine("?!", Box(492, 1158, 512, 1176), confidence = 0.44f, angle = 0f)),
                bgUniformity = 1.0f
            ),
            // Tilted standalone SFX ("SHUDDER", 14.8 deg) -> DROP.
            OcrTextBlock(
                box = Box(630, 838, 720, 882),
                lines = listOf(OcrTextLine("SHUDDER", Box(630, 838, 720, 882), confidence = 0.57f, angle = 14.8f)),
                bgUniformity = 0.77f
            ),
            // Low-confidence SFX on busy art ("VZZT", 0.34) -> DROP.
            OcrTextBlock(
                box = Box(163, 1490, 248, 1540),
                lines = listOf(OcrTextLine("VZZT", Box(163, 1490, 248, 1540), confidence = 0.34f, angle = -12.8f)),
                bgUniformity = 0.38f
            ),
            // Vertical katakana misread ("Kk", 89.4 deg, 0.39) -> DROP.
            OcrTextBlock(
                box = Box(562, 1299, 631, 1466),
                lines = listOf(OcrTextLine("Kk", Box(562, 1299, 631, 1466), confidence = 0.39f, angle = 89.4f)),
                bgUniformity = 0.88f
            ),
            // Short noisy SFX on busy art ("HAA", unif=0.42, conf=0.55) -> DROP.
            OcrTextBlock(
                box = Box(580, 612, 605, 626),
                lines = listOf(OcrTextLine("HAA", Box(580, 612, 605, 626), confidence = 0.55f, angle = 0f)),
                bgUniformity = 0.42f
            ),
            // Bottom-margin page number ("72") -> DROP.
            OcrTextBlock(
                box = Box(900, 1520, 930, 1540),
                lines = listOf(OcrTextLine("72", Box(900, 1520, 930, 1540), confidence = 0.92f, angle = 0f)),
                bgUniformity = 1.0f
            ),
            // Isolated single-letter art stroke ("p") -> DROP.
            OcrTextBlock(
                box = Box(820, 420, 845, 434),
                lines = listOf(OcrTextLine("p", Box(820, 420, 845, 434), confidence = 0.72f, angle = 0f)),
                bgUniformity = 0.90f
            )
        )

        val bubbles = buildMlKitDirectBubbles(blocks, pageWidth = 1115, pageHeight = 1600, language = "en")
        assertEquals(listOf("Damn...", "What're doing ?!"), bubbles.map { it.text })
    }

    @Test
    fun batchTranslationSkipsNonTranslatablePunctuationAndNumbers() {
        val bubbles = listOf(
            SpeechBubble(0, 0f, 0f, 0.2f, 0.2f, -1, "..."),
            SpeechBubble(1, 0.2f, 0f, 0.5f, 0.2f, -1, "Wait!"),
            SpeechBubble(2, 0.5f, 0f, 0.7f, 0.2f, -1, "1868"),
            SpeechBubble(3, 0.7f, 0f, 0.9f, 0.2f, -1, "?!")
        )
        var plamoCalls = 0
        val plamoOut = Batch.translatePlamo3("en", bubbles) { _, _ ->
            plamoCalls++
            "Подожди!"
        }
        assertEquals(1, plamoCalls)
        assertEquals(listOf("...", "Подожди!", "1868", "?!"), plamoOut.map { it.ru })

        var batchCalls = 0
        val batchOut = Batch.translate(bubbles, retryGenerate = null) { batch ->
            batchCalls++
            assertEquals(listOf(1), batch.map { it.id })
            """[{"id":1,"ru":"Постой!"}]"""
        }
        assertEquals(1, batchCalls)
        assertEquals(listOf("...", "Постой!", "1868", "?!"), batchOut.map { it.ru })
    }
}
