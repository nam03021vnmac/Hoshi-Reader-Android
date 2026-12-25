package moe.antimony.hoshi.features.calibre

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import moe.antimony.hoshi.R
import moe.antimony.hoshi.epub.BookRepository
import moe.antimony.hoshi.features.bookshelf.BookshelfRepository
import moe.antimony.hoshi.ui.UiText
import moe.antimony.hoshi.ui.withErrorDetails

internal data class CalibreAccountState(
    val connecting: Boolean = false,
    val error: UiText? = null,
    /** Several libraries to choose from. */
    val choice: CalibreProbe? = null,
    val checking: Boolean = false,
    /** The answer of the last check. */
    val bookCount: Int? = null,
    val checkError: UiText? = null,
)

@HiltViewModel
internal class CalibreAccountViewModel @Inject constructor(private val server: CalibreServer) : ViewModel() {
    val settings: StateFlow<CalibreSettings> = server.settings
    private val _state = MutableStateFlow(CalibreAccountState())
    val state: StateFlow<CalibreAccountState> = _state.asStateFlow()

    fun connect(address: String, username: String, password: String, onDone: () -> Unit) = connecting {
        val probe = server.probe(address, username, password)
        val only = probe.info.libraries.singleOrNull()
        if (only == null) _state.update { it.copy(choice = probe) } else server.connect(probe, only)
        onDone()
    }

    fun choose(library: CalibreLibrary?) {
        val probe = _state.value.choice ?: return
        _state.update { it.copy(choice = null) }
        if (library != null) connecting { server.connect(probe, library) }
    }

    fun check() {
        if (_state.value.checking) return
        _state.update { it.copy(checking = true, checkError = null) }
        viewModelScope.launch {
            try {
                val count = server.client().search("", CalibreSort.Title.key, descending = false, num = 0, offset = 0).total
                _state.update { it.copy(bookCount = count) }
            } catch (error: CalibreException) {
                _state.update { it.copy(bookCount = null, checkError = error.calibreMessage()) }
            } finally {
                _state.update { it.copy(checking = false) }
            }
        }
    }

    fun disconnect() {
        viewModelScope.launch {
            try {
                server.disconnect()
                _state.value = CalibreAccountState()
            } catch (error: CalibreException) {
                _state.update { it.copy(checkError = error.calibreMessage()) }
            }
        }
    }

    private fun connecting(action: suspend () -> Unit) {
        if (_state.value.connecting) return
        _state.update { it.copy(connecting = true, error = null) }
        viewModelScope.launch {
            try {
                action()
            } catch (error: CalibreException) {
                _state.update { it.copy(error = error.calibreMessage()) }
            } finally {
                _state.update { it.copy(connecting = false) }
            }
        }
    }
}

internal data class CalibreSeriesList(
    val items: List<CalibreCategoryItem>? = null,
    val error: UiText? = null,
)

/** Values of the tag and language filters. */
internal data class CalibreFilterValues(
    val tags: List<CalibreCategoryItem>? = null,
    val languages: List<CalibreCategoryItem>? = null,
    val error: UiText? = null,
)

