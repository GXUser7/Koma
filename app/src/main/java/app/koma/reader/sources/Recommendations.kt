package app.koma.reader.sources

import app.koma.reader.core.CatalogSort
import app.koma.reader.core.Manga
import app.koma.reader.core.RecommendationShelf
import app.koma.reader.core.SearchFilter
import app.koma.reader.core.canonicalGenreOrNull
import app.koma.reader.core.displayTitle
import app.koma.reader.storage.Feed
import app.koma.reader.storage.KomaDao
import app.koma.reader.storage.LibraryItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.IOException
import java.text.Normalizer

data class HomeFeed(
    val hero: List<Manga> = emptyList(),
    val shelves: List<RecommendationShelf> = emptyList(),
    val recommendations: List<Manga> = emptyList(),
    val hasMore: Boolean = false,
    val canRetry: Boolean = false,
    val errors: Map<String, String> = emptyMap(),
    val verificationUrl: String? = null
) {
    val isEmpty get() = hero.isEmpty() && shelves.isEmpty() && recommendations.isEmpty()
}

data class TasteProfile(
    val topGenres: List<String>,
    val genreWeights: Map<String, Double>,
    val seedManga: Manga?,
    val ownedKeys: Set<String>,
    val ownedAnilistIds: Set<Int>,
    val ownedTitles: Set<String>,
    val ownedMalIds: Set<Int> = emptySet()
)

/**
 * History stays in Room. Curated sections and the mixed catalogue share a single
 * taste snapshot. Only the first catalogue pages are cached on disk.
 */
