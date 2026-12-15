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
}
