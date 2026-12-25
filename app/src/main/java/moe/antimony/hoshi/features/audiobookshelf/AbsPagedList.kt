package moe.antimony.hoshi.features.audiobookshelf

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import moe.antimony.hoshi.ui.UiText

internal data class AbsListState<T>(
    val items: List<T> = emptyList(),
    val loading: Boolean = false,
    /** False until something shows or the end is reached, so filtered-out pages don't flash "empty". */
    val loaded: Boolean = false,
    val hasMore: Boolean = true,
    val error: UiText? = null,
)

/**
 * A paged server list. The server can't filter by ebook format, so with [keep] one load goes on until
 * enough new items show, up to a few extra pages. The end comes from the server's total against what
 * it sent, never from the number shown. Confined to [scope]'s single thread.
 */
internal class AbsPagedList<T : Any>(
    private val scope: CoroutineScope,
    private val id: (T) -> String,
    private val onNewItems: (List<T>) -> Unit = {},
) {
    private val _state = MutableStateFlow(AbsListState<T>())
    val state: StateFlow<AbsListState<T>> = _state.asStateFlow()

    private var fetch: (suspend (page: Int) -> AbsPage<T>)? = null
    private var keep: ((T) -> Boolean)? = null
    private var fetched = 0L
    private var nextPage = 0
    private var job: Job? = null

    /** Starts over. The old items stay until the first page arrives unless [clear] is set. */
    fun load(clear: Boolean, keep: ((T) -> Boolean)? = null, fetch: suspend (page: Int) -> AbsPage<T>) {
        job?.cancel()
        job = null
        this.fetch = fetch
        this.keep = keep
        fetched = 0
        nextPage = 0
        _state.value = if (clear) AbsListState() else _state.value.copy(loading = false, hasMore = true, error = null)
        loadMore()
    }

    fun retry() {
        _state.value = _state.value.copy(error = null)
        loadMore()
    }

    /** Call while the end of the list is on screen. */
    fun loadMore() {
        val fetch = fetch ?: return
        val state = _state.value
        if (job?.isActive == true || !state.hasMore || state.error != null) return
        _state.value = state.copy(loading = true)
        job = scope.launch {
            try {
                var pages = 0
                var added = 0
                do {
                    val page = nextPage
                    val result = fetch(page)
                    val old = if (page == 0) emptyList() else _state.value.items
                    val known = old.mapTo(HashSet(), id)
                    val new = result.results.filter { keep?.invoke(it) != false && known.add(id(it)) }
                    fetched += result.fetched
                    nextPage = page + 1
                    pages += 1
                    added += new.size
                    val items = old + new
                    // An empty page is the end, whatever the total says.
                    val hasMore = result.fetched > 0 && (result.total == null || fetched < result.total)
                    _state.value = AbsListState(
                        items = items,
                        loading = true,
                        loaded = items.isNotEmpty() || !hasMore,
                        hasMore = hasMore,
                    )
                    onNewItems(new)
                } while (keep != null && hasMore && added < MinNewItems && pages <= MaxExtraPages)
                _state.value = _state.value.copy(loading = false)
            } catch (error: AbsException) {
                _state.value = _state.value.copy(loading = false, error = error.absMessage())
            }
        }
    }

    private companion object {
        const val MinNewItems = 20
        const val MaxExtraPages = 5
    }
}
