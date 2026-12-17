package app.koma.reader.sources

import app.koma.reader.core.Manga
import app.koma.reader.core.bayesianRating
import app.koma.reader.core.canonicalGenreOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.ArrayDeque

/** One title may arrive with a local id, tracker ids, or just a translated name. */
internal class TitleIndex(profile: TasteProfile) {
    private val ownedKeys = profile.ownedKeys
    private val ownedAnilist = profile.ownedAnilistIds
    private val ownedMal = profile.ownedMalIds
    private val ownedTitles = profile.ownedTitles

    private val shownKeys = hashSetOf<String>()
    private val shownAnilist = hashSetOf<Int>()
    private val shownMal = hashSetOf<Int>()
    private val shownTitles = hashSetOf<String>()

    fun add(item: Manga): Boolean = record(item, allowOwned = false)

    /** Keeps shelf items visible in Hero and Latest while preventing duplicates in later sections. */
    fun addShowcase(item: Manga): Boolean = record(item, allowOwned = true)

    private fun record(item: Manga, allowOwned: Boolean): Boolean {
        if (item.key in shownKeys ||
            (item.anilistId != null && item.anilistId in shownAnilist) ||
            (item.malId != null && item.malId in shownMal)
        ) return false
        if (!allowOwned && (
            item.key in ownedKeys ||
            (item.anilistId != null && item.anilistId in ownedAnilist) ||
            (item.malId != null && item.malId in ownedMal)
        )) return false
        val titles = (listOf(item.title) + item.aliases).map(RecommendationEngine::normalizeTitle)
            .filter(String::isNotEmpty)
        if (titles.any { it in shownTitles }) return false
        if (!allowOwned && titles.any { it in ownedTitles }) return false
        shownKeys += item.key
        item.anilistId?.let { shownAnilist += it }
        item.malId?.let { shownMal += it }
        shownTitles.addAll(titles)
        return true
    }
}

/**
 * One session per home refresh. Each catalogue has its own cursor, including the
 * ones that return a single enormous list. Deal cards in rounds to keep them mixed.
 */
