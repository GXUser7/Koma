package app.koma.reader.ml

import app.koma.reader.Preferences
import app.koma.reader.storage.TaskLiveInfo
import app.koma.reader.storage.buildTaskLiveInfo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LazyLoadTest {

    private class FakeLlmEngine(
        private val events: MutableList<String>,
        private val reply: (String) -> String = { "Перевод!" }
    ) : LlmEngine {
        var loadCalls = 0
        var generateCalls = 0
        var unloadCalls = 0

        override val activeBackend: BackendKind = BackendKind.LLAMA_VULKAN
        override var loadedModelPath: String? = null
            private set
        override val isLoaded: Boolean
            get() = loadedModelPath != null

        override fun load(
            modelPath: String,
            nCtx: Int,
            preferGpu: Boolean,
            onProgress: EngineProgressListener?
        ) {
            loadCalls++
            loadedModelPath = modelPath
            events.add("llm-load")
        }

        override fun preparePrefix(prefixText: String, onProgress: EngineProgressListener?): Boolean {
            events.add("llm-prefix")
            return true
        }

        override fun generate(
            dynamicPrompt: String,
            grammar: String?,
            jsonSchema: String?,
            sampling: SamplingConfig,
            onProgress: EngineProgressListener?
        ): GenerationResult {
            generateCalls++
            events.add("llm-generate")
            return GenerationResult(
                text = reply(dynamicPrompt),
                stats = GenerationStats(
                    backend = activeBackend,
                    prefillMs = 10L,
                    decodeMs = 20L,
                    promptTokens = 16,
                    outputTokens = 4,
                    prefixReused = true
                )
            )
        }

        override fun cancel() {}

        override fun unload() {
            if (loadedModelPath != null) {
                unloadCalls++
                loadedModelPath = null
                events.add("llm-unload")
            }
        }
    }

    private fun bubble(id: Int, text: String, ru: String = "") =
        SpeechBubble(id, 0.1f, 0.1f, 0.4f, 0.3f, -1, text, ru)

    @Test
    fun shouldInvokeTranslatorRejectsRuDisabledCachedAndNonTranslatablePages() {
        val foreignBubbles = listOf(bubble(0, "Wait a second!"))
        val nonTranslatableBubbles = listOf(
            bubble(0, "..."),
            bubble(1, "?!"),
            bubble(2, "1868"),
            bubble(3, "   "),
            bubble(4, "—"),
            bubble(5, "♡")
        )

        // Russian chapters NEVER invoke translator regardless of enabled flag or bubbles.
        assertFalse(shouldInvokeTranslator("ru", "plamo3_2b", null, foreignBubbles, enabled = true))
        assertFalse(shouldInvokeTranslator("RU-ru", "plamo3_2b", null, foreignBubbles, enabled = true))

        // Translation disabled in Reader NEVER invokes translator.
        assertFalse(shouldInvokeTranslator("en", "plamo3_2b", null, foreignBubbles, enabled = false))
        assertFalse(shouldInvokeTranslator("ja", "plamo3_2b", null, foreignBubbles, enabled = false))

        // Already-cached page for the active profile NEVER invokes translator.
        val cachedPage = TranslatedPage(
            width = 800,
            height = 1200,
            language = "en",
            bubbles = listOf(bubble(0, "Wait a second!", "Погоди секунду!")),
            profile = "plamo3_2b"
        )
        assertFalse(shouldInvokeTranslator("en", "plamo3_2b", cachedPage, foreignBubbles, enabled = true))

        // Empty or non-translatable-only pages NEVER invoke translator.
        assertFalse(shouldInvokeTranslator("en", "plamo3_2b", null, emptyList(), enabled = true))
        assertFalse(shouldInvokeTranslator("ja", "plamo3_2b", null, nonTranslatableBubbles, enabled = true))

        // Non-translatable pass-through preserves trimmed symbols verbatim.
        assertEquals(
            listOf("...", "?!", "1868", "", "—", "♡"),
            passThroughNonTranslatable(nonTranslatableBubbles).map { it.ru }
        )

        // Untranslated (or different-profile cached) foreign page with >= 1 translatable bubble DOES invoke translator.
        assertTrue(shouldInvokeTranslator("en", "plamo3_2b", null, foreignBubbles, enabled = true))
        assertTrue(shouldInvokeTranslator("ja", "plamo3_2b", null, listOf(bubble(0, "..."), bubble(1, "待って！")), enabled = true))
        assertTrue(shouldInvokeTranslator("en", "plamo3_2b", cachedPage.copy(profile = ""), foreignBubbles, enabled = true))
        assertTrue(shouldInvokeTranslator("en", "hymt3", cachedPage, foreignBubbles, enabled = true))
    }

    @Test
    fun lazyPipelineLoadsLlmOnlyWhenUntranslatedTranslatableForeignBubbleExists() = runBlocking {
        val events = mutableListOf<String>()
        val engine = FakeLlmEngine(events)
        val room = mutableMapOf<Int, TranslatedPage>()
        var ocrRuns = 0

        val pageOcrFixtures = mapOf(
            0 to TranslatedPage(800, 1200, "en", emptyList()), // pure cover art
            1 to TranslatedPage(800, 1200, "en", listOf(bubble(0, "..."), bubble(1, "?!"), bubble(2, "1868"))),
            2 to TranslatedPage(800, 1200, "en", listOf(bubble(0, "   "), bubble(1, "—"))),
            3 to TranslatedPage(800, 1200, "en", listOf(bubble(0, "..."), bubble(1, "Watch out!")))
        )

        suspend fun runLazyPage(pageIdx: Int, language: String, profile: String, enabled: Boolean): TranslatedPage? {
            val lang = language.lowercase().substringBefore('-')
            if (!enabled || lang == "ru") return null
            val existing = room[pageIdx]?.takeIf { it.language == lang && it.profile == profile }
            if (existing != null) return existing
            return Stages.process(
                cached = null,
                language = lang,
                profile = profile,
                loadCached = { room[pageIdx] },
                open = {
                    events.add("ocr-open-$pageIdx")
                    AutoCloseable { events.add("ocr-close-$pageIdx") }
                },
                recognize = {
                    ocrRuns++
                    events.add("ocr-scan-$pageIdx")
                    pageOcrFixtures.getValue(pageIdx)
                },
                translate = { page ->
                    if (!hasTranslatableBubbles(page.bubbles)) {
                        passThroughNonTranslatable(page.bubbles)
                    } else {
                        if (!engine.isLoaded) engine.load("/models/$profile.gguf")
                        Batch.translatePlamo3(lang, page.bubbles) { prompt, _ ->
                            engine.generate(prompt).text
                        }
                    }
                },
                save = { saved ->
                    room[pageIdx] = saved
                    events.add("save-$pageIdx:${saved.profile}")
                }
            )
        }

        // 1. RU chapter & translation OFF: zero OCR, zero LLM load.
        assertNull(runLazyPage(3, "ru", "plamo3_2b", enabled = true))
        assertNull(runLazyPage(3, "en", "plamo3_2b", enabled = false))
        assertEquals(0, ocrRuns)
        assertEquals(0, engine.loadCalls)
        assertFalse(engine.isLoaded)

        // 2. Pages 0, 1, 2 have 0 bubbles or only punctuation/digits/whitespace -> OCR runs, ZERO LLM load!
        val allReady = CompletableDeferred<Unit>()
        val core = ReaderPrefetchCore(
            scope = this,
            isReady = { _, idx, lang, prof ->
                room[idx]?.let { it.language == lang && it.profile == prof } == true
            },
            processPage = { _, idx, lang, prof, _ ->
                runLazyPage(idx, lang, prof, enabled = true)
            },
            onAllReady = { if (!allReady.isCompleted) allReady.complete(Unit) }
        )
        core.request(ReaderPrefetchCore.Demand("ch-art", totalPages = 3, visiblePage = 0, language = "en", profile = "plamo3_2b"))
        allReady.await()
        core.stop()

        assertEquals(3, ocrRuns)
        assertEquals("Empty & punctuation-only pages must NEVER load LLM", 0, engine.loadCalls)
        assertEquals(0, engine.generateCalls)
        assertFalse(engine.isLoaded)
        assertEquals("plamo3_2b", room[0]?.profile)
        assertEquals(listOf("...", "?!", "1868"), room[1]?.bubbles?.map { it.ru })
        assertEquals(listOf("", "—"), room[2]?.bubbles?.map { it.ru })

        // 3. Re-opening already-cached page 1 -> zero extra OCR, zero LLM load.
        runLazyPage(1, "en", "plamo3_2b", enabled = true)
        assertEquals(3, ocrRuns)
        assertEquals(0, engine.loadCalls)

        // 4. Page 3 has real foreign text ("Watch out!") -> OCR runs & closes BEFORE LLM loads!
        events.clear()
        val p3 = requireNotNull(runLazyPage(3, "en", "plamo3_2b", enabled = true))
        assertEquals(1, engine.loadCalls)
        assertEquals(1, engine.generateCalls)
        assertTrue(engine.isLoaded)
        assertEquals(listOf("...", "Перевод!"), p3.bubbles.map { it.ru })
        assertEquals(
            listOf("ocr-open-3", "ocr-scan-3", "save-3:", "ocr-close-3", "llm-load", "llm-generate", "save-3:plamo3_2b"),
            events
        )
    }

    @Test
    fun readerUnloadCoordinatorUnloadsImmediatelyOnCloseOrSwitchToRuWithoutBreakingWorkers() {
        val events = mutableListOf<String>()
        val engine = FakeLlmEngine(events)
        val unloadCoord = ReaderUnloadCoordinator(idleUnloadMs = 90_000L, readerClosedUnloadMs = 0L)

        // Active foreign Reader session keeps warm model alive for full 90s idle timeout.
        unloadCoord.onReaderOpened()
        unloadCoord.onReaderTranslationActive()
        unloadCoord.beginActiveTranslation()
        engine.load("/models/subwave.gguf")
        assertTrue(engine.isLoaded)
        assertEquals(90_000L, unloadCoord.postWorkUnloadDelayMs(hasActiveWorker = false))

        // Switching to RU or disabling translation inside Reader unloads IMMEDIATELY (0 ms) when no worker active.
        val inactiveDelay = unloadCoord.onReaderTranslationInactive(hasActiveWorker = false)
        assertEquals(0L, inactiveDelay)
        assertFalse(unloadCoord.isReaderTranslationActive)
        assertTrue(unloadCoord.isReaderOpen)
        val inactiveToken = unloadCoord.nextUnloadToken()
        assertTrue(unloadCoord.isTokenCurrent(inactiveToken))
        engine.unload()
        assertEquals(1, engine.unloadCalls)
        assertFalse(engine.isLoaded)

        // Re-load on foreign chapter, then close Reader -> immediate unload (0 ms), NOT 15s delay!
        unloadCoord.onReaderTranslationActive()
        unloadCoord.beginActiveTranslation()
        engine.load("/models/subwave.gguf")
        val closeDelay = unloadCoord.onReaderClosed(hasActiveWorker = false)
        assertEquals(0L, closeDelay)
        assertFalse(unloadCoord.isReaderOpen)
        assertFalse(unloadCoord.isReaderTranslationActive)

        // CRITICAL regression check: closing foreign Reader then immediately opening a RU or cached chapter
        // MUST NOT cancel the pending unload token!
        val closeToken = unloadCoord.nextUnloadToken()
        unloadCoord.onReaderOpened()
        assertTrue(
            "onReaderOpened() must NOT cancel pending unload from previous closed session",
            unloadCoord.isTokenCurrent(closeToken)
        )
        unloadCoord.onReaderTranslationActive()
        assertTrue(
            "onReaderTranslationActive() alone (e.g. 100%-cached chapter) must NOT cancel pending unload",
            unloadCoord.isTokenCurrent(closeToken)
        )
        engine.unload()
        assertEquals(2, engine.unloadCalls)

        // Rapid OFF -> ON toggle with real translation work invalidates the stale unload token!
        val staleToken = unloadCoord.nextUnloadToken()
        unloadCoord.beginActiveTranslation()
        assertFalse(
            "Real translation start must supersede any earlier queued unload token",
            unloadCoord.isTokenCurrent(staleToken)
        )

        // Active background chapter worker is NEVER unloaded by closing Reader or switching to RU;
        // once the worker exits while Reader is closed or on RU, postWorkUnloadDelayMs returns 0 ms (immediate).
        assertNull(unloadCoord.onReaderTranslationInactive(hasActiveWorker = true))
        assertNull(unloadCoord.onReaderClosed(hasActiveWorker = true))
        assertNull(unloadCoord.postWorkUnloadDelayMs(hasActiveWorker = true))
        assertEquals(0L, unloadCoord.postWorkUnloadDelayMs(hasActiveWorker = false))
    }

    @Test
    fun canCoexistOcrAndLlmProtects8GbDevicesWithLargeModelsWhileKeeping12To16GbWarm() {
        val gb = 1024L * 1024L * 1024L
        val mb = 1024L * 1024L

        // Small models (e.g. PLaMo-3 2B ~2.2 GB): coexist on 8 GB with >= 1200 MB free, 6 GB with >= 1400 MB free.
        assertTrue(canCoexistOcrAndLlm(totalMemBytes = 7_500_000_000L, availMemBytes = 1500L * mb, lowMemory = false, warmModelEstRamGb = 2.2))
        assertFalse(canCoexistOcrAndLlm(totalMemBytes = 7_500_000_000L, availMemBytes = 1000L * mb, lowMemory = false, warmModelEstRamGb = 2.2))
        assertFalse(canCoexistOcrAndLlm(totalMemBytes = 5_800_000_000L, availMemBytes = 1300L * mb, lowMemory = false, warmModelEstRamGb = 2.2))
        assertTrue(canCoexistOcrAndLlm(totalMemBytes = 5_800_000_000L, availMemBytes = 1500L * mb, lowMemory = false, warmModelEstRamGb = 2.2))

        // Large 4.77-5.5 GB models (TranslateGemma4 Sub E4B / Hy-MT3 7B):
        // Never coexist with OCR on <= 8 GB phones even if avail looks temporarily roomy.
        assertFalse(canCoexistOcrAndLlm(totalMemBytes = 7_800_000_000L, availMemBytes = 2500L * mb, lowMemory = false, warmModelEstRamGb = 5.2))
        // On 12-16 GB phones: require >= 2000 MB free headroom above the resident model.
        assertFalse(canCoexistOcrAndLlm(totalMemBytes = 11_500_000_000L, availMemBytes = 1800L * mb, lowMemory = false, warmModelEstRamGb = 5.2))
        assertTrue(canCoexistOcrAndLlm(totalMemBytes = 11_500_000_000L, availMemBytes = 2400L * mb, lowMemory = false, warmModelEstRamGb = 5.2))
        assertTrue(canCoexistOcrAndLlm(totalMemBytes = 15L * gb, availMemBytes = 5L * gb, lowMemory = false, warmModelEstRamGb = 5.2))

        // lowMemory always forces unload before OCR.
        assertFalse(canCoexistOcrAndLlm(totalMemBytes = 15L * gb, availMemBytes = 5L * gb, lowMemory = true, warmModelEstRamGb = 2.2))
    }

    @Test
    fun buildTaskLiveInfoReflectsIndeterminateAndDeterminateStages() {
        assertEquals(
            TaskLiveInfo("Получаем список страниц…", indeterminate = true),
            buildTaskLiveInfo("DOWNLOADING", 0f, "Получаем список страниц…", indeterminate = true)
        )
        assertEquals(
            TaskLiveInfo("Скачивание · 5 / 20 стр.", indeterminate = false),
            buildTaskLiveInfo("DOWNLOADING", 0.25f, "Скачивание · 5 / 20 стр.", indeterminate = false)
        )
        assertEquals(
            TaskLiveInfo("Загрузка модели TranslateGemma4 Sub…", indeterminate = true),
            buildTaskLiveInfo("TRANSLATING", 0.30f, "Загрузка модели TranslateGemma4 Sub…", indeterminate = true)
        )
        assertEquals(
            TaskLiveInfo("Перевод · 0 / 20 стр.", indeterminate = true),
            buildTaskLiveInfo("TRANSLATING", 0f, "Перевод · 0 / 20 стр.", indeterminate = false)
        )
        assertEquals(
            TaskLiveInfo("Перевод · стр. 12/20 · бабл 3/9", indeterminate = false),
            buildTaskLiveInfo("TRANSLATING", 0.62f, "Перевод · стр. 12/20 · бабл 3/9", indeterminate = false)
        )
        assertEquals(
            TaskLiveInfo("Перевод…", indeterminate = true),
            buildTaskLiveInfo("TRANSLATING", 0f, "  ", indeterminate = false)
        )
    }

    @Test
    fun preferencesChaptersNewestDefaultsTrueAndRoundTripsWithLegacyJson() {
        val codec = Json { ignoreUnknownKeys = true }
        val legacyJson = """{"profile":"plamo3_2b","interval":12,"wifi":true,"charging":true,"unknownLegacyField":42}"""
        val migrated = codec.decodeFromString<Preferences>(legacyJson)
        assertTrue("Legacy persisted Preferences without chaptersNewest must default to true", migrated.chaptersNewest)
        assertEquals("plamo3_2b", migrated.profile)

        val updated = migrated.copy(chaptersNewest = false)
        val roundTripped = codec.decodeFromString<Preferences>(codec.encodeToString(updated))
        assertFalse(roundTripped.chaptersNewest)
    }

    @Test
    fun gemma4SubWiringSupportsPerBubbleDispatchLabelAndLazySkip() {
        val spec = requireNotNull(modelSpecOrNull("gemma4_sub_e4b"))
        assertEquals(ModelFamily.GEMMA4_SUB, spec.family)
        assertTrue(isPerBubbleModelFamily(spec.family))
        assertTrue(isPerBubbleProfile("gemma4_sub_e4b"))
        assertTrue(isPerBubbleProfile("plamo3_2b"))
        assertFalse(isPerBubbleProfile("hymt3"))
        assertFalse(isPerBubbleProfile("litert_hymt3"))
        assertFalse(isPerBubbleProfile("fast"))

        assertEquals("TranslateGemma4 Sub", formatTranslatorLabel("gemma4_sub_e4b"))
        assertEquals("PLaMo-3", formatTranslatorLabel("plamo3_2b"))
        assertEquals("ML Kit", formatTranslatorLabel("fast"))

        // Non-translatable-only page must NOT invoke TranslateGemma4 Sub E4B.
        val nonTranslatable = listOf(bubble(0, "..."), bubble(1, "?!"), bubble(2, "2026"))
        assertFalse(shouldInvokeTranslator("en", "gemma4_sub_e4b", null, nonTranslatable, enabled = true))

        // Real foreign bubble uses static SubWave prefix + per-bubble Batch.translateGemma4Sub.
        val events = mutableListOf<String>()
        val engine = FakeLlmEngine(events) { "Эй, полегче!" }
        val prefix = Batch.buildGemma4SubPrefix("en", TranslationContext(title = "Test"))
        engine.load("/models/translate_gemma4_sub-E4B-Q4_K_XL.gguf")
        engine.preparePrefix(prefix)
        val bubbles = listOf(bubble(0, "..."), bubble(1, "Hey, take it easy!"))
        val out = Batch.translateGemma4Sub(bubbles = bubbles) { dynamicPrompt, _ ->
            assertTrue(dynamicPrompt.contains("[CURRENT_SOURCE]"))
            engine.generate(dynamicPrompt).text
        }
        assertEquals(1, engine.loadCalls)
        assertEquals(1, engine.generateCalls)
        assertEquals(listOf("...", "Эй, полегче!"), out.map { it.ru })
    }
}
