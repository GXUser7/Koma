package app.koma.reader.ui

import app.koma.reader.Preferences
import app.koma.reader.core.Chapter
import app.koma.reader.storage.ChapterItem
import app.koma.reader.storage.DownloadTask
import app.koma.reader.storage.TaskLiveInfo
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DetailsUxTest {
    private val json = Json { ignoreUnknownKeys = true }

    private fun chapterItem(
        number: Double,
        language: String = "en",
        sourceId: String = "mangadex",
        mangaId: String = "m1"
    ): ChapterItem = ChapterItem(
        chapter = Chapter(
            id = "ch-$language-$number",
            mangaId = mangaId,
            sourceId = sourceId,
            number = number,
            language = language,
            title = "Chapter $number"
        )
    )

    @Test
    fun russianLanguageDetectionHandlesVariantsAndCase() {
        assertTrue(isRussianLanguage("ru"))
        assertTrue(isRussianLanguage("RU"))
        assertTrue(isRussianLanguage("ru-RU"))
        assertTrue(isRussianLanguage("ru_RU"))
        assertTrue(isRussianLanguage("  Ru  "))

        assertFalse(isRussianLanguage("en"))
        assertFalse(isRussianLanguage("ja"))
        assertFalse(isRussianLanguage("ko"))
        assertFalse(isRussianLanguage("zh"))
        assertFalse(isRussianLanguage("multi"))
        assertFalse(isRussianLanguage(""))
        assertFalse(isRussianLanguage(null))
    }

    @Test
    fun hidesAutoRuForRussianSourceWhileLoadingAndAfterLoad() {
        // ReManga / Russian Kotatsu sources before chapters arrive: no flash of "Авто RU"
        assertFalse(
            shouldShowAutoRu(
                selectedLanguage = "",
                availableLanguages = emptyList(),
                sourceLanguage = "ru"
            )
        )
        assertFalse(
            shouldShowAutoRu(
                selectedLanguage = "",
                availableLanguages = emptyList(),
                sourceLanguage = "ru_RU"
            )
        )
        // After chapters load
        assertFalse(
            shouldShowAutoRu(
                selectedLanguage = "ru",
                availableLanguages = listOf("ru"),
                sourceLanguage = "ru"
            )
        )
    }

    @Test
    fun multilingualSourceTogglesAutoRuAcrossLanguageTabs() {
        // While chapters are still loading on MangaDex ("multi"), hide until language is known
        assertFalse(
            shouldShowAutoRu(
                selectedLanguage = "",
                availableLanguages = emptyList(),
                sourceLanguage = "multi"
            )
        )
        // MangaDex with RU + EN defaults to RU tab -> hidden
        val defaultLang = resolveSelectedLanguage(
            explicitLang = "",
            chapterLanguages = listOf("en", "ru", "ja"),
            lastReadChapterLanguage = null
        )
        assertEquals("ru", defaultLang)
        assertFalse(
            shouldShowAutoRu(
                selectedLanguage = defaultLang,
                availableLanguages = listOf("en", "ru", "ja"),
                sourceLanguage = "multi"
            )
        )
        // Switching chip to EN or JA reveals "Авто RU"
        assertTrue(
            shouldShowAutoRu(
                selectedLanguage = "en",
                availableLanguages = listOf("en", "ru", "ja"),
                sourceLanguage = "multi"
            )
        )
        assertTrue(
            shouldShowAutoRu(
                selectedLanguage = "ja",
                availableLanguages = listOf("en", "ru", "ja"),
                sourceLanguage = "multi"
            )
        )
        // MangaDex title with only RU chapters
        assertFalse(
            shouldShowAutoRu(
                selectedLanguage = "",
                availableLanguages = listOf("ru"),
                sourceLanguage = "multi"
            )
        )
    }

    @Test
    fun foreignSingleLanguageSourceShowsAutoRuImmediately() {
        assertTrue(
            shouldShowAutoRu(
                selectedLanguage = "",
                availableLanguages = emptyList(),
                sourceLanguage = "ja"
            )
        )
        assertTrue(
            shouldShowAutoRu(
                selectedLanguage = "",
                availableLanguages = emptyList(),
                sourceLanguage = "en"
            )
        )
        assertTrue(
            shouldShowAutoRu(
                selectedLanguage = "ja",
                availableLanguages = listOf("ja"),
                sourceLanguage = "ja"
            )
        )
    }

    @Test
    fun localMangaHidesAutoRuForRussianAndShowsForForeign() {
        // Before Room emits chapters for local manga (sourceLanguage = null): avoid flicker
        assertFalse(
            shouldShowAutoRu(
                selectedLanguage = "",
                availableLanguages = emptyList(),
                sourceLanguage = null
            )
        )
        // Local Russian book
        assertFalse(
            shouldShowAutoRu(
                selectedLanguage = "ru",
                availableLanguages = listOf("ru"),
                sourceLanguage = null
            )
        )
        // Local English / Japanese book
        assertTrue(
            shouldShowAutoRu(
                selectedLanguage = "en",
                availableLanguages = listOf("en"),
                sourceLanguage = null
            )
        )
        assertTrue(
            shouldShowAutoRu(
                selectedLanguage = "ja",
                availableLanguages = listOf("ja"),
                sourceLanguage = null
            )
        )
    }

    @Test
    fun connectedActionButtonsCoverOneTwoAndThreeButtonLayouts() {
        // Local + RU -> 1 button ("На полку")
        assertEquals(
            listOf(DetailsAction.LIBRARY),
            detailsActions(local = true, showAutoRu = false)
        )
        // Local + EN/JA -> 2 buttons ("На полку", "Авто RU")
        assertEquals(
            listOf(DetailsAction.LIBRARY, DetailsAction.AUTO_RU),
            detailsActions(local = true, showAutoRu = true)
        )
        // Online + RU -> 2 buttons ("На полку", "Следить")
        assertEquals(
            listOf(DetailsAction.LIBRARY, DetailsAction.FOLLOW),
            detailsActions(local = false, showAutoRu = false)
        )
        // Online + EN/JA -> 3 buttons ("На полку", "Следить", "Авто RU")
        assertEquals(
            listOf(DetailsAction.LIBRARY, DetailsAction.FOLLOW, DetailsAction.AUTO_RU),
            detailsActions(local = false, showAutoRu = true)
        )
    }

    @Test
    fun effectiveAutoRuNeverEnablesTranslationForRussianChapters() {
        assertFalse(effectiveAutoRu(bookAutoRu = true, chapterLanguage = "ru"))
        assertFalse(effectiveAutoRu(bookAutoRu = true, chapterLanguage = "RU"))
        assertFalse(effectiveAutoRu(bookAutoRu = true, chapterLanguage = "ru-RU"))
        assertTrue(effectiveAutoRu(bookAutoRu = true, chapterLanguage = "en"))
        assertTrue(effectiveAutoRu(bookAutoRu = true, chapterLanguage = "ja"))
        assertFalse(effectiveAutoRu(bookAutoRu = false, chapterLanguage = "en"))
        assertFalse(effectiveAutoRu(bookAutoRu = false, chapterLanguage = "ru"))
    }

    @Test
    fun resolveSelectedLanguageRespectsExplicitThenLastReadThenPriority() {
        assertEquals(
            "en",
            resolveSelectedLanguage(
                explicitLang = "en",
                chapterLanguages = listOf("ru", "en"),
                lastReadChapterLanguage = "ru"
            )
        )
        assertEquals(
            "ja",
            resolveSelectedLanguage(
                explicitLang = "",
                chapterLanguages = listOf("ru", "ja"),
                lastReadChapterLanguage = "ja"
            )
        )
        assertEquals(
            "RU",
            resolveSelectedLanguage(
                explicitLang = "",
                chapterLanguages = listOf("EN", "RU"),
                lastReadChapterLanguage = null
            )
        )
        assertEquals(
            "fr",
            resolveSelectedLanguage(
                explicitLang = "",
                chapterLanguages = listOf("fr"),
                lastReadChapterLanguage = null
            )
        )
        assertEquals(
            "",
            resolveSelectedLanguage(
                explicitLang = "",
                chapterLanguages = emptyList(),
                lastReadChapterLanguage = null
            )
        )
    }

    @Test
    fun chapterOrderingAndLabelsMatchPersistedPreference() {
        val descendingFromDao = listOf(
            chapterItem(3.0),
            chapterItem(2.0),
            chapterItem(1.0)
        )

        val newestFirst = orderChapters(descendingFromDao, newestFirst = true)
        assertEquals(listOf(3.0, 2.0, 1.0), newestFirst.map { it.number })
        assertEquals("Сначала новые", chapterSortLabel(true))

        val oldestFirst = orderChapters(descendingFromDao, newestFirst = false)
        assertEquals(listOf(1.0, 2.0, 3.0), oldestFirst.map { it.number })
        assertEquals("Сначала старые", chapterSortLabel(false))

        assertTrue(orderChapters(emptyList(), newestFirst = false).isEmpty())
        val single = listOf(chapterItem(1.0))
        assertEquals(listOf(1.0), orderChapters(single, newestFirst = false).map { it.number })
    }

    @Test
    fun preferencesPersistChaptersNewestAcrossSerializationAndLegacyUpgrade() {
        // Default preference starts newest-first
        assertTrue(Preferences().chaptersNewest)

        // Legacy persisted JSON without chaptersNewest decodes with newest-first default
        val legacyJson = """{"profile":"fast","interval":12,"cols":2}"""
        val upgraded = json.decodeFromString<Preferences>(legacyJson)
        assertTrue(upgraded.chaptersNewest)
        assertEquals(2, upgraded.cols)

        // Toggling to oldest-first persists cleanly across JSON round-trip (cold restart)
        val oldestPrefs = upgraded.copy(chaptersNewest = !upgraded.chaptersNewest)
        assertFalse(oldestPrefs.chaptersNewest)
        val encoded = json.encodeToString(oldestPrefs)
        val reloaded = json.decodeFromString<Preferences>(encoded)
        assertFalse(reloaded.chaptersNewest)

        // Toggling back to newest-first persists cleanly
        val toggledBack = reloaded.copy(chaptersNewest = !reloaded.chaptersNewest)
        val reloadedAgain = json.decodeFromString<Preferences>(json.encodeToString(toggledBack))
        assertTrue(reloadedAgain.chaptersNewest)
    }

    @Test
    fun taskStatusDisplayShowsLiveStageIndeterminateAndDeterminateProgress() {
        val ch = Chapter("1", "m1", "mangadex", 1.0, "en", "Ch 1")

        // Indeterminate fetching page list (no bogus 0% suffix)
        val fetching = resolveTaskStatusDisplay(
            task = DownloadTask(ch, translate = false, progress = 0f, state = "DOWNLOADING"),
            waitingForCharger = false,
            live = TaskLiveInfo("Получаем список страниц…", indeterminate = true)
        )
        assertEquals("Получаем список страниц…", fetching.text)
        assertTrue(fetching.showProgressBar)
        assertTrue(fetching.indeterminate)
        assertFalse(fetching.isError)

        // Determinate downloading pages appends percentage once
        val downloading = resolveTaskStatusDisplay(
            task = DownloadTask(ch, translate = false, progress = 12f / 73f, state = "DOWNLOADING"),
            waitingForCharger = false,
            live = TaskLiveInfo("Скачивание · 12 / 73 стр.", indeterminate = false)
        )
        assertEquals("Скачивание · 12 / 73 стр. · 16%", downloading.text)
        assertTrue(downloading.showProgressBar)
        assertFalse(downloading.indeterminate)
        assertEquals(12f / 73f, downloading.progress, 1e-4f)

        // Indeterminate model load during translation
        val modelLoad = resolveTaskStatusDisplay(
            task = DownloadTask(ch, translate = true, progress = 0f, state = "TRANSLATING"),
            waitingForCharger = false,
            live = TaskLiveInfo("Загрузка модели…", indeterminate = true)
        )
        assertEquals("Загрузка модели…", modelLoad.text)
        assertTrue(modelLoad.showProgressBar)
        assertTrue(modelLoad.indeterminate)

        // Determinate per-bubble translation telemetry
        val translating = resolveTaskStatusDisplay(
            task = DownloadTask(ch, translate = true, progress = 0.42f, state = "TRANSLATING"),
            waitingForCharger = false,
            live = TaskLiveInfo("Перевод · стр. 12 / 73 · бабл 3/9", indeterminate = false)
        )
        assertEquals("Перевод · стр. 12 / 73 · бабл 3/9 · 42%", translating.text)
        assertTrue(translating.showProgressBar)
        assertFalse(translating.indeterminate)

        // Does not duplicate percentage when live text already contains '%'
        val alreadyPct = resolveTaskStatusDisplay(
            task = DownloadTask(ch, translate = true, progress = 0.50f, state = "TRANSLATING"),
            waitingForCharger = false,
            live = TaskLiveInfo("Перевод · 50%", indeterminate = false)
        )
        assertEquals("Перевод · 50%", alreadyPct.text)

        // Fallback when live map has no entry yet
        val fallbackZero = resolveTaskStatusDisplay(
            task = DownloadTask(ch, translate = false, progress = 0f, state = "DOWNLOADING"),
            waitingForCharger = false,
            live = null
        )
        assertEquals("Скачивание", fallbackZero.text)
        assertTrue(fallbackZero.showProgressBar)
        assertTrue(fallbackZero.indeterminate)

        val fallbackMid = resolveTaskStatusDisplay(
            task = DownloadTask(ch, translate = true, progress = 0.65f, state = "TRANSLATING"),
            waitingForCharger = false,
            live = null
        )
        assertEquals("Перевод RU · 65%", fallbackMid.text)
        assertTrue(fallbackMid.showProgressBar)
        assertFalse(fallbackMid.indeterminate)

        // Queued, paused, and error states ignore stale live info and hide progress bar
        val queuedCharger = resolveTaskStatusDisplay(
            task = DownloadTask(ch, translate = true, progress = 0f, state = "QUEUED"),
            waitingForCharger = true,
            live = TaskLiveInfo("stale", indeterminate = true)
        )
        assertEquals("Ждёт зарядку", queuedCharger.text)
        assertFalse(queuedCharger.showProgressBar)

        val queued = resolveTaskStatusDisplay(
            task = DownloadTask(ch, translate = false, progress = 0f, state = "QUEUED"),
            waitingForCharger = false,
            live = null
        )
        assertEquals("В очереди", queued.text)
        assertFalse(queued.showProgressBar)

        val paused = resolveTaskStatusDisplay(
            task = DownloadTask(ch, translate = false, progress = 0.3f, state = "PAUSED"),
            waitingForCharger = false,
            live = TaskLiveInfo("stale", indeterminate = false)
        )
        assertEquals("На паузе", paused.text)
        assertFalse(paused.showProgressBar)

        val errored = resolveTaskStatusDisplay(
            task = DownloadTask(ch, translate = true, progress = 0.2f, state = "ERROR", error = "Нет сети"),
            waitingForCharger = false,
            live = TaskLiveInfo("stale", indeterminate = false)
        )
        assertEquals("Нет сети", errored.text)
        assertTrue(errored.isError)
        assertFalse(errored.showProgressBar)
    }
}
