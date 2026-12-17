package app.koma.reader.sources

import app.koma.reader.core.Manga
import app.koma.reader.core.RecommendationShelf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

class HomePagerTest {
    private val taste = TasteProfile(
        listOf("Экшен"), mapOf("Экшен" to 4.0), null,
        setOf("a:owned"), setOf(5), setOf("прочитано"), setOf(9)
    )

    private fun book(id: String, source: String = "a") =
        Manga(id, source, "$source $id", cover = "https://img/$id.jpg")

    private val top = HomeFeed(hero = listOf(book("hero")))

    @Test fun mixesUnevenCataloguesWithoutLosingTheTailOrRestartingRepeatedPages() = runBlocking {
        val calls = ConcurrentHashMap<String, MutableList<Int>>()
        val pager = HomePager(listOf("a", "b", "c", "a"), taste) { source, page ->
            calls.getOrPut(source) { mutableListOf() } += page
            when (source) {
                "a" -> if (page == 0) List(85) { book("$it") } else emptyList()
                "b" -> listOf(book("1", source), book("2", source))
                else -> if (page < 5) List(4) { book("${page * 3 + it}", source) } else emptyList()
            }
        }
        var state = pager.start({ top }) {}
        assertEquals(listOf("a", "b", "c"), state.recommendations.take(3).map { it.sourceId })
        var turns = 0
        while (state.hasMore && turns++ < 20) {
            val before = state.recommendations
            state = pager.next()
            assertEquals(before, state.recommendations.take(before.size))
        }
        assertFalse(state.hasMore)
        assertFalse(state.canRetry)
        assertEquals(85 + 2 + 16, state.recommendations.distinctBy { it.key }.size)
        assertEquals(103, state.recommendations.size)
        assertEquals(listOf(0, 1), calls["a"])
        assertEquals(listOf(0, 1), calls["b"])
        assertEquals((0..5).toList(), calls["c"])
    }

    @Test fun filtersOwnedIdsAndAliasesAndRanksMatchingGenresInsideEachSource() = runBlocking {
        val shelf = book("shelf").copy(aliases = listOf("На полке"))
        val top = top.copy(shelves = listOf(RecommendationShelf("one", "Полка", items = listOf(shelf, book("hero")))))
        val items = listOf(
            book("owned"), book("mal").copy(malId = 9), book("ani").copy(anilistId = 5),
            book("other").copy(aliases = listOf("Прочитано!")),
            book("translated").copy(title = "На Полке"), book("hero"),
            book("no-cover").copy(cover = ""), book("general"),
            book("match").copy(genres = listOf("Action"), malId = 6), book("dup").copy(malId = 6)
        )
        val pager = HomePager(listOf("a"), taste) { _, _ -> items }
        val result = pager.start({ top }) {}
        assertEquals(listOf(shelf), result.shelves.single().items)
        assertEquals(listOf("match", "general"), result.recommendations.map { it.id })
    }

    @Test fun failureDoesNotBlockOthersAndRetryKeepsItsCursor() = runBlocking {
        var offline = true
        val pager = HomePager(listOf("a", "b"), taste) { id, page ->
            when {
                id == "a" && page == 1 && offline -> throw IOException("Offline")
                id == "a" && page == 1 -> listOf(book("later"))
                page == 0 -> listOf(book("first", id))
                else -> emptyList()
            }
        }
        val first = pager.start({ top }) {}
        assertEquals(2, first.recommendations.size)
        val stopped = pager.next()
        assertTrue(stopped.canRetry)
        assertFalse(stopped.hasMore)
        offline = false
        val resumed = pager.next(retry = true)
        assertEquals(first.recommendations + book("later"), resumed.recommendations)
        assertFalse(pager.next().hasMore)
    }

    @Test fun slowCatalogueJoinsAfterFirstRowsWithoutReorderingThem() = runBlocking {
        val release = CompletableDeferred<Unit>()
        val firstRows = CompletableDeferred<List<Manga>>()
        val pager = HomePager(listOf("a", "b", "c", "d", "slow"), taste) { id, _ ->
            if (id == "slow") release.await()
            List(20) { book("$it", id) }
        }
        val loading = async {
            pager.start({ top }) { if (it.recommendations.isNotEmpty()) firstRows.complete(it.recommendations) }
        }
        val initial = withTimeout(3_000) { firstRows.await() }
        release.complete(Unit)
        val all = loading.await().recommendations
        assertEquals(initial, all.take(initial.size))
        assertTrue(all.any { it.sourceId == "slow" })
    }

