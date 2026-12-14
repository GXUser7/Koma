package app.koma.reader

import android.app.Application
import android.content.ComponentCallbacks2
import android.content.Context
import android.util.Log
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import app.koma.reader.core.Chapter
import app.koma.reader.core.Page
import app.koma.reader.ml.MangaTranslator
import app.koma.reader.ml.ModelDownloadListener
import app.koma.reader.ml.ModelNotInstalledException
import app.koma.reader.ml.ReaderPrefetchCore
import app.koma.reader.ml.Stages
import app.koma.reader.ml.TranslationStatus
import app.koma.reader.ml.normalizeProfile
import app.koma.reader.sources.*
import app.koma.reader.storage.*
import app.koma.reader.trackers.Trackers
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.koin.core.context.startKoin
import org.koin.dsl.module
import org.koin.android.ext.android.inject
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

sealed interface ReaderUiEvent {
    data class Message(val text: String) : ReaderUiEvent
    data class ChallengeRequired(val url: String) : ReaderUiEvent
}

/**
 * Application-scoped coordinator for Reader translation and Option B background handoff.
 * Lives on [KomaApp]'s supervisor scope so active page + lookahead (N..N+2) translation
 * survives Activity rotation and Recents swipe while finishing inside [ReaderBackgroundService],
 * then synchronously unloads the warm model before stopping the foreground service.
 */