class RecommendationEngine(
    private val sources: Sources,
    private val dao: KomaDao
) {
    private val json = Json { ignoreUnknownKeys = true }

    fun buildTasteProfile(items: List<LibraryItem>): TasteProfile {
        val ownedKeys = linkedSetOf<String>()
        val ownedAnilist = linkedSetOf<Int>()
        val ownedMal = linkedSetOf<Int>()
        val ownedTitles = linkedSetOf<String>()

        for (item in items) {
            if (item.inLibrary || item.lastRead > 0L) {
                ownedKeys += item.key
                item.manga.anilistId?.let { ownedAnilist += it }
                item.manga.malId?.let { ownedMal += it }
                val norm = normalizeTitle(item.manga.title)
                if (norm.isNotEmpty()) ownedTitles += norm
                item.manga.aliases.forEach { alias ->
                    val n = normalizeTitle(alias)
                    if (n.isNotEmpty()) ownedTitles += n
                }
            }
        }

        val active = items.filter { (it.inLibrary || it.lastRead > 0L) && it.status != "DROPPED" }
        val recentRank = active
            .filter { it.lastRead > 0L }
            .sortedByDescending { it.lastRead }
            .take(3)
            .mapIndexed { idx, item -> item.key to idx }
            .toMap()

        val weights = linkedMapOf<String, Double>()
        for (item in active) {
            val base = when {
                item.status == "CURRENT" -> 3.0
                item.status == "COMPLETED" -> 2.5
                item.lastRead > 0L -> 1.8
                else -> 1.2
            }
            val recencyBonus = when (recentRank[item.key]) {
                0 -> 2.0
                1 -> 1.2
                2 -> 0.6
                else -> 0.0
            }
            val score = base + recencyBonus
            item.manga.genres
                .mapNotNull(::canonicalGenreOrNull)
                .distinct()
                .forEach { genre ->
                    weights[genre] = (weights[genre] ?: 0.0) + score
                }
        }

        val sortedGenres = weights.entries
            .sortedWith(compareByDescending<Map.Entry<String, Double>> { it.value }.thenBy { it.key })
            .map { it.key }

        val seedCandidates = active.sortedWith(
            compareByDescending<LibraryItem> { it.lastRead > 0L }
                .thenByDescending { it.lastRead }
                .thenByDescending { it.status == "CURRENT" }
                .thenByDescending { it.manga.anilistId != null }
        )
        val seedManga = seedCandidates.firstOrNull { it.manga.anilistId != null }?.manga
            ?: seedCandidates.firstOrNull { it.manga.sourceId != "local" }?.manga

        return TasteProfile(
            topGenres = sortedGenres,
            genreWeights = weights,
            seedManga = seedManga,
            ownedKeys = ownedKeys,
            ownedAnilistIds = ownedAnilist,
            ownedMalIds = ownedMal,
            ownedTitles = ownedTitles
        )
    }

    fun filterOwned(items: List<Manga>, profile: TasteProfile): List<Manga> =
        items.filter(TitleIndex(profile)::add)

    internal suspend fun openHome(
        priority: List<String>,
        mirrors: Map<String, String>,
        forceRefresh: Boolean,
        onPartial: (HomeFeed) -> Unit
    ): Pair<HomePager, HomeFeed> = withContext(Dispatchers.IO) {
        val taste = buildTasteProfile(dao.all().first())
        val available = sources.descriptors.map { it.id }
        val ids = priority.filter { it in available }.distinct()
            .ifEmpty { listOf("remanga", "mangadex").filter { it in available } }
        val topGenres = taste.topGenres.take(2)
        val pager = HomePager(
            ids = ids,
            taste = taste,
            sourceLanguage = sources::languageOf,
            enrich = { sources.enrichMetadata(it) }
        ) { id, page ->
            val genreHint = when (page) {
                0 -> topGenres.getOrNull(0)
                1 -> topGenres.getOrNull(1)
                else -> null
            }
            catalogPage(id, page, mirrors[id].orEmpty(), forceRefresh, genreHint)
        }
        val first = pager.start(
            loadShelves = { publish -> loadHome(priority, forceRefresh, taste, mirrors, publish) },
            onPartial = onPartial
        )
        pager to first
    }

    private suspend fun catalogPage(
        id: String,
        page: Int,
        mirror: String,
        force: Boolean,
        preferredGenre: String? = null
    ): List<Manga> {
        val key = "rec4:catalog:$id:$mirror:${preferredGenre.orEmpty()}"
        val saved = if (page == 0) dao.feed(key) else null
        val cached = saved?.let { runCatching { json.decodeFromString<List<Manga>>(it.payload) }.getOrNull() }
        if (!force && !cached.isNullOrEmpty() && !saved.expired(SHORT_TTL_MS)) return cached
        val fresh = try {
            withTimeoutOrNull(CATALOG_PAGE_TIMEOUT_MS) { sources.recommendations(id, page, preferredGenre) }
                ?: throw IOException("Источник не ответил вовремя")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return cached?.takeIf { it.isNotEmpty() } ?: throw e
        }
        if (page == 0 && fresh.isNotEmpty()) {
            val payload = json.encodeToString(fresh)
            // A few parsers return their entire catalogue in one call. Keep Room rows small.
            if (payload.length < 400_000) dao.cache(Feed(key, payload))
        }
        return fresh
    }

    suspend fun loadHome(
        priority: List<String>,
        forceRefresh: Boolean = false,
        profile: TasteProfile? = null,
        mirrors: Map<String, String> = emptyMap(),
        onPartial: ((HomeFeed) -> Unit)? = null
    ): HomeFeed = withContext(Dispatchers.IO) {
        val taste = profile ?: buildTasteProfile(dao.all().first())
        val latestSources = priority.distinct().filter { it.isNotBlank() && it != "local" }
            .take(2).ifEmpty { listOf("remanga") }

        val top2 = taste.topGenres.take(2)
        val forYouKey = if (top2.isNotEmpty()) "rec2:for-you:${top2.joinToString(",")}" else "rec2:for-you:cold"
        val similarSeed = taste.seedManga
        val similarKey = similarSeed?.let { "rec2:similar:${it.key}" }

        val stateLock = Mutex()
        var heroList: List<Manga> = emptyList()
        var forYouList: List<Manga> = emptyList()
        var similarList: List<Manga> = emptyList()
        var gemsList: List<Manga> = emptyList()
        val latest = mutableMapOf<String, List<Manga>>()
        val errors = linkedMapOf<String, String>()
        var verificationUrl: String? = null

        fun assemble(): HomeFeed {
            val heroIds = heroList.take(6).mapTo(hashSetOf()) { dedupId(it) }
            val shelves = buildList {
                val cleanForYou = filterOwned(forYouList, taste).take(16)
                if (cleanForYou.isNotEmpty()) {
                    if (top2.isNotEmpty()) {
                        add(
                            RecommendationShelf(
                                id = "for-you",
                                title = "Для тебя по полке",
                                subtitle = top2.joinToString(" · "),
                                items = cleanForYou,
                                seeAllFilter = SearchFilter(genres = top2.toSet(), sort = CatalogSort.RATING)
                            )
                        )
                    } else {
                        add(
                            RecommendationShelf(
                                id = "for-you",
                                title = if (cleanForYou.all { (it.rating ?: 0.0) >= 8.5 }) "Выбор редакции · 8.5+" else "Сейчас читают",
                                items = cleanForYou,
                                seeAllFilter = SearchFilter(sort = CatalogSort.RATING)
                            )
                        )
                    }
                }
                if (similarSeed != null) {
                    val cleanSimilar = filterOwned(similarList, taste).take(14)
                    if (cleanSimilar.isNotEmpty()) {
                        add(
                            RecommendationShelf(
                                id = "similar",
                                title = "Похоже на ${similarSeed.displayTitle()}",
                                subtitle = "По твоей истории чтения",
                                items = cleanSimilar
                            )
                        )
                    }
                }
                val cleanGems = filterOwned(gemsList, taste)
                    .filterNot { dedupId(it) in heroIds }
                    .take(16)
                if (cleanGems.isNotEmpty()) {
                    add(
                        RecommendationShelf(
                            id = "gems",
                            title = "Скрытые жемчужины",
                            subtitle = "Высокий рейтинг без мейнстрима",
                            items = cleanGems,
                            seeAllFilter = SearchFilter(sort = CatalogSort.RATING)
                        )
                    )
                }
                val buckets = latestSources.mapNotNull { latest[it] }
                val cleanLatest = mergeMultilingual(
                    buildList {
                        for (i in 0 until (buckets.maxOfOrNull { it.size } ?: 0)) {
                            for (bucket in buckets) bucket.getOrNull(i)?.let(::add)
                        }
                    },
                    sources::languageOf
                ).take(18)
                if (cleanLatest.isNotEmpty()) {
                    val ids = cleanLatest.map { it.sourceId }.distinct()
                    add(
                        RecommendationShelf(
                            id = "latest",
                            title = "Свежие релизы",
                            subtitle = ids.joinToString(" · ", transform = ::sourceLabel),
                            items = cleanLatest,
                            seeAllFilter = SearchFilter(sort = CatalogSort.UPDATED, sourceId = ids.singleOrNull())
                        )
                    )
                }
            }
            return HomeFeed(
                hero = heroList.take(8),
                shelves = shelves,
                errors = errors.toMap(),
                verificationUrl = verificationUrl
            )
        }

        suspend fun emit() {
            stateLock.withLock { onPartial?.invoke(assemble()) }
        }

        suspend fun loadSlot(
            slot: String,
            cacheKey: String,
            ttlMs: Long,
            timeoutMs: Long = 8_000L,
            assign: (List<Manga>) -> Unit,
            fetch: suspend () -> List<Manga>
        ) {
            try {
                val cachedFeed = runCatching { dao.feed(cacheKey) }.getOrNull()
                if (cachedFeed != null) {
                    val decoded = runCatching { json.decodeFromString<List<Manga>>(cachedFeed.payload) }.getOrNull()
                    if (!decoded.isNullOrEmpty()) {
                        stateLock.withLock { assign(decoded) }
                        emit()
                        if (!forceRefresh && !cachedFeed.expired(ttlMs)) return
                    }
                }
                val rawFresh = withTimeoutOrNull(timeoutMs) { fetch() }
                    ?: throw IOException("Источник не ответил вовремя")
                val fresh = sources.enrichMetadata(mergeMultilingual(rawFresh, sources::languageOf))
                if (fresh.isNotEmpty()) {
                    runCatching { dao.cache(Feed(cacheKey, json.encodeToString(fresh))) }
                    stateLock.withLock {
                        assign(fresh)
                        errors.remove(slot)
                    }
                    emit()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: VerificationRequired) {
                stateLock.withLock {
                    if (verificationUrl == null) verificationUrl = e.url
                    errors[slot] = e.message ?: "Нужна проверка источника"
                }
                emit()
            } catch (e: Exception) {
                stateLock.withLock {
                    errors[slot] = e.message ?: "Нет сети"
                }
                emit()
            }
        }

        coroutineScope {
            val heroJob = async {
                loadSlot(
                    slot = "hero",
                    cacheKey = "rec2:hero",
                    ttlMs = SHORT_TTL_MS,
                    timeoutMs = FALLBACK_CHAIN_TIMEOUT_MS,
                    assign = { heroList = it }
                ) { sources.trending() }
            }
            val forYouJob = async {
                loadSlot(
                    slot = "for-you",
                    cacheKey = forYouKey,
                    ttlMs = LONG_TTL_MS,
                    timeoutMs = FALLBACK_CHAIN_TIMEOUT_MS,
                    assign = { forYouList = it }
                ) { fetchForYou(top2, priority) }
            }
            val similarJob: Deferred<Unit>? = if (similarSeed != null && similarKey != null) {
                async {
                    loadSlot(
                        slot = "similar",
                        cacheKey = similarKey,
                        ttlMs = LONG_TTL_MS,
                        assign = { similarList = it }
                    ) { sources.relatedManga(similarSeed) }
                }
            } else null
            val gemsJob = async {
                loadSlot(
                    slot = "gems",
                    cacheKey = "rec2:gems",
                    ttlMs = LONG_TTL_MS,
                    timeoutMs = FALLBACK_CHAIN_TIMEOUT_MS,
                    assign = { gemsList = it }
                ) { fetchHiddenGems(priority) }
            }
            val latestJobs = latestSources.map { id ->
                async {
                    loadSlot(
                        slot = "latest:$id",
                        cacheKey = "rec2:latest:$id:${mirrors[id].orEmpty()}",
                        ttlMs = SHORT_TTL_MS,
                        assign = { latest[id] = it }
                    ) { sources.source(id).getLatest() }
                }
            }

            heroJob.await()
            forYouJob.await()
            similarJob?.await()
            gemsJob.await()
            latestJobs.forEach { it.await() }
        }

        stateLock.withLock { assemble() }
    }

    private suspend fun fetchForYou(topGenres: List<String>, priority: List<String>): List<Manga> {
        val filter = SearchFilter(genres = topGenres.toSet(), sort = CatalogSort.RATING)
        val al = safeFetch {
            sources.aniListBrowse(
                filter = filter,
                perPage = 24,
                minScore = if (topGenres.isEmpty()) 84 else 72
            )
        }
        if (al.isNotEmpty()) return al

        val dex = safeFetch { sources.source("mangadex").browse(filter, page = 0) }
        if (dex.isNotEmpty()) return dex

        val primary = priority.firstOrNull { it != "mangadex" && it != "local" } ?: "remanga"
        val fallback = safeFetch { sources.source(primary).browse(filter, page = 0) }
        if (fallback.isNotEmpty()) return fallback

        return safeFetch { sources.fallbackRanking(trending = true) }
    }

    private suspend fun fetchHiddenGems(priority: List<String>): List<Manga> {
        val al = safeFetch {
            sources.aniListBrowse(
                filter = SearchFilter(sort = CatalogSort.RATING),
                perPage = 24,
                minScore = 78,
                maxPopularity = 80_000
            )
        }
        if (al.isNotEmpty()) return al

        val dex = safeFetch {
            sources.source("mangadex").browse(SearchFilter(sort = CatalogSort.RATING), page = 1)
        }
        if (dex.isNotEmpty()) return dex

        val fallback = safeFetch { sources.popular() }
        if (fallback.isNotEmpty()) {
            return fallback.sortedByDescending { it.rating ?: 0.0 }
        }
        val primary = priority.firstOrNull { it != "local" } ?: "remanga"
        return safeFetch { sources.source(primary).getTrending() }
    }

    private suspend fun safeFetch(block: suspend () -> List<Manga>): List<Manga> = try {
        withTimeoutOrNull(FALLBACK_STEP_TIMEOUT_MS) { block() }.orEmpty()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        emptyList()
    }

    private fun sourceLabel(id: String): String = when (id) {
        "mangadex" -> "MangaDex"
        "remanga" -> "ReManga"
        "anilist" -> "AniList"
        "shikimori" -> "Shikimori"
        else -> sources.descriptors.firstOrNull { it.id == id }?.name ?: id
    }

    private fun dedupId(manga: Manga): String =
        manga.anilistId?.let { "al-$it" } ?: normalizeTitle(manga.title).ifEmpty { manga.key }

    companion object {
        internal const val SHORT_TTL_MS = 30 * 60_000L
        internal const val LONG_TTL_MS = 6 * 60 * 60_000L
        private const val CATALOG_PAGE_TIMEOUT_MS = 5_000L
        private const val FALLBACK_STEP_TIMEOUT_MS = 4_500L
        private const val FALLBACK_CHAIN_TIMEOUT_MS = 16_000L

        internal fun normalizeTitle(text: String): String =
            Normalizer.normalize(text, Normalizer.Form.NFKC).lowercase().filter(Char::isLetterOrDigit)
    }
}