internal class HomePager(
    ids: List<String>,
    private val taste: TasteProfile,
    private val sourceLanguage: (String) -> String? = { null },
    private val enrich: suspend (List<Manga>) -> List<Manga> = { it },
    private val fetch: suspend (String, Int) -> List<Manga>
) {
    private class Catalog(val id: String) {
        val queue = ArrayDeque<Manga>()
        var page = 0
        val seenKeys = hashSetOf<String>()
        var exhausted = false
        var failure: Exception? = null
        val needsPage get() = queue.isEmpty() && !exhausted && failure == null
    }

    private val catalogs = ids.distinct().map(::Catalog)
    private val seen = TitleIndex(taste)
    private var feed = HomeFeed()
    private var cursor = 0

    private fun preference(manga: Manga): Double =
        manga.genres.mapNotNull(::canonicalGenreOrNull).distinct().sumOf { taste.genreWeights[it] ?: 0.0 }

    private suspend fun fill(
        targetQueued: Int = Int.MAX_VALUE,
        maxWaves: Int = Int.MAX_VALUE,
        onUpdate: (Catalog) -> Unit = {}
    ) {
        val attempted = hashSetOf<Catalog>()
        var waves = 0
        while (waves < maxWaves) {
            val wave = catalogs.filter { it.needsPage && it !in attempted }.take(WAVE_SIZE)
            if (wave.isEmpty()) break
            attempted.addAll(wave)
            waves++
            coroutineScope {
                for (catalog in wave) launch {
                    try {
                        val page = fetch(catalog.id, catalog.page)
                        val keys = page.mapTo(hashSetOf()) { it.key }
                        if (keys.isEmpty() || catalog.seenKeys.containsAll(keys)) {
                            catalog.exhausted = true
                        } else {
                            val fresh = page.asSequence()
                                .filter {
                                    it.title.isNotBlank() &&
                                        it.cover.startsWith("https://") &&
                                        it.key !in catalog.seenKeys
                                }
                                .distinctBy { it.key }
                                .toList()
                            val ranked = if (taste.genreWeights.isEmpty()) fresh else fresh.sortedByDescending(::preference)
                            val (clean, junk) = ranked.partition { !isLowVoteInflated(it) }
                            catalog.queue.addAll(if (junk.isEmpty()) ranked else clean + junk)
                            catalog.seenKeys.addAll(keys)
                            catalog.page++
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        catalog.failure = e
                    }
                    if (catalog.queue.isNotEmpty()) onUpdate(catalog)
                }
            }
            if (catalogs.sumOf { it.queue.size } >= targetQueued) break
        }
    }

    private fun take(count: Int, ready: Set<Catalog>? = null): List<Manga> {
        val batch = mutableListOf<Manga>()
        var emptyTurns = 0
        while (batch.size < count && emptyTurns < catalogs.size) {
            val catalog = catalogs[cursor]
            cursor = (cursor + 1) % catalogs.size
            val item = if (ready == null || catalog in ready) catalog.queue.pollFirst() else null
            if (item == null) {
                emptyTurns++
            } else {
                emptyTurns = 0
                if (seen.add(item)) {
                    batch.add(item)
                } else {
                    // Merge alternate-language edition into an already-picked card in this batch.
                    val idx = batch.indexOfFirst { sameTitleCandidate(it, item) }
                    if (idx >= 0) {
                        batch[idx] = mergeMangaPair(batch[idx], item, sourceLanguage)
                    }
                }
            }
        }
        return mergeMultilingual(batch, sourceLanguage)
    }

    private fun sameTitleCandidate(a: Manga, b: Manga): Boolean {
        if (a.anilistId != null && a.anilistId == b.anilistId) return true
        if (a.malId != null && a.malId == b.malId) return true
        val aNames = (listOf(a.title) + a.aliases).map(RecommendationEngine::normalizeTitle).filter { it.length >= 2 }.toSet()
        if (aNames.isEmpty()) return false
        return (listOf(b.title) + b.aliases).any { RecommendationEngine.normalizeTitle(it) in aNames }
    }

    suspend fun start(
        loadShelves: suspend ((HomeFeed) -> Unit) -> HomeFeed,
        onPartial: (HomeFeed) -> Unit
    ): HomeFeed = withContext(Dispatchers.IO) {
        // Commit the first rows as soon as the shelves and a few catalogues are ready.
        // Late providers join the next round without moving cards already on screen.
        val lock = Any()
        val ready = mutableSetOf<Catalog>()
        var top = HomeFeed()
        var shelvesReady = false
        var committed = false
        fun publish(final: Boolean = false) {
            if (committed) return
            if (!final && (!shelvesReady || ready.size < 4)) {
                if (top.hero.isNotEmpty() || top.shelves.isNotEmpty()) onPartial(top)
                return
            }
            val hero = mergeMultilingual(top.hero, sourceLanguage).filter(seen::addShowcase).ifEmpty { take(8, ready) }
            val shelves = top.shelves.mapNotNull { shelf ->
                val mergedShelf = mergeMultilingual(shelf.items, sourceLanguage)
                val items = if (shelf.id == "latest") {
                    mergedShelf.filter(seen::addShowcase)
                } else {
                    mergedShelf.filter(seen::add)
                }
                if (items.isEmpty()) null else shelf.copy(items = items)
            }
            val early = if (final) emptyList() else take(12, ready)
            feed = top.copy(hero = hero, shelves = shelves, recommendations = early)
            committed = true
            if (!final) onPartial(feed)
        }
        coroutineScope {
            launch {
                val loaded = loadShelves { partial ->
                    synchronized(lock) {
                        top = partial
                        publish()
                    }
                }
                synchronized(lock) {
                    top = loaded
                    shelvesReady = true
                    publish()
                }
            }
            fill(targetQueued = START_QUEUE_TARGET) { catalog ->
                synchronized(lock) {
                    ready += catalog
                    publish()
                }
            }
        }
        publish(final = true)
        val initialRecs = feed.recommendations + take(BATCH - feed.recommendations.size)
        val enrichedRecs = if (initialRecs.isEmpty()) initialRecs else enrich(initialRecs)
        val curatedRecs = rankAndFilterRecommendations(enrichedRecs, taste)
        feed = feed.copy(recommendations = emptyList())
        append(curatedRecs)
    }

    suspend fun next(retry: Boolean = false): HomeFeed = withContext(Dispatchers.IO) {
        if (retry) catalogs.forEach { it.failure = null }
        // A whole page can already be on the shelf. Bound the automatic search for unseen titles.
        repeat(3) {
            fill(targetQueued = BATCH * 2, maxWaves = 1)
            val fresh = take(BATCH)
            if (fresh.isNotEmpty() || catalogs.none { it.needsPage }) {
                val enriched = if (fresh.isEmpty()) fresh else enrich(fresh)
                val curated = rankAndFilterRecommendations(enriched, taste)
                return@withContext append(curated)
            }
        }
        append(emptyList(), paused = true)
    }

    private fun append(fresh: List<Manga>, paused: Boolean = false): HomeFeed {
        val failures = catalogs.mapNotNull { it.failure }
        val more = !paused && catalogs.any { !it.exhausted && it.failure == null }
        feed = feed.copy(
            recommendations = feed.recommendations + fresh,
            hasMore = more,
            canRetry = !more && (paused || failures.isNotEmpty()),
            verificationUrl = feed.verificationUrl ?: failures.filterIsInstance<VerificationRequired>().firstOrNull()?.url
        )
        return feed
    }

    private companion object {
        const val BATCH = 32
        const val WAVE_SIZE = 8
        const val START_QUEUE_TARGET = BATCH + 16
    }
}

private val HARD_NSFW_TAGS = setOf(
    "adult", "hentai", "erotica", "smut", "18+", "хентай", "эротика", "для взрослых"
)

private val SOFT_NICHE_TAGS = setOf(
    "ecchi", "этти", "yaoi", "яой", "boys' love", "boys love", "shounen ai", "сёнен-ай", "сёнэн-ай"
)

internal fun isUnsolicitedJunk(manga: Manga, taste: TasteProfile): Boolean {
    val loweredGenres = manga.genres.map { it.trim().lowercase() }
    if (loweredGenres.any { it in HARD_NSFW_TAGS }) return true
    if (loweredGenres.any { it in SOFT_NICHE_TAGS }) {
        val matchesTaste = manga.genres.mapNotNull(::canonicalGenreOrNull)
            .any { (taste.genreWeights[it] ?: 0.0) > 0.0 }
        if (!matchesTaste) return true
    }
    val r = manga.rating
    if (r != null && r < 6.2 && (manga.ratingVotes == null || manga.ratingVotes >= 20)) {
        return true
    }
    return false
}

internal fun recommendationQualityScore(manga: Manga, taste: TasteProfile): Double {
    val genreWeight = manga.genres.mapNotNull(::canonicalGenreOrNull).distinct()
        .sumOf { taste.genreWeights[it] ?: 0.0 }
    val tasteBonus = (genreWeight * 0.35).coerceAtMost(3.2)
    val baseQuality = when {
        manga.rating == null -> 6.3
        isLowVoteInflated(manga) -> 5.4
        else -> bayesianRating(manga.rating, manga.ratingVotes, priorVotes = 30, priorMean = 7.0)
    }
    val popBonus = when {
        (manga.ratingVotes ?: 0) >= 50_000 -> 0.55
        (manga.ratingVotes ?: 0) >= 10_000 -> 0.35
        (manga.ratingVotes ?: 0) >= 1_000 -> 0.15
        else -> 0.0
    }
    return baseQuality + tasteBonus + popBonus
}

/**
 * Clean unsolicited 18+/low-rated junk from a Home recommendation batch and order by
 * combined shelf-taste + Bayesian quality while keeping source diversity (<= 2 consecutive per source).
 */
internal fun rankAndFilterRecommendations(items: List<Manga>, taste: TasteProfile): List<Manga> {
    if (items.isEmpty()) return items
    val filtered = items.filterNot { isUnsolicitedJunk(it, taste) }
    val working = if (filtered.isNotEmpty()) filtered else items
    val hasSignals = working.any { it.rating != null || it.genres.isNotEmpty() }
    if (!hasSignals || working.size <= 1) return working

    val pool = working.sortedByDescending { recommendationQualityScore(it, taste) }.toMutableList()
    val result = ArrayList<Manga>(pool.size)
    while (pool.isNotEmpty()) {
        val last1 = result.lastOrNull()?.sourceId
        val last2 = if (result.size >= 2) result[result.size - 2].sourceId else null
        val blockedSource = if (last1 != null && last1 == last2) last1 else null
        val pickIdx = if (blockedSource != null) {
            pool.indexOfFirst { it.sourceId != blockedSource }.takeIf { it >= 0 } ?: 0
        } else {
            0
        }
        result.add(pool.removeAt(pickIdx))
    }
    return result
}