@HiltViewModel
internal class CalibreBrowserViewModel @Inject constructor(
    private val server: CalibreServer,
    books: CalibreBooks,
    val downloads: CalibreDownloadManager,
    val covers: CalibreCovers,
    private val saved: SavedStateHandle,
) : ViewModel() {
    val settings: StateFlow<CalibreSettings> = server.settings
    val index = books.changes.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), CalibreLocalIndex())
    val query: StateFlow<String> = saved.getStateFlow(QueryKey, "")

    private val list = CalibrePagedList(viewModelScope)
    val books: StateFlow<CalibreListState> = list.state
    private val _series = MutableStateFlow(CalibreSeriesList())
    val series: StateFlow<CalibreSeriesList> = _series.asStateFlow()
    private val _filters = MutableStateFlow(CalibreFilterValues())
    val filters: StateFlow<CalibreFilterValues> = _filters.asStateFlow()
    private val _refreshing = MutableStateFlow(false)
    val refreshing: StateFlow<Boolean> = _refreshing.asStateFlow()

    /** What the books were last loaded for. A tab loads when it is first shown. */
    private var booksKey: Any? = null
    private var seriesJob: Job? = null
    private var filterJob: Job? = null

    init {
        viewModelScope.launch {
            settings.filter { it.loaded }.map { it.connection }.distinctUntilChanged().collect {
                seriesJob?.cancel()
                filterJob?.cancel()
                booksKey = null
                list.reset()
                _series.value = CalibreSeriesList()
                _filters.value = CalibreFilterValues()
                loadCurrent()
            }
        }
    }

    fun search(text: String) {
        saved[QueryKey] = text.trim()
        loadCurrent()
    }

    fun change(change: (CalibreBrowserSettings) -> CalibreBrowserSettings) {
        server.changeBrowser(change)
        viewModelScope.launch { server.saveView() }
        loadCurrent()
    }

    fun loadMore() = list.loadMore()
    fun retry() = list.retry()

    fun retrySeries() {
        _series.value = CalibreSeriesList()
        loadCurrent()
    }

    fun loadFilters() {
        val values = _filters.value
        if (filterJob?.isActive == true || values.tags != null && values.languages != null) return
        _filters.update { it.copy(error = null) }
        filterJob = viewModelScope.launch {
            try {
                val client = server.client()
                val tags = client.category(CalibreCategory.Tags)
                _filters.value = CalibreFilterValues(tags, client.category(CalibreCategory.Languages))
            } catch (error: CalibreException) {
                _filters.update { it.copy(error = error.calibreMessage()) }
            }
        }
    }

    /** Keeps what is shown until the new answer is back. */
    fun refresh() {
        if (_refreshing.value) return
        _refreshing.value = true
        _filters.value = CalibreFilterValues()
        viewModelScope.launch {
            if (settings.value.browser.tab == CalibreTab.Books) {
                booksKey = null
                loadCurrent(clear = false)
                books.first { !it.loading }
            } else {
                loadSeries()
                seriesJob?.join()
            }
            _refreshing.value = false
        }
    }

    fun download(book: CalibreBook) {
        val format = book.preferred ?: return
        downloads.enqueue(listOf(CalibreRequest(book, format)))
    }

    private fun loadCurrent(clear: Boolean = true) {
        val settings = settings.value
        val connection = settings.connection ?: return
        val browser = settings.browser
        if (browser.tab == CalibreTab.Series) {
            if (_series.value.items == null) loadSeries()
            return
        }
        val query = CalibreQuery.combine(query.value, browser.supportedOnly, browser.tag, browser.language)
        val key = listOf(connection, browser.sort, browser.descending, query)
        if (key == booksKey) return
        booksKey = key
        list.load(clear, server::client) { offset ->
            search(query, browser.sort.key, browser.descending, CalibreClient.PageSize, offset)
        }
    }

    private fun loadSeries() {
        if (seriesJob?.isActive == true) return
        _series.update { it.copy(error = null) }
        seriesJob = viewModelScope.launch {
            try {
                _series.value = CalibreSeriesList(server.client().category(CalibreCategory.Series))
            } catch (error: CalibreException) {
                _series.update { it.copy(error = error.calibreMessage()) }
            }
        }
    }

    private companion object {
        const val QueryKey = "query"
    }
}

/** What tapping the series' download button found. */
internal sealed interface CalibreSeriesPrompt {
    data class Confirm(val plan: CalibreSeriesPlan) : CalibreSeriesPrompt
    data class Nothing(val plan: CalibreSeriesPlan) : CalibreSeriesPrompt
    data class NoSpace(val needed: Long) : CalibreSeriesPrompt
}