    @Test fun duplicateOrFilteredPagesDoNotTriggerInfiniteAutomaticLoads() = runBlocking {
        var requests = 0
        val pager = HomePager(listOf("a"), taste) { _, page ->
            requests++
            listOf(book("$page").copy(title = "Прочитано"))
        }
        pager.start({ top }) {}
        val result = pager.next()
        assertFalse(result.hasMore)
        assertTrue(result.canRetry)
        assertEquals(4, requests)
    }

    @Test fun heroAndLatestKeepOwnedShelfItemsWhileDeduplicatingRecommendations() = runBlocking {
        val ownedHero = book("owned")
        val ownedLatest = book("mal-owned").copy(malId = 9)
        val curated = HomeFeed(
            hero = listOf(ownedHero, book("hero2")),
            shelves = listOf(
                RecommendationShelf("latest", "Свежие релизы", items = listOf(ownedLatest, ownedHero)),
                RecommendationShelf("for-you", "Для тебя", items = listOf(ownedHero, book("fresh")))
            )
        )
        val pager = HomePager(listOf("a"), taste) { _, page ->
            if (page == 0) listOf(ownedHero, ownedLatest, book("fresh"), book("rec")) else emptyList()
        }
        val result = pager.start({ curated }) {}
        assertEquals(listOf("owned", "hero2"), result.hero.map { it.id })
        assertEquals(listOf("mal-owned"), result.shelves.first { it.id == "latest" }.items.map { it.id })
        assertEquals(listOf("fresh"), result.shelves.first { it.id == "for-you" }.items.map { it.id })
        assertEquals(listOf("rec"), result.recommendations.map { it.id })
    }

    @Test fun startStopsAfterFirstWaveOnceQueueHasEnoughItems() = runBlocking {
        val touched = ConcurrentHashMap.newKeySet<String>()
        val ids = (1..16).map { "src-$it" }
        val pager = HomePager(ids, taste) { id, _ ->
            touched.add(id)
            List(10) { book("$it", id) }
        }
        val first = pager.start({ top }) {}
        assertEquals(32, first.recommendations.size)
        assertEquals(8, touched.size)
        assertTrue(first.hasMore)
    }

    @Test fun detectsPaginationLoopWhenLaterPageRepeatsPageZero() = runBlocking {
        val pager = HomePager(listOf("a"), taste) { _, page ->
            when (page) {
                0 -> listOf(book("0"), book("1"))
                1 -> listOf(book("2"), book("3"))
                else -> listOf(book("0"), book("1"))
            }
        }
        var state = pager.start({ top }) {}
        state = pager.next()
        assertEquals(listOf("0", "1", "2", "3"), state.recommendations.map { it.id })
        state = pager.next()
        assertFalse(state.hasMore)
        assertFalse(state.canRetry)
    }

    @Test fun rankAndFilterRecommendationsRemovesNsfwJunkAndPrioritizesTasteAndQuality() {
        val actionTaste = taste.copy(
            topGenres = listOf("Экшен", "Приключения"),
            genreWeights = mapOf("Экшен" to 5.0, "Приключения" to 3.0)
        )
        val nsfw = book("nsfw", "desu").copy(rating = 9.1, genres = listOf("Adult", "Ecchi"))
        val lowVoteTen = book("junk10", "remanga").copy(rating = 10.0, ratingVotes = 2)
        val unrated = book("norate", "webtoons").copy(rating = null)
        val greatFit = book("hit", "mangabuff").copy(rating = 8.9, ratingVotes = 25000, genres = listOf("Action", "Adventure"))
        val goodOther = book("other", "mangadex").copy(rating = 8.4, ratingVotes = 15000, genres = listOf("Drama"))

        val curated = rankAndFilterRecommendations(
            listOf(nsfw, lowVoteTen, unrated, goodOther, greatFit),
            actionTaste
        )
        assertFalse("Adult/nsfw titles must be filtered out", curated.any { it.id == "nsfw" })
        assertEquals("hit", curated.first().id)
        assertTrue(curated.indexOfFirst { it.id == "other" } < curated.indexOfFirst { it.id == "norate" })
        assertTrue(curated.indexOfFirst { it.id == "other" } < curated.indexOfFirst { it.id == "junk10" })
    }
}
