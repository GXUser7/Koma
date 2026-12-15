package app.koma.reader

import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.koma.reader.core.*
import app.koma.reader.sources.HomeFeed
import app.koma.reader.sources.HomePager
import app.koma.reader.sources.RecommendationEngine
import app.koma.reader.sources.VerificationRequired
import app.koma.reader.sources.needsSource
import app.koma.reader.storage.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*

data class HomeState(
    val feed: HomeFeed = HomeFeed(),
    val loading: Boolean = true,
    val loadingMore: Boolean = false,
    val refreshing: Boolean = false
)
data class Challenge(val url: String, val retry: () -> Unit)
data class Reading(val manga: Manga, val item: ChapterItem, val ru: Boolean)

class KomaModel(val app: KomaApp) : AndroidViewModel(app) {
    val storage = app.storage
    val dao = storage.dao
    val sources = app.sources
    val settings = app.settings
    val readerError = app.readerController.pageError
    val books = dao.all().stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val tasks = dao.tasks().stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    private val engine = RecommendationEngine(sources, dao)
    private var pager: HomePager? = null
    private val homeState = MutableStateFlow(HomeState())
    val home = homeState.asStateFlow()
    var searchStart = SearchFilter()
    val messages = Channel<String>(Channel.BUFFERED)
    val challenge = MutableStateFlow<Challenge?>(null)
    val details = MutableStateFlow<Manga?>(null)
    val reading = MutableStateFlow<Reading?>(null)
    val detailsBusy = MutableStateFlow(false)
    val detailsError = MutableStateFlow<String?>(null)
    val resolving = MutableStateFlow(false)
    private var detailJob: Job? = null
    private var feedsJob: Job? = null
    private val progressLock = kotlinx.coroutines.sync.Mutex()

    init {
        viewModelScope.launch {
            app.readerController.events.collect { event ->
                when (event) {
                    is ReaderUiEvent.Message -> message(event.text)
                    is ReaderUiEvent.ChallengeRequired -> challenge.value = Challenge(event.url) {
                        app.readerController.retryAfterChallenge()
                    }
                }
            }
        }
        viewModelScope.launch {
            settings.map { it.priority to it.mirrors }.distinctUntilChanged().collect {
                refresh(force = false)
            }
        }
    }

    fun cachedReaderPages(chapterKey: String): List<Page>? =
        app.readerController.cachedPages(chapterKey)

    fun requestReaderTranslation(
        chapter: Chapter,
        pages: List<Page>,
        visiblePage: Int,
        language: String,
        profile: String,
        enabled: Boolean,
        forceImmediate: Boolean = false
    ) {
        app.readerController.request(
            chapter = chapter,
            pages = pages,
            visiblePage = visiblePage,
            language = language,
            profile = profile,
            enabled = enabled,
            forceImmediate = forceImmediate
        )
    }

    fun retranslateReaderPage(
        chapter: Chapter,
        pages: List<Page>,
        page: Int,
        language: String,
        profile: String
    ) = action {
        app.readerController.retranslate(chapter, pages, page, language, profile)
    }

    fun stopReaderTranslation(closingReader: Boolean = false) {
        app.readerController.stop(closingReader = closingReader)
    }

    fun onReaderDisposed() {
        app.readerController.onReaderDisposed()
    }

    override fun onCleared() {
        app.readerController.onViewModelCleared()
        super.onCleared()
    }

    fun message(text: String) { messages.trySend(text) }
    fun failure(e: Throwable, retry: (() -> Unit)? = null) {
        if (e is CancellationException) throw e
        if (e is VerificationRequired && retry != null) challenge.value = Challenge(e.url, retry)
        else message(e.message ?: "Не удалось выполнить действие")
    }

    fun action(block: suspend () -> Unit): Job = viewModelScope.launch {
        try { block() } catch (e: Exception) { failure(e) { action(block) } }
    }

