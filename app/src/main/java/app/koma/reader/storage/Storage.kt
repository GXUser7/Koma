package app.koma.reader.storage

import android.content.Context
import android.net.Uri
import androidx.room.Room
import androidx.room.withTransaction
import app.koma.reader.core.Chapter
import app.koma.reader.core.Manga
import app.koma.reader.core.MangaSource
import app.koma.reader.core.Page
import app.koma.reader.ml.BurstPage
import app.koma.reader.ml.EnginePhase
import app.koma.reader.ml.GlossaryTerm
import app.koma.reader.ml.MangaTranslator
import app.koma.reader.ml.Stages
import app.koma.reader.ml.TranslatedPage
import app.koma.reader.ml.TranslationContext
import app.koma.reader.ml.isPerBubbleProfile
import app.koma.reader.ml.normalizeProfile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

private const val OCR_CHUNK_SIZE = 12

data class TaskLiveInfo(
    val text: String,
    val indeterminate: Boolean = false
)

internal data class ChapterProgress(
    val progress: Float,
    val detail: String,
    val subText: String? = null,
    val expandedText: String? = null,
    val indeterminate: Boolean = false
)

internal fun Manga.ownsChapter(chapter: Chapter): Boolean =
    (chapter.sourceId == sourceId && chapter.mangaId == id) ||
        altSources.any { it.sourceId == chapter.sourceId && it.id == chapter.mangaId }

internal fun ocrProgressWeight(hasOcr: Boolean, language: String, profile: String): Float {
    if (!hasOcr) return 0f
    val isFast = profile == "fast"
    return when {
        language == "ja" -> if (isFast) 0.80f else 0.30f
        else -> if (isFast) 0.65f else 0.15f
    }
}

interface StorageHost {
    val storage: Storage
}

class Storage(context: Context) {
    private val app = context.applicationContext
    private val db = Room.databaseBuilder(app, KomaDatabase::class.java, "koma.db")
        .addMigrations(KomaDatabase.MIGRATION_1_2)
        .build()
    val dao = db.dao()
    private val books = app.filesDir.resolve("chapters")
    private val cache = app.cacheDir.resolve("reader")
    val local = LocalSource(app, dao, books)

    lateinit var source: (String) -> MangaSource
    lateinit var download: suspend (Page, File) -> Unit
    lateinit var translator: MangaTranslator
    var profile: () -> String = { "litert_hymt3" }
    var charging: () -> Boolean = { false }

    internal val jobs = ChapterJobs(app, dao)
    private val notices = ChapterNotifications(app)
    private val _liveTaskInfo = MutableStateFlow<Map<String, TaskLiveInfo>>(emptyMap())
    val liveTaskInfo: StateFlow<Map<String, TaskLiveInfo>> = _liveTaskInfo.asStateFlow()
    private val chapterLocks = Array(32) { Mutex() }

    internal fun updateTaskLiveInfo(taskKey: String, info: TaskLiveInfo) {
        _liveTaskInfo.update { current ->
            if (current[taskKey] == info) current else current + (taskKey to info)
        }
    }

    internal fun clearTaskLiveInfo(taskKey: String) {
        _liveTaskInfo.update { current ->
            if (taskKey !in current) current else current - taskKey
        }
    }
    private val pageLocks = Array(64) { Mutex() }
    private fun lock(chapter: Chapter) = chapterLocks[chapter.key.hashCode() and 31]
    private fun pageDir(chapter: Chapter) = cache.resolve(pathId(chapter.key))
    private fun File.bytes() = walkTopDown().filter { it.isFile }.sumOf { it.length() }

    suspend fun importLocal(uri: Uri, tree: Boolean = false, language: String = "en"): Manga = withContext(Dispatchers.IO) {
        val (manga, entry) = local.importBook(uri, tree, language)
        try {
            db.withTransaction {
                dao.putItem(LibraryItem(manga, inLibrary = true, downloaded = 1, initialized = true))
                dao.putChapter(entry)
            }
            manga
        } catch (error: Throwable) {
            local.file(entry.chapter)?.delete()
            local.coverFile(entry.chapter).delete()
            throw error
        }
    }

    suspend fun exportBackup(uri: Uri) = withContext(Dispatchers.IO) {
        val backup = db.withTransaction {
            val items = dao.shelf()
            LibraryBackup(items = items, chapters = items.flatMap { dao.chapterList(it.key) })
        }
        requireNotNull(app.contentResolver.openOutputStream(uri, "wt")).use { backup.write(it) }
    }

