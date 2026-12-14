package app.koma.reader.sources

import app.koma.reader.core.CatalogSort
import app.koma.reader.core.Manga
import app.koma.reader.core.RecommendationShelf
import app.koma.reader.core.SearchFilter
import app.koma.reader.core.canonicalGenreOrNull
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
import java.text.Normalizer

data class HomeFeed(
    val hero: List<Manga> = emptyList(),
    val shelves: List<RecommendationShelf> = emptyList(),
    val errors: Map<String, String> = emptyMap(),
    val verificationUrl: String? = null
)

data class TasteProfile(
    val topGenres: List<String>,
    val genreWeights: Map<String, Double>,
    val seedManga: Manga?,
    val ownedKeys: Set<String>,
    val ownedAnilistIds: Set<Int>,
    val ownedTitles: Set<String>
)

/**
 * Local-first personalized recommendation & cover-first Home feed builder.
 * Uses Room reading history + library genres for taste modeling, AniList GraphQL
 * as primary discovery source with automatic MangaDex / ReManga fallback, and
 * Room `feeds` table caching (30m TTL for hero/latest, 6h TTL for personalized/gems).
 */
class RecommendationEngine(
    private val sources: Sources,
    private val dao: KomaDao
) {
    private val json = Json { ignoreUnknownKeys = true }

    fun buildTasteProfile(items: List<LibraryItem>): TasteProfile {
        val ownedKeys = linkedSetOf<String>()
        val ownedAnilist = linkedSetOf<Int>()
        val ownedTitles = linkedSetOf<String>()

        for (item in items) {
            if (item.inLibrary || item.lastRead > 0L) {
                ownedKeys += item.key
                item.manga.anilistId?.let { ownedAnilist += it }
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
            ownedTitles = ownedTitles
        )
    }

    fun filterOwned(items: List<Manga>, profile: TasteProfile): List<Manga> =
        items.filterNot { manga ->
            manga.key in profile.ownedKeys ||
                (manga.anilistId != null && manga.anilistId in profile.ownedAnilistIds) ||
                normalizeTitle(manga.title).let { it.isNotEmpty() && it in profile.ownedTitles }
        }.distinctBy { it.anilistId?.let { id -> "al-$id" } ?: normalizeTitle(it.title).ifEmpty { it.key } }

    suspend fun loadHome(
        priority: List<String>,
        forceRefresh: Boolean = false,
        onPartial: ((HomeFeed) -> Unit)? = null
    ): HomeFeed = withContext(Dispatchers.IO) {
        val libraryItems = runCatching { dao.all().first() }.getOrDefault(emptyList())
        val taste = buildTasteProfile(libraryItems)
        val primary = priority.firstOrNull { it.isNotBlank() && it != "local" } ?: "remanga"

        val top2 = taste.topGenres.take(2)
        val forYouKey = if (top2.isNotEmpty()) "rec:for-you:${top2.joinToString(",")}" else "rec:for-you:cold"
        val similarSeed = taste.seedManga
        val similarKey = similarSeed?.let { "rec:similar:${it.key}" }
        val latestKey = "rec:latest:$primary"

        val stateLock = Mutex()
        var heroList: List<Manga> = emptyList()
        var forYouList: List<Manga> = emptyList()
        var similarList: List<Manga> = emptyList()
        var gemsList: List<Manga> = emptyList()
        var latestList: List<Manga> = emptyList()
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
                                title = "Выбор редакции · 8.5+",
                                subtitle = "Классика с высоким рейтингом",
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
                                title = "Похоже на ${similarSeed.title}",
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
                val cleanLatest = latestList.distinctBy(::dedupId).take(18)
                if (cleanLatest.isNotEmpty()) {
                    add(
                        RecommendationShelf(
                            id = "latest",
                            title = "Свежие релизы",
                            subtitle = sourceLabel(primary),
                            items = cleanLatest,
                            seeAllFilter = SearchFilter(sort = CatalogSort.UPDATED, sourceId = primary)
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
            val snap = stateLock.withLock { assemble() }
            onPartial?.invoke(snap)
        }

        suspend fun loadSlot(
            slot: String,
            cacheKey: String,
            ttlMs: Long,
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
                val fresh = fetch().distinctBy(::dedupId)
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
                    cacheKey = "rec:hero",
                    ttlMs = SHORT_TTL_MS,
                    assign = { heroList = it }
                ) { sources.trending() }
            }
            val forYouJob = async {
                loadSlot(
                    slot = "for-you",
                    cacheKey = forYouKey,
                    ttlMs = LONG_TTL_MS,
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
                    cacheKey = "rec:gems",
                    ttlMs = LONG_TTL_MS,
                    assign = { gemsList = it }
                ) { fetchHiddenGems(priority) }
            }
            val latestJob = async {
                loadSlot(
                    slot = "latest",
                    cacheKey = latestKey,
                    ttlMs = SHORT_TTL_MS,
                    assign = { latestList = it }
                ) { sources.source(primary).getLatest() }
            }

            heroJob.await()
            forYouJob.await()
            similarJob?.await()
            gemsJob.await()
            latestJob.await()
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
        withTimeoutOrNull(6_500) { block() }.orEmpty()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        emptyList()
    }

    private fun sourceLabel(id: String): String = when (id) {
        "mangadex" -> "MangaDex"
        "remanga" -> "ReManga"
        "anilist" -> "AniList"
        else -> sources.descriptors.firstOrNull { it.id == id }?.name ?: id
    }

    private fun dedupId(manga: Manga): String =
        manga.anilistId?.let { "al-$it" } ?: normalizeTitle(manga.title).ifEmpty { manga.key }

    companion object {
        internal const val SHORT_TTL_MS = 30 * 60_000L
        internal const val LONG_TTL_MS = 6 * 60 * 60_000L

        internal fun normalizeTitle(text: String): String =
            Normalizer.normalize(text, Normalizer.Form.NFKC).lowercase().filter(Char::isLetterOrDigit)
    }
}
