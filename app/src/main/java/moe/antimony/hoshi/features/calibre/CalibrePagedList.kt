package moe.antimony.hoshi.features.calibre

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import moe.antimony.hoshi.ui.UiText

internal data class CalibreListState(
    val books: List<CalibreBook> = emptyList(),
    val loading: Boolean = false,
    /** False until the first answer. */
    val loaded: Boolean = false,
    val hasMore: Boolean = true,
    val total: Int? = null,
    val error: UiText? = null,
)

/**
 * A server list of ids that is filled with book details page by page. The end comes from the ids the
 * server sent, never from the books shown: some of those can be gone. Confined to [scope]'s thread.
 */
internal class CalibrePagedList(private val scope: CoroutineScope) {
    private val _state = MutableStateFlow(CalibreListState())
    val state: StateFlow<CalibreListState> = _state.asStateFlow()

    private var client: (suspend () -> CalibreClient)? = null
    private var fetch: (suspend CalibreClient.(offset: Int) -> CalibreIdPage)? = null
    private var offset = 0
    private var job: Job? = null

    /** Starts over. The old books stay until the first page arrives unless [clear] is set. */
    fun load(clear: Boolean, client: suspend () -> CalibreClient, fetch: suspend CalibreClient.(offset: Int) -> CalibreIdPage) {
        job?.cancel()
        job = null
        this.client = client
        this.fetch = fetch
        offset = 0
        _state.value = if (clear) CalibreListState() else _state.value.copy(loading = false, hasMore = true, error = null)
        loadMore()
    }

    fun reset() {
        job?.cancel()
        job = null
        fetch = null
        _state.value = CalibreListState()
    }

    fun retry() {
        _state.value = _state.value.copy(error = null)
        loadMore()
    }

    /** Call while the end of the list is on screen. */
    fun loadMore() {
        val client = client ?: return
        val fetch = fetch ?: return
        val state = _state.value
        if (job?.isActive == true || !state.hasMore || state.error != null) return
        _state.value = state.copy(loading = true)
        job = scope.launch {
            try {
                val connection = client()
                val page = connection.fetch(offset)
                val books = connection.books(page.ids)
                val old = if (offset == 0) emptyList() else _state.value.books
                offset += page.ids.size
                _state.value = CalibreListState(
                    // A book added meanwhile moves the later ones, so a page can repeat some.
                    books = (old + books).distinctBy { it.id },
                    loaded = true,
                    // An empty page is the end, whatever the total says.
                    hasMore = page.ids.isNotEmpty() && offset < page.total,
                    total = page.total,
                )
            } catch (error: CalibreException) {
                _state.value = _state.value.copy(loading = false, error = error.calibreMessage())
            }
        }
    }
}