    suspend fun importBackup(uri: Uri): Int = withContext(Dispatchers.IO) {
        val backup = requireNotNull(app.contentResolver.openInputStream(uri)).use { LibraryBackup.read(it) }
        val chapters = backup.chapters.groupBy { it.mangaKey }
        db.withTransaction {
            for (item in backup.items) {
                val existing = dao.item(item.key)
                val restored = item.restored(existing)
                dao.putItem(restored)
                val saved = dao.chapterList(item.key).associateBy { it.key }
                val preferLocal = existing != null && existing.lastRead > item.lastRead
                val entries = chapters[item.key].orEmpty().map { it.restored(saved[it.key], preferLocal) }
                dao.putChapters(entries)
                dao.recount(item.key)
            }
        }
        backup.items.size
    }

    suspend fun clearCache() = withContext(Dispatchers.IO) {
        cache.walkBottomUp().forEach { file -> if (file.extension != "part") file.delete() }
        dao.clearFeeds()
    }
    suspend fun cacheBytes() = withContext(Dispatchers.IO) { cache.bytes() }
    suspend fun chapterBytes() = withContext(Dispatchers.IO) { books.bytes() }

    suspend fun merge(manga: Manga, chapters: List<Chapter>) {
        val changed = db.withTransaction {
            val current = dao.item(manga.key) ?: LibraryItem(manga)
            val stored = dao.chapterList(manga.key).associateBy { it.key }
            val watching = current.follow && current.status != "COMPLETED"
            val now = System.currentTimeMillis()
            val releases = ReleaseIndex(stored.values.map { it.chapter })
            val added = mutableListOf<Chapter>()
            val entries = chapters.distinctBy { it.key }.mapNotNull { chapter ->
                require(manga.ownsChapter(chapter))
                val old = stored[chapter.key]
                when {
                    old?.chapter == chapter && old.mangaKey == manga.key -> null
                    old != null -> old.copy(chapter = chapter, mangaKey = manga.key, number = chapter.number)
                    current.initialized && watching && releases.isNew(chapter) -> {
                        added.add(chapter)
                        ChapterItem(chapter, mangaKey = manga.key, fresh = true, added = now)
                    }
                    else -> ChapterItem(chapter, mangaKey = manga.key)
                }
            }
            dao.putItem(current.copy(manga = manga, initialized = current.initialized || chapters.isNotEmpty(), error = null))
            dao.putChapters(entries)
            dao.recount(manga.key)
            current to added
        }
        val (book, added) = changed
        if (added.isNotEmpty()) {
            notices.newChapters(manga, added)
            if (book.autoDownload) added.forEach { enqueue(it, book.autoRu) }
        }
    }

    suspend fun progress(chapter: Chapter, page: Int, count: Int) {
        require(page in 0 until count)
        db.withTransaction {
            val entry = dao.chapter(chapter.key) ?: ChapterItem(chapter)
            val item = dao.item(entry.mangaKey) ?: return@withTransaction
            dao.putChapter(entry.copy(page = page, count = count, fresh = false,
                read = entry.read || page == count - 1))
            dao.putItem(item.copy(chapterKey = chapter.key, page = page, count = count,
                lastRead = System.currentTimeMillis()))
            if (entry.fresh) dao.recount(item.key)
        }
    }

    suspend fun pages(chapter: Chapter): List<Page> = withContext(Dispatchers.IO) {
        val stored = local.file(chapter)
        val list = when {
            stored != null -> storedPages(stored)
            chapter.sourceId == local.descriptor.id -> local.getPages(chapter)
            else -> source(chapter.sourceId).getPages(chapter)
        }
        require(list.isNotEmpty()) { "В главе нет страниц" }
        list
    }

    suspend fun pageFile(chapter: Chapter, pages: List<Page>, page: Int): File = withContext(Dispatchers.IO) {
        val descriptor = pages[page]
        val dir = pageDir(chapter)
        val target = dir.resolve("$page.img")
        pageLocks[target.hashCode() and 63].withLock {
            if (target.length() > 0) return@withLock target
            dir.mkdirs()
            val tmp = File.createTempFile("page", ".part", dir)
            try {
                val file = local.file(chapter)
                if (file != null) extractPage(file, pages, page, tmp)
                else {
                    require(chapter.sourceId != "local") { "Книга удалена" }
                    download(descriptor, tmp)
                }
                Cbz.imageExtension(tmp)
                ensureActive()
                tmp.commitTo(target)
                target
            } finally {
                tmp.delete()
            }
        }
    }