    fun configure(block: (Preferences) -> Preferences) = action { app.change(block) }
    fun label(id: String) = when (id) {
        "local" -> "С устройства"
        "anilist" -> "AniList"
        "shikimori" -> "Shikimori"
        "mangadex" -> "MangaDex"
        "remanga" -> "ReManga"
        else -> sources.descriptors.find { it.id == id }?.name ?: id
    }

    fun sourceLanguage(id: String): String? = when (id) {
        "local", "anilist", "shikimori" -> null
        "mangadex" -> "multi"
        "remanga" -> "ru"
        else -> sources.descriptors.find { it.id == id }?.language
    }

    fun refresh(force: Boolean = true) {
        feedsJob?.cancel()
        pager = null
        val prefs = settings.value
        val previous = home.value.feed
        homeState.value = HomeState(previous, refreshing = force && !previous.isEmpty)
        feedsJob = viewModelScope.launch {
            try {
                val (session, feed) = engine.openHome(prefs.priority, prefs.mirrors, force) { partial ->
                    if (previous.isEmpty && isActive) {
                        homeState.value = HomeState(partial)
                    }
                }
                pager = session
                homeState.value = HomeState(feed, loading = false)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                homeState.value = HomeState(previous.copy(hasMore = false), loading = false)
                failure(e)
            }
        }
    }

    fun loadMore(retry: Boolean = false) {
        val session = pager ?: return
        val state = home.value
        if (state.loading || state.loadingMore || !(state.feed.hasMore || retry && state.feed.canRetry)) return
        homeState.value = state.copy(loadingMore = true)
        feedsJob = viewModelScope.launch {
            try {
                homeState.value = HomeState(session.next(retry), loading = false)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                homeState.value = state.copy(feed = state.feed.copy(hasMore = false, canRetry = true))
                failure(e)
            }
        }
    }

    suspend fun resolve(input: Manga): Manga {
        if (!input.needsSource) return input
        return books.value.firstOrNull { item ->
            !item.manga.needsSource && (
                input.anilistId != null && item.manga.anilistId == input.anilistId ||
                input.malId != null && item.manga.malId == input.malId
            )
        }?.manga ?: withContext(Dispatchers.IO) { sources.resolve(input, settings.value.priority) }
    }

    fun open(input: Manga, navigate: () -> Unit) {
        detailJob?.cancel()
        detailJob = action {
            resolving.value = true
            val m = try { resolve(input) } finally { resolving.value = false }
            details.value = dao.item(m.key)?.manga ?: m
            detailsError.value = null
            navigate()
            loadDetails(m)
        }
    }

    fun retryDetails() {
        val m = details.value ?: return
        detailJob?.cancel()
        detailJob = action { loadDetails(m) }
    }

    private suspend fun loadDetails(m: Manga) {
        detailsError.value = null
        detailsBusy.value = true
        try {
            if (m.sourceId == "local") return
            val source = sources.source(m.sourceId)
            val full = withContext(Dispatchers.IO) { source.getDetails(m) }.let {
                it.copy(anilistId = m.anilistId ?: it.anilistId, malId = m.malId ?: it.malId)
            }
            details.value = full
            storage.merge(full, emptyList())
            val chapters = withContext(Dispatchers.IO) { source.getChapters(full) }
            storage.merge(full, chapters)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            detailsError.value = e.message ?: "Источник не отвечает"
            if (e is VerificationRequired) challenge.value = Challenge(e.url, ::retryDetails)
        } finally { detailsBusy.value = false }
    }

    fun progress(book: Reading, page: Int, size: Int) = action {
        progressLock.lock()
        try {
            storage.progress(book.item.chapter, page, size)
            if (page == size - 1) app.trackers.read(book.manga.key, book.item.chapter.number.toInt())
        } finally { progressLock.unlock() }
    }

    fun login(uri: Uri) = action { message("Вход в ${app.trackers.callback(uri)} выполнен") }
}
