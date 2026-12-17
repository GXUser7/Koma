package app.koma.reader.ui

import androidx.compose.runtime.saveable.SaverScope
import app.koma.reader.core.CatalogSort
import app.koma.reader.core.Manga
import app.koma.reader.core.OriginType
import app.koma.reader.core.PublishStatus
import app.koma.reader.core.SearchFilter
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import java.io.IOException

class SearchSessionTest {
    private val request = SearchRequest(
        SearchFilter(
            query = "Ван Пис", genres = setOf("Экшен", "Комедия"), excludedGenres = setOf("Хоррор"),
            origins = setOf(OriginType.MANGA_JP), statuses = setOf(PublishStatus.ONGOING),
            sort = CatalogSort.RATING, sourceId = "remanga"
        ),
        listOf("remanga", "mangadex"), emptyMap()
    )
    private val titles = List(20) { Manga("$it", "remanga", "Title $it") }

    private suspend fun SearchSession.loaded() = withTimeout(5_000) { results.first { !it.loading } }

    @Test fun filterSaverRestoresEveryFacetAndQuery() {
        val scope = object : SaverScope {
            override fun canBeSaved(value: Any) = value is String
        }
        val saved = with(SearchFilterSaver) { scope.save(request.filter) }
        assertEquals(request.filter, SearchFilterSaver.restore(checkNotNull(saved)))
        val empty = SearchFilter()
        val savedEmpty = with(SearchFilterSaver) { scope.save(empty) }
        assertEquals(empty, SearchFilterSaver.restore(checkNotNull(savedEmpty)))
        assertNull(SearchFilterSaver.restore("invalid"))
    }

    @Test fun returningFromDetailsKeepsResultsAndContinuesAtNextPage() = runBlocking {
        val calls = mutableListOf<Int>()
        val session = SearchSession(this) { _, _, page, _ ->
            calls += page
            if (page == 0) titles.take(15) else titles.drop(13)
        }
        session.search(request)
        session.loaded()
        session.more(request)
        session.more(request)
        val shown = session.loaded()
        assertEquals(titles, shown.items)
        assertEquals(1, shown.page)
        session.search(request.copy(filter = request.filter.copy()))
        assertSame(shown, session.results.value)
        session.more(request)
        assertFalse(session.loaded().hasMore)
        assertEquals(listOf(0, 1, 2), calls)
    }

    @Test fun returningWhileProvidersAreLoadingKeepsPartialResultsAndInFlightRequest() = runBlocking {
        val finish = CompletableDeferred<Unit>()
        var calls = 0
        val session = SearchSession(this) { _, _, _, partial ->
            calls++
            partial?.invoke(titles.take(3))
            finish.await()
            titles
        }
        session.search(request)
        val partial = withTimeout(5_000) { session.results.first { it.items.isNotEmpty() } }
        session.search(request)
        assertSame(partial, session.results.value)
        finish.complete(Unit)
        assertEquals(titles, session.loaded().items)
        assertEquals(1, calls)
    }

    @Test fun changingSourceCancelsPageLoadAndRejectsOldPageTriggers() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val session = SearchSession(this) { filter, _, page, _ ->
            if (page > 0) {
                started.complete(Unit)
                kotlinx.coroutines.awaitCancellation()
            }
            if (filter.sourceId == "remanga") titles else titles.reversed()
        }
        session.search(request)
        session.loaded()
        session.more(request)
        withTimeout(5_000) { started.await() }
        val changed = request.copy(filter = request.filter.copy(sourceId = "mangadex"))
        session.search(changed)
        val result = session.loaded()
        assertEquals(titles.reversed(), result.items)
        assertEquals(0, result.page)
        session.more(request)
        assertSame(result, session.results.value)
    }

    @Test fun retryAfterPageErrorKeepsFirstPage() = runBlocking {
        val error = IOException("Offline")
        var fail = true
        val session = SearchSession(this) { _, _, page, _ ->
            if (page == 0) titles.take(15) else if (fail) throw error else titles.drop(15)
        }
        session.search(request)
        session.loaded()
        session.more(request)
        val failed = session.loaded()
        val reported = checkNotNull(failed.error)
        assertEquals(error.javaClass, reported.javaClass)
        assertEquals(error.message, reported.message)
        assertEquals(titles.take(15), failed.items)
        fail = false
        session.retry(reported)
        assertEquals(titles, session.loaded().items)
    }
}