    private suspend fun translationContext(chapter: Chapter, page: Int, language: String): TranslationContext {
        val mangaKey = dao.chapter(chapter.key)?.mangaKey ?: "${chapter.sourceId}:${chapter.mangaId}"
        val manga = dao.item(mangaKey)?.manga
        val glossary = dao.glossary(mangaKey).map { GlossaryTerm(it.source, it.target, it.note) }
        val prevLines = if (page > 0) {
            dao.translation(chapter.key, page - 1)?.data
                ?.takeIf { it.language == language && it.bubbles.isNotEmpty() }
                ?.bubbles
                ?.filter { it.original.isNotBlank() && it.ru.isNotBlank() }
                ?.takeLast(4)
                ?.map { it.original to it.ru }
                .orEmpty()
        } else emptyList()
        return TranslationContext(
            mangaKey = mangaKey,
            title = manga?.title.orEmpty(),
            genres = manga?.genres.orEmpty(),
            glossary = glossary,
            previousLines = prevLines
        )
    }

    suspend fun translate(chapter: Chapter, page: Int, file: File, language: String): TranslatedPage =
        withContext(Dispatchers.IO) {
            val lang = language.lowercase().substringBefore('-')
            val profileId = normalizeProfile(profile())
            val cached = dao.translation(chapter.key, page)?.data?.takeIf { it.language == lang }
            if (cached != null && cached.profile == profileId) return@withContext cached
            val ctx = translationContext(chapter, page, lang)
            translator.translate(
                file = file,
                language = lang,
                profile = profileId,
                cached = cached,
                context = ctx,
                loadCached = { dao.translation(chapter.key, page)?.data }
            ) { data ->
                ensureActive()
                db.withTransaction {
                    if (file.isFile) dao.putTranslation(TranslatedPageEntity(chapter.key, page, data))
                }
            }
        }

    /** Clear cached OCR + translation for one page and re-run OCR + translation fresh. */
    suspend fun retranslatePage(chapter: Chapter, page: Int, file: File, language: String): TranslatedPage =
        withContext(Dispatchers.IO) {
            dao.removeTranslation(chapter.key, page)
            translate(chapter, page, file, language)
        }

    /**
     * Reader lookahead Burst-OCR + Warm-LLM pipeline for [centerIndex .. centerIndex + lookahead].
     * Ensures page [centerIndex] is translated first, then prefetches upcoming pages using the
     * cached prefix KV state without cold-reloading the model.
     */
    suspend fun translateWindow(
        chapter: Chapter,
        pages: List<Page>,
        centerIndex: Int,
        language: String,
        lookahead: Int = 2,
        onPageDone: (suspend (Int, TranslatedPage) -> Unit)? = null
    ) = withContext(Dispatchers.IO) {
        val lang = language.lowercase().substringBefore('-')
        if (lang == "ru" || centerIndex !in pages.indices) return@withContext
        val profileId = normalizeProfile(profile())
        val indices = (centerIndex..minOf(centerIndex + lookahead, pages.lastIndex)).toList()
        val pending = mutableListOf<BurstPage>()
        for (idx in indices) {
            ensureActive()
            val saved = dao.translation(chapter.key, idx)?.data
            if (saved?.language == lang && saved.profile == profileId) continue
            val file = try {
                pageFile(chapter, pages, idx)
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                if (idx == centerIndex) throw e else continue
            }
            pending.add(BurstPage(idx, file))
        }
        if (pending.isEmpty()) {
            translator.clearStatus()
            return@withContext
        }
        translator.translateBurst(
            pages = pending,
            language = lang,
            profile = profileId,
            chapterKey = chapter.key,
            totalChapterPages = pages.size,
            autoDownload = false,
            contextForPage = { idx -> translationContext(chapter, idx, lang) },
            loadCached = { idx -> dao.translation(chapter.key, idx)?.data },
            save = { idx, data ->
                ensureActive()
                db.withTransaction {
                    dao.putTranslation(TranslatedPageEntity(chapter.key, idx, data))
                }
            },
            onPageDone = onPageDone
        )
    }

