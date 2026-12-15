package app.koma.reader.ui

import app.koma.reader.core.Manga
import app.koma.reader.core.SearchFilter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class SearchRequest(
    val filter: SearchFilter,
    val priority: List<String>,
    val mirrors: Map<String, String>
)

internal data class SearchResults(
    val request: SearchRequest? = null,
    val items: List<Manga> = emptyList(),
    val page: Int = -1,
    val loading: Boolean = true,
    val hasMore: Boolean = false,
    val error: Exception? = null
)

/** One session per search destination. Only the filter and grid position go into saved state. */
internal class SearchSession(
    private val scope: CoroutineScope,
    private val browse: suspend (SearchFilter, List<String>, Int, ((List<Manga>) -> Unit)?) -> List<Manga>
) {
    private val current = MutableStateFlow(SearchResults())
    val results = current.asStateFlow()
    private var job: Job? = null

    fun search(request: SearchRequest, force: Boolean = false) {
        val previous = current.value.request
        if (request == previous && !force) return
        job?.cancel()
        current.value = SearchResults(request)
        val typing = !force && request.filter.query.isNotBlank() && previous != null &&
            previous.copy(filter = previous.filter.copy(query = request.filter.query)) == request
        load(request, page = 0, debounce = typing)
    }

    fun more(request: SearchRequest) {
        val state = current.value
        if (state.request != request || state.loading || !state.hasMore || state.error != null) return
        load(request, state.page + 1)
    }

    fun retry(error: Exception) {
        val state = current.value
        if (state.error === error && state.request != null) load(state.request, state.page + 1)
    }

    private fun load(request: SearchRequest, page: Int, debounce: Boolean = false) {
        val previous = current.value
        current.value = previous.copy(loading = true, error = null)
        job = scope.launch {
            if (debounce) delay(320)
            val onPartial: ((List<Manga>) -> Unit)? = if (page > 0) null else { partial ->
                // Providers publish from different IO threads. Serialize updates with the final result.
                launch {
                    val state = current.value
                    if (state.loading && state.page < 0 && partial.size >= state.items.size) {
                        current.value = state.copy(items = partial)
                    }
                }
            }
            try {
                val fetched = withContext(Dispatchers.IO) {
                    browse(request.filter, request.priority, page, onPartial)
                }
                ensureActive()
                val merged = if (page == 0) fetched else (previous.items + fetched).distinctBy(Manga::key)
                current.value = SearchResults(
                    request, merged, page, loading = false,
                    hasMore = if (page == 0) fetched.size >= 12 else merged.size > previous.items.size
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ensureActive()
                current.value = previous.copy(loading = false, error = e)
            }
        }
    }
}
