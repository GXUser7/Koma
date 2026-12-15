package app.koma.reader.sources

import app.koma.reader.core.Manga
import app.koma.reader.core.canonicalGenreOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.util.ArrayDeque

/** One title may arrive with a local id, tracker ids, or just a translated name. */
internal class TitleIndex(profile: TasteProfile) {
    private val keys = profile.ownedKeys.toMutableSet()
    private val anilist = profile.ownedAnilistIds.toMutableSet()
    private val mal = profile.ownedMalIds.toMutableSet()
    private val names = profile.ownedTitles.toMutableSet()

    fun add(item: Manga): Boolean {
        if (item.key in keys || item.anilistId in anilist || item.malId in mal) return false
        val titles = (listOf(item.title) + item.aliases).map(RecommendationEngine::normalizeTitle)
            .filter(String::isNotEmpty)
        if (titles.any { it in names }) return false
        keys += item.key
        item.anilistId?.let { anilist += it }
        item.malId?.let { mal += it }
        names.addAll(titles)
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
    private val fetch: suspend (String, Int) -> List<Manga>
) {
    private class Catalog(val id: String) {
        val queue = ArrayDeque<Manga>()
        var page = 0
        var lastKeys: Set<String> = emptySet()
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

    private suspend fun fill(onUpdate: (Catalog) -> Unit = {}) = coroutineScope {
        val gate = Semaphore(5)
        for (catalog in catalogs.filter { it.needsPage }) launch {
            gate.withPermit {
                try {
                    val page = fetch(catalog.id, catalog.page)
                    val keys = page.mapTo(hashSetOf()) { it.key }
                    if (keys.isEmpty() || catalog.lastKeys.containsAll(keys)) {
                        catalog.exhausted = true
                    } else {
                        val fresh = page.asSequence()
                            .filter { it.title.isNotBlank() && it.cover.startsWith("https://") && it.key !in catalog.lastKeys }
                            .distinctBy { it.key }
                            .toList()
                        catalog.queue.addAll(if (taste.genreWeights.isEmpty()) fresh else fresh.sortedByDescending(::preference))
                        catalog.lastKeys = keys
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
    }

    private fun take(count: Int, ready: Set<Catalog>? = null): List<Manga> = buildList {
        var emptyTurns = 0
        while (size < count && emptyTurns < catalogs.size) {
            val catalog = catalogs[cursor]
            cursor = (cursor + 1) % catalogs.size
            val item = if (ready == null || catalog in ready) catalog.queue.pollFirst() else null
            if (item == null) {
                emptyTurns++
            } else {
                emptyTurns = 0
                if (seen.add(item)) add(item)
            }
        }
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
                val hero = top.hero.ifEmpty { ready.firstOrNull()?.queue?.take(8).orEmpty() }
                if (hero.isNotEmpty() || top.shelves.isNotEmpty()) onPartial(top.copy(hero = hero))
                return
            }
            val hero = top.hero.filter(seen::add).ifEmpty { take(8, ready) }
            val shelves = top.shelves.mapNotNull { shelf ->
                val items = shelf.items.filter(seen::add)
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
            fill { catalog ->
                synchronized(lock) {
                    ready += catalog
                    publish()
                }
            }
        }
        publish(final = true)
        append(take(BATCH - feed.recommendations.size))
    }

    suspend fun next(retry: Boolean = false): HomeFeed = withContext(Dispatchers.IO) {
        if (retry) catalogs.forEach { it.failure = null }
        // A whole page can already be on the shelf. Bound the automatic search for unseen titles.
        repeat(3) {
            fill()
            val fresh = take(BATCH)
            if (fresh.isNotEmpty() || catalogs.none { it.needsPage }) return@withContext append(fresh)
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
    }
}