    /** Fast Room check whether [page] already has a saved translation (including 0-bubble art pages). */
    suspend fun isPageTranslated(chapterKey: String, page: Int, language: String, profileId: String): Boolean =
        withContext(Dispatchers.IO) {
            val lang = language.lowercase().substringBefore('-')
            val saved = dao.translation(chapterKey, page)?.data ?: return@withContext false
            saved.language == lang && saved.profile == normalizeProfile(profileId)
        }

    /**
     * Translate ONE page for the Reader priority scheduler:
     * downloads ONLY [page] (never blocking visible page N behind N+1/N+2 downloads or OCR!),
     * runs OCR + warm LLM translation, and persists to Room immediately.
     */
    suspend fun translateReaderPage(
        chapter: Chapter,
        pages: List<Page>,
        page: Int,
        language: String,
        profileId: String,
        isPrefetchNow: () -> Boolean,
        onPageDone: (suspend (Int, TranslatedPage) -> Unit)? = null
    ) = withContext(Dispatchers.IO) {
        val lang = language.lowercase().substringBefore('-')
        if (lang == "ru" || page !in pages.indices) return@withContext
        val resolvedProfile = normalizeProfile(profileId)
        if (isPageTranslated(chapter.key, page, lang, resolvedProfile)) return@withContext
        val file = pageFile(chapter, pages, page)
        val ctx = translationContext(chapter, page, lang)
        val result = translator.translateForReader(
            file = file,
            language = lang,
            profile = resolvedProfile,
            context = ctx,
            pageIndex = page,
            isPrefetchNow = isPrefetchNow,
            loadCached = { dao.translation(chapter.key, page)?.data },
            save = { data ->
                ensureActive()
                db.withTransaction {
                    if (file.isFile) dao.putTranslation(TranslatedPageEntity(chapter.key, page, data))
                }
            }
        )
        onPageDone?.invoke(page, result)
    }

    /**
     * Batch-OCR uncached pages in [pageIndices] for Reader lookahead before loading the LLM:
     * skips pages already having OCR or full translation in Room, fetches missing page files
     * (propagating cancellation and focus-page errors cleanly), and runs ONE batched OCR pass
     * saving `TranslatedPage(..., profile = "")` into Room.
     */
    suspend fun preOcrReaderPages(
        chapter: Chapter,
        pages: List<Page>,
        pageIndices: List<Int>,
        language: String
    ) = withContext(Dispatchers.IO) {
        val lang = language.lowercase().substringBefore('-')
        if (lang == "ru" || pageIndices.isEmpty()) return@withContext
        val validIndices = pageIndices.filter { it in pages.indices }.distinct()
        if (validIndices.isEmpty()) return@withContext
        val missing = validIndices.filter { idx ->
            dao.translation(chapter.key, idx)?.data?.language != lang
        }
        if (missing.isEmpty()) return@withContext
        val focusPage = validIndices.first()
        val pending = mutableListOf<BurstPage>()
        for (idx in missing) {
            ensureActive()
            val file = try {
                pageFile(chapter, pages, idx)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (idx == focusPage) throw e else continue
            }
            pending.add(BurstPage(idx, file))
        }
        if (pending.isEmpty()) return@withContext
        val filesByIndex = pending.associate { it.index to it.file }
        translator.ocrBatch(
            pages = pending,
            language = lang,
            loadCached = { idx -> dao.translation(chapter.key, idx)?.data },
            save = { idx, data ->
                ensureActive()
                db.withTransaction {
                    if (filesByIndex[idx]?.isFile == true) {
                        dao.putTranslation(TranslatedPageEntity(chapter.key, idx, data))
                    }
                }
            }
        )
    }

    internal fun shouldAutoOcr(language: String): Boolean {
        val lang = language.lowercase().substringBefore('-')
        if (!shouldRunAutoOcr(lang, modelsReady = true)) return false
        return ::translator.isInitialized && translator.canAutoOcr(lang)
    }