class ReaderSessionController(
    private val app: Context,
    private val scope: CoroutineScope,
    private val storage: Storage,
    private val translator: MangaTranslator
) {
    private val handoffLock = Any()
    private val readerRevision = AtomicInteger(0)
    private val handoffGeneration = AtomicInteger(0)
    private val activeReaderSession = AtomicReference<Pair<Chapter, List<Page>>?>(null)
    @Volatile private var handoffActive = false
    @Volatile private var readerClosedDuringHandoff = false
    @Volatile private var activeProfile: String = ""
    @Volatile private var handoffDonePages = 0
    @Volatile private var handoffWindowTotal = 0

    init {
        scope.launch {
            translator.status.collect { st ->
                if (!handoffActive) return@collect
                val session = activeReaderSession.get()
                val totalPages = session?.second?.size ?: 0
                val title = buildHandoffTitle(session?.first)
                val (text, done, total) = when (st) {
                    is TranslationStatus.LoadingModel ->
                        Triple("Загрузка ${st.modelName} (${st.backendLabel})…", 0, 0)
                    is TranslationStatus.DetectingText ->
                        Triple("Стр. ${st.pageIndex + 1}/$totalPages · поиск баблов", handoffDonePages, handoffWindowTotal)
                    is TranslationStatus.RecognizingOcr ->
                        Triple("Стр. ${st.pageIndex + 1}/$totalPages · OCR ${st.done}/${st.total}", handoffDonePages, handoffWindowTotal)
                    is TranslationStatus.Translating ->
                        Triple("Стр. ${st.pageIndex + 1}/$totalPages · ${st.phaseLabel} (${st.backendLabel})", handoffDonePages, handoffWindowTotal)
                    else -> return@collect
                }
                ReaderBackgroundService.updateProgress(
                    context = app,
                    statusText = text,
                    title = title,
                    progressDone = done,
                    progressTotal = total
                )
            }
        }
    }

    private val _pageError = MutableStateFlow<TranslationStatus.Error?>(null)
    val pageError: StateFlow<TranslationStatus.Error?> = _pageError.asStateFlow()

    private val _events = MutableSharedFlow<ReaderUiEvent>(extraBufferCapacity = 16)
    val events: SharedFlow<ReaderUiEvent> = _events.asSharedFlow()

    val isHandoffActive: Boolean get() = handoffActive

    private val readerPrefetch = ReaderPrefetchCore(
        scope = scope,
        isReady = { chapterKey, pageIdx, lang, prof ->
            storage.isPageTranslated(chapterKey, pageIdx, lang, prof)
        },
        shouldBatchPreOcr = {
            val prof = activeProfile
            prof.isNotEmpty() &&
                (prof == "fast" || translator.models.isInstalled(prof)) &&
                (!translator.hasWarmEngine() || !translator.canCoexistOcrAndLlm())
        },
        preOcrWindow = { chapterKey, pageIndices, lang ->
            val session = activeReaderSession.get()
            if (session != null && session.first.key == chapterKey && pageIndices.isNotEmpty()) {
                try {
                    if (handoffActive) {
                        ReaderBackgroundService.updateProgress(
                            app,
                            "Распознавание текста (${pageIndices.size} стр.)"
                        )
                    }
                    storage.preOcrReaderPages(session.first, session.second, pageIndices, lang)
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    Log.w("KomaPrefetch", "Batch pre-OCR failed (${t.javaClass.simpleName}): ${t.message}")
                }
            }
        },
        processPage = { chapterKey, pageIdx, lang, prof, isPrefetchNow ->
            val session = activeReaderSession.get() ?: return@ReaderPrefetchCore
            if (session.first.key != chapterKey) return@ReaderPrefetchCore
            val total = session.second.size
            if (!isPrefetchNow()) {
                _pageError.value = null
            }
            if (handoffActive) {
                ReaderBackgroundService.updateProgress(app, "Перевод стр. ${pageIdx + 1} из $total")
            }
            try {
                storage.translateReaderPage(
                    chapter = session.first,
                    pages = session.second,
                    page = pageIdx,
                    language = lang,
                    profileId = prof,
                    isPrefetchNow = isPrefetchNow
                ) { idx, result ->
                    if (handoffActive) {
                        handoffDonePages = (handoffDonePages + 1).coerceAtMost(handoffWindowTotal.coerceAtLeast(1))
                        ReaderBackgroundService.updateProgress(
                            context = app,
                            statusText = "Готова стр. ${idx + 1} из $total",
                            title = buildHandoffTitle(session.first),
                            progressDone = handoffDonePages,
                            progressTotal = handoffWindowTotal
                        )
                    }
                    if (!isPrefetchNow() && result.bubbles.isEmpty()) {
                        _events.tryEmit(ReaderUiEvent.Message("На странице ${idx + 1} текст не найден"))
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: ModelNotInstalledException) {
                // Handled by TranslationStatus.ModelMissing / ModelIncomplete / DownloadingModel banner.
                if (handoffActive && !isPrefetchNow()) {
                    finishBackgroundHandoff(stopPrefetch = false)
                }
            } catch (t: Throwable) {
                Log.w("KomaPrefetch", "Prefetch/reader page $pageIdx failed (${t.javaClass.simpleName}): ${t.message}")
                if (!isPrefetchNow()) {
                    if (t is VerificationRequired) {
                        _events.tryEmit(ReaderUiEvent.ChallengeRequired(t.url))
                        _pageError.value = TranslationStatus.Error(
                            title = "Требуется проверка источника",
                            message = t.message?.takeIf { it.isNotBlank() }
                                ?: "Пройди проверку в браузере и нажми «Повторить».",
                            profileId = prof,
                            pageIndex = pageIdx
                        )
                    } else {
                        val cur = translator.status.value
                        val alreadyReported = cur is TranslationStatus.Error ||
                            cur is TranslationStatus.ModelMissing ||
                            cur is TranslationStatus.ModelIncomplete ||
                            cur is TranslationStatus.DownloadingModel
                        if (!alreadyReported) {
                            _pageError.value = TranslationStatus.Error(
                                title = "Ошибка загрузки страницы",
                                message = t.message?.takeIf { it.isNotBlank() }
                                    ?: "Не удалось загрузить страницу ${pageIdx + 1}.",
                                profileId = prof,
                                pageIndex = pageIdx
                            )
                        }
                    }
                    if (handoffActive) {
                        finishBackgroundHandoff(stopPrefetch = false)
                    }
                }
            }
        },
        onState = { chapterKey, activePage, inFlightPage, prefetchingPage ->
            val total = activeReaderSession.get()?.second?.size ?: 0
            translator.updatePrefetch(chapterKey, activePage, inFlightPage, prefetchingPage, total)
            if (handoffActive && inFlightPage != null) {
                val statusText = if (total > 0) {
                    "Перевод стр. ${inFlightPage + 1} из $total"
                } else {
                    "Перевод стр. ${inFlightPage + 1}"
                }
                ReaderBackgroundService.updateProgress(app, statusText)
            }
        },
        onAllReady = {
            _pageError.value = null
            translator.clearStatus()
            if (handoffActive) {
                finishBackgroundHandoff(stopPrefetch = false)
            }
        },
        onAbortCurrent = {
            translator.cancelReaderActive()
        },
        onForegroundDemand = { active ->
            Stages.setForegroundDemand(active)
        },
        onPromoteInFlight = { pageIdx ->
            translator.promoteInFlightToForeground(pageIdx)
        }
    )

    fun cachedPages(chapterKey: String): List<Page>? =
        activeReaderSession.get()?.takeIf { it.first.key == chapterKey }?.second

    fun hasPendingWork(): Boolean = readerPrefetch.hasPendingWork()

    fun request(
        chapter: Chapter,
        pages: List<Page>,
        visiblePage: Int,
        language: String,
        profile: String,
        enabled: Boolean,
        forceImmediate: Boolean = false
    ) {
        val lang = language.lowercase().substringBefore('-')
        if (!enabled || lang == "ru") {
            stop(closingReader = false)
            return
        }
        if (pages.isEmpty() || visiblePage !in pages.indices) {
            return
        }
        val normalizedProfile = normalizeProfile(profile)
        _pageError.value = null
        activeProfile = normalizedProfile
        activeReaderSession.set(chapter to pages)
        readerClosedDuringHandoff = false
        translator.onReaderTranslationActive()
        val rev = if (forceImmediate) readerRevision.incrementAndGet() else readerRevision.get()
        readerPrefetch.request(
            demand = ReaderPrefetchCore.Demand(
                chapterKey = chapter.key,
                totalPages = pages.size,
                visiblePage = visiblePage,
                language = lang,
                profile = normalizedProfile,
                lookahead = 2,
                revision = rev
            ),
            forceImmediate = forceImmediate
        )
    }

    suspend fun retranslate(
        chapter: Chapter,
        pages: List<Page>,
        page: Int,
        language: String,
        profile: String
    ) {
        readerPrefetch.stop()
        _pageError.value = null
        storage.dao.removeTranslation(chapter.key, page)
        request(
            chapter = chapter,
            pages = pages,
            visiblePage = page,
            language = language,
            profile = profile,
            enabled = true,
            forceImmediate = true
        )
    }

    fun stop(closingReader: Boolean = false) {
        readerPrefetch.stop()
        _pageError.value = null
        translator.clearStatus()
        if (closingReader) {
            activeReaderSession.set(null)
            translator.onReaderClosed()
        } else {
            translator.onReaderTranslationInactive()
        }
        if (handoffActive) {
            finishBackgroundHandoff(stopPrefetch = false)
        }
    }

    fun onReaderDisposed() {
        if (handoffActive) {
            // Activity was destroyed in background (e.g. Recents swipe) while Option B handoff is running:
            // let N..N+2 finish, then synchronously unload model and stop FGS.
            readerClosedDuringHandoff = true
            return
        }
        stop(closingReader = true)
    }

    fun onViewModelCleared() {
        if (handoffActive) {
            readerClosedDuringHandoff = true
            return
        }
        if (activeReaderSession.get() != null) {
            stop(closingReader = true)
        }
    }

    fun retryAfterChallenge() {
        _pageError.value = null
        readerPrefetch.resumeIfNeeded()
    }

    fun onActivityPaused(isChangingConfigurations: Boolean) {
        if (isChangingConfigurations) return
        val shouldStart = synchronized(handoffLock) {
            !handoffActive && readerPrefetch.hasPendingWork()
        }
        if (!shouldStart) return

        // Enter handoff BEFORE starting FGS so ON_STOP / TRIM_MEMORY_UI_HIDDEN never unload mid-flight.
        translator.enterBackgroundHandoff()
        val session = activeReaderSession.get()
        val prefetchSnap = translator.prefetch.value
        val activePage = prefetchSnap.activePage ?: prefetchSnap.inFlightPage ?: 0
        val totalPages = session?.second?.size ?: 0
        handoffDonePages = 0
        handoffWindowTotal = if (totalPages > 0) (totalPages - activePage).coerceIn(1, 3) else 0
        val initialStatus = buildInitialHandoffStatus()
        val started = ReaderBackgroundService.start(
            context = app,
            statusText = initialStatus,
            title = buildHandoffTitle(session?.first),
            progressDone = 0,
            progressTotal = handoffWindowTotal
        )
        if (!started) {
            scope.launch { translator.exitBackgroundHandoffAndUnloadIfIdle() }
            return
        }
        synchronized(handoffLock) {
            handoffActive = true
            handoffGeneration.incrementAndGet()
        }
        if (!readerPrefetch.hasPendingWork()) {
            finishBackgroundHandoff(stopPrefetch = false)
        }
    }

    fun onActivityResumed() {
        // Flip appInBackground=false BEFORE exiting handoff so the warm LLM stays resident in foreground!
        translator.onAppForeground()
        val (wasHandoff, closedWhileAway, gen) = synchronized(handoffLock) {
            val active = handoffActive
            val closed = readerClosedDuringHandoff
            handoffActive = false
            readerClosedDuringHandoff = false
            Triple(active, closed, handoffGeneration.get())
        }
        if (wasHandoff) {
            scope.launch {
                try {
                    translator.exitBackgroundHandoffAndUnloadIfIdle()
                } finally {
                    if (handoffGeneration.get() == gen && !handoffActive) {
                        ReaderBackgroundService.stop(app)
                    }
                }
            }
        }
        if (closedWhileAway) {
            stop(closingReader = true)
            return
        }
        readerPrefetch.resumeIfNeeded()
    }

    fun onBackgroundServiceTimeout() {
        finishBackgroundHandoff(stopPrefetch = true)
    }

    private fun buildHandoffTitle(chapter: Chapter?): String {
        val num = chapter?.number?.toString()?.removeSuffix(".0")
        return if (!num.isNullOrBlank()) "Koma · Перевод гл. $num" else "Koma · Перевод в фоне"
    }

    private fun buildInitialHandoffStatus(): String {
        val total = activeReaderSession.get()?.second?.size ?: 0
        val inFlight = translator.prefetch.value.inFlightPage
        return when {
            inFlight != null && total > 0 -> "Перевод стр. ${inFlight + 1} из $total"
            inFlight != null -> "Перевод стр. ${inFlight + 1}"
            else -> "Перевод страниц в фоне"
        }
    }

    private fun finishBackgroundHandoff(stopPrefetch: Boolean) {
        val (closedWhileAway, gen) = synchronized(handoffLock) {
            if (!handoffActive) return
            handoffActive = false
            val closed = readerClosedDuringHandoff
            readerClosedDuringHandoff = false
            closed to handoffGeneration.get()
        }
        if (stopPrefetch) {
            readerPrefetch.stop()
            translator.clearStatus()
        }
        if (closedWhileAway) {
            activeReaderSession.set(null)
            translator.onReaderClosed()
            translator.onAppBackground(urgent = false)
        }
        scope.launch {
            try {
                translator.exitBackgroundHandoffAndUnloadIfIdle()
            } finally {
                if (handoffGeneration.get() == gen && !handoffActive) {
                    ReaderBackgroundService.stop(app)
                }
            }
        }
    }
}

@Serializable
data class Preferences(
    val profile: String = "litert_hymt3",
    val interval: Int = 12,
    val wifi: Boolean = true,
    val charging: Boolean = true,
    val priority: List<String> = listOf("remanga", "mangadex"),
    val mirrors: Map<String, String> = emptyMap(),
    val mode: Int = 0,
    val cols: Int = 3,
    val chaptersNewest: Boolean = true
)

private val Context.store by preferencesDataStore("koma")
private val options = stringPreferencesKey("settings")
private val json = Json { ignoreUnknownKeys = true }

class KomaApp : Application(), StorageHost, SingletonImageLoader.Factory {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val prefs = MutableStateFlow(Preferences())
    val settings = prefs.asStateFlow()
    private lateinit var client: okhttp3.OkHttpClient
    val sources: Sources by inject()
    val trackers: Trackers by inject()
    val translator: MangaTranslator by inject()
    override val storage: Storage by inject()
    lateinit var readerController: ReaderSessionController
        private set

    override fun onCreate() {
        super.onCreate()
        // WebView can synchronously post to the main looper. Initialize before any
        // background worker can acquire a Koin singleton lock around CookieManager.
        client = createHttpClient(this)
        val app = this
        startKoin {
            modules(module {
                single { Sources(app, client) }
                single { MangaTranslator(app, client) }
                single { Storage(app).apply {
                    source = { if (it == "local") local else sources.source(it) }
                    download = { page, file -> sources.download(page, file) }
                    translator = get()
                    profile = { normalizeProfile(settings.value.profile) }
                    charging = { settings.value.charging }
                } }
                single { Trackers(app, storage.dao, client) }
            })
        }
        // Workers created by WorkManager after a cold start must use the persisted profile.
        val saved = try { runBlocking(Dispatchers.IO) { store.data.first()[options] } }
            catch (_: java.io.IOException) { null }
        val loaded = saved?.let { runCatching { json.decodeFromString<Preferences>(it) }.getOrNull() } ?: Preferences()
        prefs.value = loaded.copy(profile = normalizeProfile(loaded.profile))
        prefs.value.mirrors.forEach { (id, host) -> runCatching { sources.setDomain(id, host) } }

        readerController = ReaderSessionController(this, scope, storage, translator)
        ReaderBackgroundService.onTimeoutCallback = {
            readerController.onBackgroundServiceTimeout()
        }
        ModelDownloadService.onPauseRequested = {
            translator.models.pauseAll()
        }
        translator.models.downloadListener = object : ModelDownloadListener {
            override fun onDownloadStarted(modelName: String, downloadedBytes: Long, totalBytes: Long) {
                ModelDownloadService.start(this@KomaApp, modelName, downloadedBytes, totalBytes)
            }
            override fun onDownloadProgress(modelName: String, downloadedBytes: Long, totalBytes: Long) {
                ModelDownloadService.updateProgress(this@KomaApp, modelName, downloadedBytes, totalBytes)
            }
            override fun onDownloadFinished(anyActive: Boolean, completedName: String?, error: String?) {
                if (!anyActive) {
                    ModelDownloadService.stop(this@KomaApp, completedName, error)
                }
            }
        }

        scope.launch { storage.reconcilePendingQueue() }
        scope.launch { settings.map { it.charging }.distinctUntilChanged().drop(1).collect { storage.chargingChanged() } }
        scope.launch {
            settings.map { it.interval to it.wifi }.distinctUntilChanged().collect { (hours, wifi) ->
                storage.schedule(hours, wifi)
            }
        }
        // Protect active background chapter workers and Option B Reader handoffs from ON_STOP /
        // TRIM_MEMORY_UI_HIDDEN unload, while reclaiming warm LLM RAM immediately when idle in background.
        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                translator.onAppForeground()
            }
            override fun onStop(owner: LifecycleOwner) {
                translator.onAppBackground(urgent = false)
            }
        })
    }

    fun onActivityPaused(isChangingConfigurations: Boolean = false) {
        readerController.onActivityPaused(isChangingConfigurations)
    }

    fun onActivityStopped() {
        translator.onAppBackground(urgent = false)
    }

    fun onActivityResumed() {
        readerController.onActivityResumed()
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        when {
            // Note: TRIM_MEMORY_RUNNING_CRITICAL (15) < TRIM_MEMORY_UI_HIDDEN (20), so compare exact equality
            // for running-critical and >= TRIM_MEMORY_MODERATE (60) for OOM pressure without flipping appInBackground.
            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
                level >= ComponentCallbacks2.TRIM_MEMORY_MODERATE -> translator.onMemoryPressure(level)
            level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> translator.onAppBackground(urgent = false)
        }
    }

    @Suppress("DEPRECATION")
    override fun onLowMemory() {
        super.onLowMemory()
        translator.onMemoryPressure(ComponentCallbacks2.TRIM_MEMORY_COMPLETE)
    }

    suspend fun change(block: (Preferences) -> Preferences) {
        var profileChanged = false
        var nextProfile = ""
        store.edit { data ->
            val old = prefs.value
            val next = block(old).let { it.copy(profile = normalizeProfile(it.profile)) }
            require(next.priority.isNotEmpty())
            (old.mirrors.keys - next.mirrors.keys).forEach { sources.setDomain(it, "") }
            next.mirrors.forEach { (id, host) ->
                if (host != old.mirrors[id]) sources.setDomain(id, host)
            }
            data[options] = json.encodeToString(next)
            prefs.value = next
            if (next.profile != old.profile) {
                profileChanged = true
                nextProfile = next.profile
            }
        }
        if (profileChanged && translator.hasWarmEngine() && translator.loadedProfile.value != nextProfile) {
            translator.unloadIfIdle()
        }
    }

    override fun newImageLoader(context: Context) = ImageLoader.Builder(context)
        .components { add(OkHttpNetworkFetcherFactory(callFactory = { client })) }.build()
}