/** All volumes of one series in reading order. */
@HiltViewModel
internal class CalibreSeriesViewModel @Inject constructor(
    private val server: CalibreServer,
    private val localBooks: CalibreBooks,
    val downloads: CalibreDownloadManager,
    val covers: CalibreCovers,
) : ViewModel() {
    val settings: StateFlow<CalibreSettings> = server.settings
    val index = localBooks.changes.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), CalibreLocalIndex())
    private val list = CalibrePagedList(viewModelScope)
    val books: StateFlow<CalibreListState> = list.state
    val plan: StateFlow<CalibreSeriesPlan> = combine(books, index, downloads.jobs) { state, index, jobs ->
        CalibreSeriesPlan.of(state.books, index, jobs)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), CalibreSeriesPlan())
    private val _prompt = MutableStateFlow<CalibreSeriesPrompt?>(null)
    val prompt: StateFlow<CalibreSeriesPrompt?> = _prompt.asStateFlow()
    private var name: String? = null

    init {
        // The totals and the download need every volume, not only the ones on screen.
        viewModelScope.launch {
            books.collect { if (it.loaded && it.hasMore && !it.loading && it.error == null) list.loadMore() }
        }
    }

    fun open(name: String, url: String?) {
        if (this.name != null) return
        this.name = name
        list.load(clear = true, server::client) { offset -> seriesIds(name, url, CalibreClient.PageSize, offset) }
    }

    fun retry() = list.retry()

    fun setAddToShelf(value: Boolean) {
        server.setAddToShelf(value)
        viewModelScope.launch { server.saveView() }
    }

    fun requestDownload() {
        viewModelScope.launch {
            val plan = CalibreSeriesPlan.of(books.value.books, localBooks.index(), downloads.jobs.value)
            val shortfall = downloads.spaceShortfall(plan.bytes)
            _prompt.value = when {
                plan.requests.isEmpty() -> CalibreSeriesPrompt.Nothing(plan)
                shortfall != null -> CalibreSeriesPrompt.NoSpace(shortfall)
                else -> CalibreSeriesPrompt.Confirm(plan)
            }
        }
    }

    fun answer(download: Boolean) {
        val prompt = _prompt.value
        _prompt.value = null
        if (!download || prompt !is CalibreSeriesPrompt.Confirm) return
        val shelf = name?.takeIf { settings.value.addToShelf }
        // The shelf ends up with the whole series.
        if (shelf != null && prompt.plan.present.isNotEmpty()) downloads.moveToShelf(prompt.plan.present, shelf)
        downloads.enqueue(prompt.plan.requests, shelf)
    }
}

internal data class CalibreBookState(
    val book: CalibreBook? = null,
    val loading: Boolean = false,
    val error: UiText? = null,
    val openError: UiText? = null,
)

@HiltViewModel
internal class CalibreBookViewModel @Inject constructor(
    private val server: CalibreServer,
    books: CalibreBooks,
    val downloads: CalibreDownloadManager,
    val covers: CalibreCovers,
    private val bookRepository: BookRepository,
    private val bookshelf: BookshelfRepository,
) : ViewModel() {
    val index = books.changes.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), CalibreLocalIndex())
    private val _state = MutableStateFlow(CalibreBookState())
    val state: StateFlow<CalibreBookState> = _state.asStateFlow()
    private var opening = false

    fun load(id: Int) {
        if (_state.value.loading || _state.value.book?.id == id) return
        _state.update { it.copy(loading = true, error = null) }
        viewModelScope.launch {
            try {
                val book = server.client().book(id)
                _state.update { it.copy(book = book) }
            } catch (error: CalibreException) {
                _state.update { it.copy(error = error.calibreMessage()) }
            } finally {
                _state.update { it.copy(loading = false) }
            }
        }
    }

    fun open(bookId: String, openReader: (String) -> Unit) {
        if (opening) return
        opening = true
        _state.update { it.copy(openError = null) }
        viewModelScope.launch {
            try {
                val entry = checkNotNull(bookRepository.loadBookEntry(bookId))
                openReader(bookshelf.openBook(entry).metadata.id)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                _state.update { it.copy(openError = UiText.Resource(R.string.bookshelf_open_failed).withErrorDetails(error)) }
            } finally {
                opening = false
            }
        }
    }
}

@HiltViewModel
internal class CalibreDownloadsViewModel @Inject constructor(val downloads: CalibreDownloadManager) : ViewModel()