    /**
     * Automatically detect bubbles and run OCR for all un-OCR'd pages of a stored chapter,
     * persisting `TranslatedPage(..., profile = "")` to Room so subsequent LLM translation starts
     * instantaneously without unloading for OCR.
     */
    internal suspend fun autoOcrChapterStored(
        chapter: Chapter,
        onProgress: suspend (Float, String) -> Unit = { _, _ -> }
    ) = withContext(Dispatchers.IO) {
        val lang = chapter.language.lowercase().substringBefore('-')
        if (!shouldAutoOcr(lang)) return@withContext
        val source = local.file(chapter) ?: return@withContext
        val pages = storedPages(source)
        if (pages.isEmpty()) return@withContext
        val needsOcr = pages.indices.filter { idx ->
            dao.translation(chapter.key, idx)?.data?.language != lang
        }
        if (needsOcr.isEmpty()) return@withContext
        val dir = pageDir(chapter).apply { mkdirs() }
        var ocrDone = 0
        for (chunk in needsOcr.chunked(OCR_CHUNK_SIZE)) {
            ensureActive()
            Stages.yieldToForegroundIfWaiting()
            val extracted = mutableListOf<BurstPage>()
            try {
                for (idx in chunk) {
                    ensureActive()
                    val tmp = File.createTempFile("auto_ocr_${idx}_", ".part", dir)
                    extracted.add(BurstPage(idx, tmp))
                    extractPage(source, pages, idx, tmp)
                }
                translator.ocrBatch(
                    pages = extracted,
                    language = lang,
                    loadCached = { idx -> dao.translation(chapter.key, idx)?.data },
                    save = { idx, data ->
                        ensureActive()
                        db.withTransaction {
                            dao.putTranslation(TranslatedPageEntity(chapter.key, idx, data))
                        }
                        ocrDone++
                        onProgress(
                            (ocrDone.toFloat() / needsOcr.size).coerceIn(0f, 1f),
                            "Поиск текста · $ocrDone / ${needsOcr.size} стр."
                        )
                    }
                )
            } finally {
                extracted.forEach { it.file.delete() }
            }
        }
    }

