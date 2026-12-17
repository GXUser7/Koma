package app.koma.reader

import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.koma.reader.core.*
import app.koma.reader.sources.HomeFeed
import app.koma.reader.sources.HomePager
import app.koma.reader.sources.RecommendationEngine
import app.koma.reader.sources.VerificationRequired
import app.koma.reader.sources.mergeMangaPair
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
    private var homeGeneration = 0L
    private val homeState = MutableStateFlow(HomeState())
    val home = homeState.asStateFlow()
    var searchStart = SearchFilter()
    val messages = Channel<String>(Channel.BUFFERED)
    val challenge = MutableStateFlow<Challenge?>(null)
    val details = MutableStateFlow<Manga?>(null)
    val reading = MutableStateFlow<Reading?>(null)
    val detailsBusy = MutableStateFlow(false)
    val detailsError = MutableStateFlow<String?>(null)
    val detailsVerifyUrl = MutableStateFlow<String?>(null)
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
        refresh(force = false)
        viewModelScope.launch {
            settings.map { it.priority to it.mirrors }
                .distinctUntilChanged()
                .drop(1)
                .collectLatest {
                    delay(350)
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
        val gen = ++homeGeneration
        val prefs = settings.value
        val previous = home.value.feed
        homeState.value = HomeState(previous, loading = true, refreshing = !previous.isEmpty)
        feedsJob = viewModelScope.launch {
            val refreshScope = this
            try {
                val (session, feed) = engine.openHome(prefs.priority, prefs.mirrors, force) { partial ->
                    refreshScope.launch {
                        if (homeGeneration == gen && previous.isEmpty) {
                            homeState.value = HomeState(partial, loading = true)
                        }
                    }
                }
                ensureActive()
                if (homeGeneration == gen) {
                    pager = session
                    homeState.value = HomeState(feed, loading = false)
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                if (homeGeneration == gen) {
                    homeState.value = HomeState(previous.copy(hasMore = false, canRetry = false), loading = false)
                    failure(e)
                }
            }
        }
    }

    fun loadMore(retry: Boolean = false) {
        val session = pager ?: run {
            if (retry) refresh(force = true)
            return
        }
        val state = home.value
        if (state.loading || state.loadingMore || !(state.feed.hasMore || retry && state.feed.canRetry)) return
        val gen = homeGeneration
        homeState.value = state.copy(loadingMore = true)
        feedsJob = viewModelScope.launch {
            try {
                val nextFeed = session.next(retry)
                ensureActive()
                if (homeGeneration == gen) {
                    homeState.value = HomeState(nextFeed, loading = false)
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                if (homeGeneration == gen) {
                    homeState.value = state.copy(
                        feed = state.feed.copy(hasMore = false, canRetry = true),
                        loading = false,
                        loadingMore = false
                    )
                    failure(e)
                }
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
            val existing = dao.item(m.key)?.manga
            val initial = if (existing != null) mergeMangaPair(existing, m, sources::languageOf) else m
            details.value = initial
            detailsError.value = null
            detailsVerifyUrl.value = null
            navigate()
            loadDetails(initial)
        }
    }

    fun retryDetails() {
        val m = details.value ?: return
        detailJob?.cancel()
        detailJob = action { loadDetails(m) }
    }

    private suspend fun loadDetails(m: Manga) {
        detailsError.value = null
        detailsVerifyUrl.value = null
        detailsBusy.value = true
        var primaryLoaded = false
        var loadedFull = m
        var primaryChapters: List<Chapter> = emptyList()
        try {
            if (m.sourceId == "local") return
            val source = sources.source(m.sourceId)
            val fetchedDetails = withContext(Dispatchers.IO) { source.getDetails(m) }
            val full = mergeMangaPair(fetchedDetails, m, sources::languageOf)
            loadedFull = full
            details.value = full
            storage.merge(full, emptyList())
            primaryChapters = withContext(Dispatchers.IO) { source.getChapters(full) }
            val primaryLangs = primaryChapters.map { it.language.lowercase().substringBefore('-') }
                .filter(String::isNotBlank)
                .distinct()
            val fullWithLangs = if (primaryLangs.isNotEmpty()) {
                full.copy(languages = primaryLangs)
            } else full
            loadedFull = fullWithLangs
            details.value = fullWithLangs
            storage.merge(fullWithLangs, primaryChapters)
            primaryLoaded = true
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            val hasCachedChapters = withContext(Dispatchers.IO) { dao.chapterList(m.key).isNotEmpty() }
            if (e is VerificationRequired) {
                detailsVerifyUrl.value = e.url
                // Never slam a blocking modal dialog over Details; offer inline Notice trigger instead.
                detailsError.value = if (hasCachedChapters) {
                    "Источник запросил проверку (показаны сохранённые главы)"
                } else {
                    e.message ?: "Источник требует проверки в браузере"
                }
            } else {
                detailsError.value = e.message ?: "Источник не отвечает"
            }
        } finally {
            detailsBusy.value = false
        }

        if (primaryLoaded) {
            loadAlternateLanguages(loadedFull, primaryChapters)
        }
    }

    private suspend fun loadAlternateLanguages(primary: Manga, primaryChapters: List<Chapter>) {
        try {
            val enriched = withContext(Dispatchers.IO) {
                sources.enrichMetadata(listOf(primary)).firstOrNull() ?: primary
            }
            if (enriched != primary) {
                details.value = enriched
                storage.merge(enriched, emptyList())
            }
            val primaryLangs = primaryChapters
                .mapTo(hashSetOf()) { it.language.lowercase().substringBefore('-') }
                .filter(String::isNotBlank)
                .toHashSet()
            val existingAltSourceIds = enriched.altSources.mapTo(hashSetOf()) { it.sourceId }
            val discovered = withContext(Dispatchers.IO) {
                sources.discoverAlternateSources(
                    manga = enriched,
                    priority = settings.value.priority,
                    existingSourceIds = existingAltSourceIds,
                    coveredLanguages = primaryLangs
                )
            }
            var updated = enriched
            for (alt in discovered) {
                updated = mergeMangaPair(updated, alt, sources::languageOf)
            }
            val refs = updated.altSources
            if (refs.isEmpty()) {
                if (updated != enriched) {
                    details.value = updated
                    storage.merge(updated, emptyList())
                }
                return
            }

            val priorityOrder = settings.value.priority
            val orderedRefs = refs.sortedBy { ref ->
                val idx = priorityOrder.indexOf(ref.sourceId)
                if (idx >= 0) idx else Int.MAX_VALUE
            }
            val fetchedByRef = withContext(Dispatchers.IO) {
                coroutineScope {
                    orderedRefs.map { ref ->
                        async {
                            ref to try {
                                withTimeoutOrNull(6_500L) {
                                    val altManga = updated.copy(
                                        id = ref.id,
                                        sourceId = ref.sourceId,
                                        url = ref.url,
                                        extra = ref.extra
                                    )
                                    sources.source(ref.sourceId).getChapters(altManga)
                                }.orEmpty()
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                emptyList()
                            }
                        }
                    }.map { it.await() }
                }
            }

            val claimedLangs = primaryLangs.toMutableSet()
            val extraChapters = mutableListOf<Chapter>()
            for ((_, chList) in fetchedByRef) {
                val byLang = chList.groupBy { it.language.lowercase().substringBefore('-') }
                for ((lang, group) in byLang) {
                    if (lang.isBlank() || lang in claimedLangs) continue
                    claimedLangs += lang
                    extraChapters.addAll(group)
                }
            }
            val allLangs = claimedLangs.filter(String::isNotBlank).ifEmpty { updated.languages }.distinct()
            val finalManga = updated.copy(languages = allLangs)
            details.value = finalManga
            storage.merge(finalManga, extraChapters)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Alternate language discovery is strictly best-effort; never fail the primary Details screen.
        }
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