    /**
     * 2-pass chapter pre-translation for DownloadAndTranslateWorker (0%..100% dedicated to translation):
     * - Fails fast if the chosen translator model is not installed yet (never hangs on 3.6 GB download).
     * - Protects warm LLM from ON_STOP / TRIM_MEMORY_UI_HIDDEN via [MangaTranslator.runAsBackgroundWorker].
     * - Pass 1: Burst-OCR uncached pages in chunks of 12, yielding to foreground Reader between chunks,
     *   with live page-level progress (including ComicDetector pass for JA and direct ML Kit for EN/KO/ZH).
     * - Pass 2: Translate every page sequentially in ONE warm LLM session + cached chapter prefix,
     *   reporting model load, prefix prep, and live per-bubble / token updates.
     */
    internal suspend fun translateChapterStored(
        chapter: Chapter,
        pages: List<Page>,
        onProgress: suspend (ChapterProgress) -> Unit
    ) = withContext(Dispatchers.IO) {
        val lang = chapter.language.lowercase().substringBefore('-')
        val profileId = normalizeProfile(profile())
        if (lang == "ru" || pages.isEmpty()) {
            onProgress(ChapterProgress(1f, "Готово"))
            return@withContext
        }
        if (pages.indices.all { idx -> isPageTranslated(chapter.key, idx, lang, profileId) }) {
            onProgress(ChapterProgress(1f, "Готово · ${pages.size} / ${pages.size} стр."))
            return@withContext
        }
        translator.ensureTranslatorReadyForWorker(profileId)
        val source = requireNotNull(local.file(chapter)) { "Глава удалена" }
        val total = pages.size
        val modelLabel = translator.translatorLabel(profileId)
        val ocrEngineLabel = if (lang == "ja") "ComicDetector + Manga-OCR" else "ML Kit"

        translator.runAsBackgroundWorker {
            val needsOcr = pages.indices.filter { idx ->
                dao.translation(chapter.key, idx)?.data?.language != lang
            }
            val ocrWeight = ocrProgressWeight(needsOcr.isNotEmpty(), lang, profileId)
            val stage1Sub = "Поиск текста · 1/2"
            val stage2Sub = if (needsOcr.isNotEmpty()) {
                "Перевод ($modelLabel) · 2/2"
            } else {
                "Перевод ($modelLabel)"
            }

            coroutineScope {
                val liveUpdates = Channel<ChapterProgress>(Channel.CONFLATED)
                val pump = launch {
                    for (update in liveUpdates) {
                        onProgress(update)
                    }
                }
                try {
                    // Pass 1 (0%..ocrWeight): Burst-OCR uncached pages in chunks of 12 temp files (~3-10 MB on disk)
                    // to avoid reopening ONNX/ML Kit every 2 pages while still yielding to foreground Reader.
                    if (needsOcr.isNotEmpty()) {
                        liveUpdates.trySend(
                            ChapterProgress(
                                progress = 0f,
                                detail = "Поиск текста · 0 / ${needsOcr.size} стр.",
                                subText = stage1Sub,
                                expandedText = "Поиск текста · 0 / ${needsOcr.size} стр.\nДвижок: $ocrEngineLabel · страниц в главе: $total",
                                indeterminate = true
                            )
                        )
                        val dir = pageDir(chapter).apply { mkdirs() }
                        val chunks = needsOcr.chunked(OCR_CHUNK_SIZE)
                        var ocrDone = 0
                        var totalBubblesFound = 0
                        for ((chunkIdx, chunk) in chunks.withIndex()) {
                            ensureActive()
                            Stages.yieldToForegroundIfWaiting()
                            val chunkBase = ocrDone
                            val extracted = mutableListOf<BurstPage>()
                            try {
                                for (idx in chunk) {
                                    ensureActive()
                                    val tmp = File.createTempFile("ocr_${idx}_", ".part", dir)
                                    extracted.add(BurstPage(idx, tmp))
                                    extractPage(source, pages, idx, tmp)
                                }
                                translator.ocrBatch(
                                    pages = extracted,
                                    language = lang,
                                    loadCached = { idx -> dao.translation(chapter.key, idx)?.data },
                                    save = { idx, data ->
                                        ensureActive()
                                        db.withTransaction {
                                            dao.putTranslation(TranslatedPageEntity(chapter.key, idx, data))
                                        }
                                        ocrDone++
                                        totalBubblesFound += data.bubbles.size
                                        val frac = (ocrWeight * ocrDone / needsOcr.size).coerceIn(0f, ocrWeight)
                                        liveUpdates.trySend(
                                            ChapterProgress(
                                                progress = frac,
                                                detail = "Поиск текста · $ocrDone / ${needsOcr.size} стр.",
                                                subText = stage1Sub,
                                                expandedText = "Поиск текста · $ocrDone / ${needsOcr.size} стр.\nДвижок: $ocrEngineLabel · найдено баблов: $totalBubblesFound"
                                            )
                                        )
                                    },
                                    onProgress = { stage, done, _ ->
                                        if (stage == "detect") {
                                            val pageNum = (chunkBase + done + 1).coerceAtMost(needsOcr.size)
                                            if (lang == "ja") {
                                                // For JA, Pass 1 ComicDetector runs across all pages in the chunk
                                                // before Pass 2 Manga-OCR starts; advance smoothly through first half of chunk.
                                                val subPages = chunkBase + (done + 0.5f) * 0.5f
                                                val frac = (ocrWeight * subPages / needsOcr.size).coerceIn(0f, ocrWeight)
                                                liveUpdates.trySend(
                                                    ChapterProgress(
                                                        progress = frac,
                                                        detail = "Поиск баблов · $pageNum / ${needsOcr.size} стр.",
                                                        subText = stage1Sub,
                                                        expandedText = "Поиск баблов · $pageNum / ${needsOcr.size} стр.\nДвижок: $ocrEngineLabel · чанк ${chunkIdx + 1}/${chunks.size}"
                                                    )
                                                )
                                            } else {
                                                val frac = (ocrWeight * (chunkBase + done + 0.2f) / needsOcr.size).coerceIn(0f, ocrWeight)
                                                liveUpdates.trySend(
                                                    ChapterProgress(
                                                        progress = frac,
                                                        detail = "Поиск текста · $pageNum / ${needsOcr.size} стр.",
                                                        subText = stage1Sub,
                                                        expandedText = "Поиск текста · $pageNum / ${needsOcr.size} стр.\nДвижок: $ocrEngineLabel · найдено баблов: $totalBubblesFound"
                                                    )
                                                )
                                            }
                                        }
                                    }
                                )
                            } finally {
                                extracted.forEach { it.file.delete() }
                            }
                        }
                    }

                    // Pass 2 (ocrWeight..100%): Translate all pages in ONE warm LLM session + prefix KV reuse.
                    var totalChapterBubbles = 0
                    for (idx in pages.indices) {
                        totalChapterBubbles += dao.translation(chapter.key, idx)?.data?.bubbles?.size ?: 0
                    }
                    liveUpdates.trySend(
                        ChapterProgress(
                            progress = ocrWeight,
                            detail = "Перевод · 0 / $total стр.",
                            subText = stage2Sub,
                            expandedText = "Перевод · 0 / $total стр.\nМодель: $modelLabel · баблов в главе: $totalChapterBubbles",
                            indeterminate = ocrWeight <= 0f
                        )
                    )
                    var translatedCount = 0
                    var doneChapterBubbles = 0
                    translator.translateCachedPages(
                        pageIndices = pages.indices.toList(),
                        language = lang,
                        profile = profileId,
                        contextForPage = { idx -> translationContext(chapter, idx, lang) },
                        loadCached = { idx -> dao.translation(chapter.key, idx)?.data },
                        save = { idx, data ->
                            ensureActive()
                            db.withTransaction {
                                dao.putTranslation(TranslatedPageEntity(chapter.key, idx, data))
                            }
                        },
                        onPageDone = { _, data ->
                            translatedCount++
                            doneChapterBubbles += data.bubbles.size
                            val frac = (ocrWeight + (1f - ocrWeight) * translatedCount / total).coerceIn(ocrWeight, 1f)
                            liveUpdates.trySend(
                                ChapterProgress(
                                    progress = frac,
                                    detail = "Перевод · $translatedCount / $total стр.",
                                    subText = stage2Sub,
                                    expandedText = "Перевод · $translatedCount / $total стр.\nМодель: $modelLabel · баблов: $doneChapterBubbles / $totalChapterBubbles"
                                )
                            )
                        },
                        onProgress = { update ->
                            val pageNum = (update.pageIndex + 1).coerceIn(1, total)
                            val shortModel = update.modelName
                                .substringBefore(" ·")
                                .substringBefore(" (")
                                .trim()
                                .ifBlank { modelLabel }
                            val perBubble = isPerBubbleProfile(profileId)
                            val bTotal = update.bubbleTotal.coerceAtLeast(0)
                            val bFrac = if (perBubble && bTotal > 0) {
                                (update.bubbleDone.toFloat() / bTotal).coerceIn(0f, 0.95f)
                            } else 0f
                            val frac = (ocrWeight + (1f - ocrWeight) * ((translatedCount + bFrac) / total))
                                .coerceIn(ocrWeight, 0.99f)
                            val (detail, expanded) = when (update.phase) {
                                EnginePhase.LOADING_MODEL -> {
                                    val title = if (profileId == "fast") {
                                        "Проверка словаря ML Kit…"
                                    } else {
                                        "Загрузка модели $shortModel…"
                                    }
                                    title to "$title\nСтр. $pageNum / $total · баблов в главе: $totalChapterBubbles"
                                }
                                EnginePhase.PREPARING_PREFIX -> {
                                    "Подготовка контекста · $shortModel" to
                                        "Подготовка контекста · $shortModel (${update.backendLabel})\nСтр. $pageNum / $total · баблов: $doneChapterBubbles / $totalChapterBubbles"
                                }
                                EnginePhase.PREFILLING, EnginePhase.GENERATING -> {
                                    val verb = if (update.phase == EnginePhase.PREFILLING) "Анализ" else "Перевод"
                                    if (perBubble && bTotal > 0) {
                                        val bCur = (update.bubbleDone + 1).coerceAtMost(bTotal)
                                        val bubblesSoFar = (doneChapterBubbles + update.bubbleDone).coerceAtMost(totalChapterBubbles)
                                        "$verb · стр. $pageNum/$total · бабл $bCur/$bTotal" to
                                            "$verb · стр. $pageNum / $total · бабл $bCur / $bTotal\n$shortModel (${update.backendLabel}) · баблов: $bubblesSoFar / $totalChapterBubbles"
                                    } else {
                                        val suffix = when {
                                            update.tokens > 0 -> " · ${update.tokens} ток."
                                            bTotal > 0 -> " · $bTotal бабл."
                                            else -> ""
                                        }
                                        "$verb · стр. $pageNum/$total$suffix" to
                                            "$verb · стр. $pageNum / $total$suffix\n$shortModel (${update.backendLabel}) · баблов: $doneChapterBubbles / $totalChapterBubbles"
                                    }
                                }
                            }
                            liveUpdates.trySend(
                                ChapterProgress(
                                    progress = frac,
                                    detail = detail,
                                    subText = stage2Sub,
                                    expandedText = expanded,
                                    indeterminate = update.phase == EnginePhase.LOADING_MODEL || frac <= 0f
                                )
                            )
                        }
                    )
                } finally {
                    liveUpdates.close()
                }
                pump.join()
            }
            onProgress(
                ChapterProgress(
                    progress = 1f,
                    detail = "Готово · $total / $total стр.",
                    subText = stage2Sub
                )
            )
        }
    }

    // Legacy single-page entry kept for tests/callers if needed.
    internal suspend fun translateStored(chapter: Chapter, pages: List<Page>, page: Int) {
        val cached = dao.translation(chapter.key, page)?.data
        val profileId = normalizeProfile(profile())
        if (cached?.profile == profileId && cached.language == chapter.language.lowercase().substringBefore('-')) return
        val source = requireNotNull(local.file(chapter)) { "Глава удалена" }
        val dir = pageDir(chapter).apply { mkdirs() }
        val input = File.createTempFile("ocr", ".part", dir)
        try {
            extractPage(source, pages, page, input)
            translate(chapter, page, input, chapter.language)
        } finally {
            input.delete()
        }
    }

    suspend fun delete(chapter: Chapter) = withContext(Dispatchers.IO) {
        dao.task(chapter.key)?.let { cancel(it) }
        lock(chapter).withLock {
            val file = local.file(chapter)
            if (file != null) check(file.delete()) { "Не удалось удалить главу" }
            pageDir(chapter).walkBottomUp().forEach { it.delete() }
            val imported = chapter.sourceId == "local"
            if (imported) local.coverFile(chapter).delete()
            db.withTransaction {
                dao.removeTranslations(chapter.key)
                val old = dao.chapter(chapter.key) ?: return@withTransaction
                if (imported) {
                    dao.removeChapter(chapter.key)
                    dao.removeItem(old.mangaKey)
                    dao.bindings(old.mangaKey).forEach { dao.unbind(old.mangaKey, it.tracker) }
                } else {
                    dao.putChapter(old.copy(downloaded = false))
                    dao.recount(old.mangaKey)
                }
            }
        }
    }

    fun schedule(hours: Int, wifiOnly: Boolean) = jobs.schedule(hours, wifiOnly)
    fun checkNow() = jobs.checkNow()
    suspend fun chargingChanged() = jobs.chargingChanged(this)
    suspend fun reconcilePendingQueue() = jobs.reconcile(this)
    internal suspend fun kickQueue(expedited: Boolean = false) = jobs.kick(this, expedited)

    fun isTaskWaitingForCharger(task: DownloadTask): Boolean =
        isTaskWaitingForCharger(
            task = task,
            chargingOnlySetting = charging(),
            isDeviceCharging = isDeviceCharging(app),
            isChapterDownloaded = local.file(task.chapter) != null
        )

    suspend fun enqueue(
        chapter: Chapter,
        translate: Boolean = false,
        now: Boolean = false,
        languageOverride: String? = null
    ) = withContext(Dispatchers.IO) {
        val target = languageOverride?.takeIf { it.isNotBlank() }?.let { chapter.copy(language = it) } ?: chapter
        val ru = translate && !target.language.equals("ru", true)
        val stored = local.file(target) != null
        if (stored && !ru) return@withContext
        jobs.start(DownloadTask(target, ru, progress = 0f, immediate = now), this@Storage)
    }

    suspend fun now(task: DownloadTask) = enqueue(task.chapter, task.translate, now = true)
    suspend fun pause(task: DownloadTask) {
        clearTaskLiveInfo(task.key)
        jobs.stop(task, pause = true, storage = this)
    }
    suspend fun cancel(task: DownloadTask) {
        clearTaskLiveInfo(task.key)
        jobs.stop(task, pause = false, storage = this)
    }

    internal suspend fun store(chapter: Chapter, onPage: suspend (done: Int, total: Int) -> Unit) = withContext(Dispatchers.IO) {
        lock(chapter).withLock {
            if (local.file(chapter) == null) {
                require(chapter.sourceId != "local") { "Книга удалена" }
                val pages = pages(chapter)
                onPage(0, pages.size)
                val completed = AtomicInteger(0)
                Cbz.write(books.chapterPath(chapter, "cbz"), pages.size) { index, tmp ->
                    currentCoroutineContext().ensureActive()
                    val cached = pageDir(chapter).resolve("$index.img")
                    if (cached.isFile) cached.copyTo(tmp, overwrite = true) else download(pages[index], tmp)
                    currentCoroutineContext().ensureActive()
                    val done = completed.incrementAndGet()
                    onPage(done, pages.size)
                }
            }
            db.withTransaction {
                val item = dao.chapter(chapter.key) ?: ChapterItem(chapter)
                dao.putChapter(item.copy(downloaded = true))
                dao.recount(item.mangaKey)
            }
        }
    }
}
