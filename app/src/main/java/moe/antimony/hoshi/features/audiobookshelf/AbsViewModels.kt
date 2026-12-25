package moe.antimony.hoshi.features.audiobookshelf

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import moe.antimony.hoshi.R
import moe.antimony.hoshi.epub.BookRepository
import moe.antimony.hoshi.epub.SasayakiMatchData
import moe.antimony.hoshi.features.bookshelf.BookshelfRepository
import moe.antimony.hoshi.features.sync.SyncStorage
import moe.antimony.hoshi.ui.UiText
import moe.antimony.hoshi.ui.withErrorDetails

@HiltViewModel
internal class AbsAccountViewModel @Inject constructor(
    private val auth: AbsAuthRepository,
    private val details: AbsItemDetailsStore,
) : ViewModel() {
    val session: StateFlow<AbsSession> = auth.session
    private val _connecting = MutableStateFlow(false)
    val connecting: StateFlow<Boolean> = _connecting.asStateFlow()
    private val _error = MutableStateFlow<UiText?>(null)
    val error: StateFlow<UiText?> = _error.asStateFlow()

    fun refresh() {
        viewModelScope.launch { auth.refreshInfo() }
    }

    fun connect(server: String, username: String, password: String, onConnected: () -> Unit) {
        if (_connecting.value) return
        _connecting.value = true
        _error.value = null
        viewModelScope.launch {
            try {
                auth.connect(server, username.trim(), password)
                details.clear()
                onConnected()
            } catch (error: AbsException) {
                _error.value = error.absMessage()
            } finally {
                _connecting.value = false
            }
        }
    }

    fun signOut() {
        details.clear()
        viewModelScope.launch {
            try {
                auth.signOut()
            } catch (error: AbsException) {
                _error.value = error.absMessage()
            }
        }
    }
}

internal enum class AbsTab { Library, Series }

internal data class AbsBrowserPreferences(
    val libraryId: String? = null,
    val tab: AbsTab = AbsTab.Library,
    val itemSort: AbsSortState<AbsItemSort> = AbsSortState(AbsItemSort.Title),
    val seriesSort: AbsSortState<AbsSeriesSort> = AbsSortState(AbsSeriesSort.Name),
)

/** The browser's last view. Filters hold ids of one library and aren't kept. */
@Singleton
internal class AbsBrowserPreferencesStore internal constructor(private val data: DataStore<Preferences>) {
    @Inject constructor(@ApplicationContext context: Context) : this(
        PreferenceDataStoreFactory.create(ReplaceFileCorruptionHandler { emptyPreferences() }) { context.noBackupFilesDir.resolve("audiobookshelf_browser.preferences_pb") },
    )

    suspend fun read(): AbsBrowserPreferences {
        val saved = try {
            data.data.first()
        } catch (_: IOException) {
            emptyPreferences()
        }
        fun <S : AbsSort> sort(entries: List<S>, key: Preferences.Key<String>, descending: Preferences.Key<Boolean>, default: S) =
            entries.firstOrNull { it.key == saved[key] }?.let { AbsSortState(it, saved[descending] ?: it.startsDescending) }
                ?: AbsSortState(default)
        return AbsBrowserPreferences(
            libraryId = saved[Library],
            tab = AbsTab.entries.firstOrNull { it.name == saved[Tab] } ?: AbsTab.Library,
            itemSort = sort(AbsItemSort.entries, ItemSort, ItemDescending, AbsItemSort.Title),
            seriesSort = sort(AbsSeriesSort.entries, SeriesSort, SeriesDescending, AbsSeriesSort.Name),
        )
    }

    suspend fun save(value: AbsBrowserPreferences) {
        try {
            data.edit {
                if (value.libraryId != null) it[Library] = value.libraryId
                it[Tab] = value.tab.name
                it[ItemSort] = value.itemSort.sort.key
                it[ItemDescending] = value.itemSort.descending
                it[SeriesSort] = value.seriesSort.sort.key
                it[SeriesDescending] = value.seriesSort.descending
            }
        } catch (_: IOException) {
            // The browser only opens with its previous view next time.
        }
    }

    private companion object {
        val Library = stringPreferencesKey("library")
        val Tab = stringPreferencesKey("tab")
        val ItemSort = stringPreferencesKey("item_sort")
        val ItemDescending = booleanPreferencesKey("item_descending")
        val SeriesSort = stringPreferencesKey("series_sort")
        val SeriesDescending = booleanPreferencesKey("series_descending")
    }
}

/** What every item grid shows besides the items: local copies, running downloads and lazy badges. */
internal class AbsShelfState @Inject constructor(
    private val books: AbsBooks,
    private val sync: SyncStorage,
    private val details: AbsItemDetailsStore,
    val downloads: AbsDownloadManager,
    val covers: AbsCovers,
) {
    val badges: StateFlow<Map<String, AbsItemBadges>> = details.badges
    /** Item id to book folder. */
    val linked: Flow<Map<String, File>> = sync.bookshelfChanged.map { books.index() }.distinctUntilChanged()

    fun requestBadges(items: List<AbsItem>) = details.request(items.map(AbsItem::id))
}

internal data class AbsBrowserState(
    val libraries: List<AbsLibrary>? = null,
    val librariesError: UiText? = null,
    val epubOnly: Boolean = true,
    val view: AbsBrowserPreferences = AbsBrowserPreferences(),
    val itemFilter: AbsFilter? = null,
    val seriesFilter: AbsFilter? = null,
    val filterData: AbsFilterData? = null,
    val filterError: UiText? = null,
    val refreshing: Boolean = false,
) {
    val library: AbsLibrary? get() = libraries?.firstOrNull { it.id == view.libraryId }
    val filter: AbsFilter? get() = if (view.tab == AbsTab.Library) itemFilter else seriesFilter
    val filterGroups: List<AbsFilterGroup>
        get() = if (view.tab == AbsTab.Library) AbsFilterGroup.entries else AbsFilterGroup.ForSeries
}

@HiltViewModel
internal class AbsBrowserViewModel @Inject constructor(
    private val auth: AbsAuthRepository,
    private val details: AbsItemDetailsStore,
    private val preferences: AbsBrowserPreferencesStore,
    val shelf: AbsShelfState,
) : ViewModel() {
    val session: StateFlow<AbsSession> = auth.session
    private val _state = MutableStateFlow(AbsBrowserState())
    val state: StateFlow<AbsBrowserState> = _state.asStateFlow()
    val linked = shelf.linked.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    private val itemList = AbsPagedList(viewModelScope, AbsItem::id, shelf::requestBadges)
    private val seriesList = AbsPagedList(viewModelScope, AbsSeries::id)
    val items: StateFlow<AbsListState<AbsItem>> = itemList.state
    val series: StateFlow<AbsListState<AbsSeries>> = seriesList.state

    /** What each list was last loaded for. A tab loads when it is first shown. */
    private var itemsKey: Any? = null
    private var seriesKey: Any? = null
    private var filterJob: Job? = null

    init {
        viewModelScope.launch {
            val saved = preferences.read()
            _state.update { it.copy(view = saved) }
            auth.session.map { it.signedIn }.distinctUntilChanged().collect { signedIn ->
                if (signedIn) loadLibraries() else _state.update { AbsBrowserState(view = it.view) }
            }
        }
    }

    fun retryLibraries() {
        viewModelScope.launch { loadLibraries() }
    }

    fun selectLibrary(id: String) {
        if (id == _state.value.view.libraryId) return
        details.clear()
        filterJob?.cancel()
        _state.update { it.copy(itemFilter = null, seriesFilter = null, filterData = null, filterError = null) }
        changeView { it.copy(libraryId = id) }
    }

    fun selectTab(tab: AbsTab) = changeView { it.copy(tab = tab) }
    fun selectSort(sort: AbsItemSort) = changeView { it.copy(itemSort = it.itemSort.picked(sort)) }
    fun selectSort(sort: AbsSeriesSort) = changeView { it.copy(seriesSort = it.seriesSort.picked(sort)) }

    fun setEpubOnly(value: Boolean) {
        _state.update { it.copy(epubOnly = value) }
        loadCurrent()
    }

    fun setFilter(filter: AbsFilter?) {
        _state.update { if (it.view.tab == AbsTab.Library) it.copy(itemFilter = filter) else it.copy(seriesFilter = filter) }
        loadCurrent()
    }

    fun loadFilterData() {
        val library = _state.value.view.libraryId ?: return
        if (_state.value.filterData != null || filterJob?.isActive == true) return
        _state.update { it.copy(filterError = null) }
        filterJob = viewModelScope.launch {
            try {
                val data = auth.client().filterData(library)
                _state.update { it.copy(filterData = data) }
            } catch (error: AbsException) {
                _state.update { it.copy(filterError = error.absMessage()) }
            }
        }
    }

    fun loadMore() = if (_state.value.view.tab == AbsTab.Library) itemList.loadMore() else seriesList.loadMore()
    fun retry() = if (_state.value.view.tab == AbsTab.Library) itemList.retry() else seriesList.retry()

    /** Keeps the grid until its first page is back. */
    fun refresh() {
        if (_state.value.refreshing) return
        details.clear()
        filterJob?.cancel()
        _state.update { it.copy(refreshing = true, filterData = null, filterError = null) }
        itemsKey = null
        seriesKey = null
        viewModelScope.launch {
            if (_state.value.libraries == null) loadLibraries() else loadCurrent(clear = false)
            val tab = _state.value.view.tab
            if (tab == AbsTab.Library) items.first { !it.loading } else series.first { !it.loading }
            _state.update { it.copy(refreshing = false) }
        }
    }

    private fun changeView(change: (AbsBrowserPreferences) -> AbsBrowserPreferences) {
        _state.update { it.copy(view = change(it.view)) }
        viewModelScope.launch { preferences.save(_state.value.view) }
        loadCurrent()
    }

    private suspend fun loadLibraries() {
        _state.update { it.copy(librariesError = null) }
        try {
            val libraries = auth.client().libraries().filter(AbsLibrary::isBookLibrary)
            _state.update { state ->
                val id = libraries.firstOrNull { it.id == state.view.libraryId }?.id ?: libraries.firstOrNull()?.id
                state.copy(libraries = libraries, view = state.view.copy(libraryId = id))
            }
            itemsKey = null
            seriesKey = null
            loadCurrent()
        } catch (error: AbsException) {
            _state.update { it.copy(librariesError = error.absMessage()) }
        }
    }

    private fun loadCurrent(clear: Boolean = true) {
        val state = _state.value
        val library = state.library?.id ?: return
        val epubOnly = state.epubOnly
        when (state.view.tab) {
            AbsTab.Library -> {
                val sort = state.view.itemSort
                // The server takes one filter; next to another one the EPUB check is all ours.
                val filter = state.itemFilter ?: AbsFilter.HasEbook.takeIf { epubOnly }
                val key = listOf(library, epubOnly, sort, state.itemFilter)
                if (key == itemsKey) return
                itemsKey = key
                itemList.load(clear, if (epubOnly) AbsItem::hasEpub else null) { page ->
                    auth.client().items(library, page, sort.sort, sort.descending, filter)
                }
            }
            AbsTab.Series -> {
                val sort = state.view.seriesSort
                val filter = state.seriesFilter
                val key = listOf(library, epubOnly, sort, filter)
                if (key == seriesKey) return
                seriesKey = key
                val keep: ((AbsSeries) -> Boolean)? = if (epubOnly) { series -> series.books.any(AbsItem::hasEpub) } else null
                seriesList.load(clear, keep) { page ->
                    auth.client().series(library, page, sort.sort, sort.descending, filter)
                }
            }
        }
    }
}

/** The books of one series in reading order. */
@HiltViewModel
internal class AbsSeriesViewModel @Inject constructor(
    private val auth: AbsAuthRepository,
    val shelf: AbsShelfState,
) : ViewModel() {
    val linked = shelf.linked.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())
    private val list = AbsPagedList(viewModelScope, AbsItem::id, shelf::requestBadges)
    val items: StateFlow<AbsListState<AbsItem>> = list.state
    private var opened = false

    fun open(libraryId: String, seriesId: String, epubOnly: Boolean) {
        if (opened) return
        opened = true
        list.load(clear = true, if (epubOnly) AbsItem::hasEpub else null) { page ->
            auth.client().seriesItems(libraryId, seriesId, page)
        }
    }

    fun loadMore() = list.loadMore()
    fun retry() = list.retry()
}

internal data class AbsItemState(
    val item: AbsItemDetail? = null,
    val local: AbsLocalBook? = null,
    val error: UiText? = null,
    val loading: Boolean = false,
    val openError: UiText? = null,
) {
    val eligibility: AbsEligibility? = item?.let { AbsEligibility.of(it, local?.title) }
    val action: AbsItemAction? get() = eligibility?.action(local)
}

@HiltViewModel
internal class AbsItemViewModel @Inject constructor(
    private val auth: AbsAuthRepository,
    private val details: AbsItemDetailsStore,
    private val books: AbsBooks,
    private val bookRepository: BookRepository,
    private val bookshelf: BookshelfRepository,
    private val shelf: AbsShelfState,
) : ViewModel() {
    val session: StateFlow<AbsSession> = auth.session
    val downloads: AbsDownloadManager = shelf.downloads
    val covers: AbsCovers = shelf.covers
    private val _state = MutableStateFlow(AbsItemState())
    val state: StateFlow<AbsItemState> = _state.asStateFlow()
    private val itemId = CompletableDeferred<String>()
    private var opening = false

    init {
        viewModelScope.launch {
            val id = itemId.await()
            launch {
                shelf.linked.collect { reloadLocal(it[id]) }
            }
            // Audio and a match change the book without changing the library.
            downloads.jobs.map { it[id]?.finished }.filterNotNull().distinctUntilChanged().collect {
                reloadLocal(books.index()[id])
            }
        }
    }

    fun open(id: String) {
        if (itemId.complete(id)) reload()
    }

    fun reload() {
        if (_state.value.loading) return
        _state.update { it.copy(loading = true, error = null) }
        viewModelScope.launch {
            val id = itemId.await()
            downloads.clearNotice(id)
            try {
                val item = auth.client().item(id)
                details.record(item)
                val local = books.index()[id]?.let { books.local(it) }
                _state.update { it.copy(item = item, local = local) }
            } catch (error: AbsException) {
                _state.update { it.copy(error = error.absMessage()) }
            } finally {
                _state.update { it.copy(loading = false) }
            }
        }
    }

    fun run(action: AbsItemAction, openReader: (String) -> Unit) {
        val state = _state.value
        when (action) {
            AbsItemAction.Download, AbsItemAction.GetMissing -> state.item?.let { downloads.start(action, it) }
            AbsItemAction.Open -> state.local?.bookId?.let { openBook(it, openReader) }
        }
    }

    private fun openBook(bookId: String, openReader: (String) -> Unit) {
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

    /** The reader may have added or removed audio or a match meanwhile. */
    fun refreshLocal() {
        val id = _state.value.item?.id ?: return
        viewModelScope.launch { reloadLocal(books.index()[id]) }
    }

    private suspend fun reloadLocal(root: File?) {
        val local = root?.let { books.local(it) }
        _state.update { it.copy(local = local) }
    }
}

internal data class AbsUploadState(
    val check: AbsUploadCheck? = null,
    val checking: Boolean = false,
    val uploading: Boolean = false,
    /** Asks before a file on the server is replaced. */
    val confirmReplace: String? = null,
    val result: UiText? = null,
    val error: UiText? = null,
)

/** Uploads a book's current match from Sasayaki's Resources tab. */
@HiltViewModel
internal class AbsUploadViewModel @Inject constructor(private val uploader: AbsSrtUploader) : ViewModel() {
    private val _state = MutableStateFlow(AbsUploadState())
    val state: StateFlow<AbsUploadState> = _state.asStateFlow()
    private var job: Job? = null

    fun check(root: File) {
        if (job?.isActive == true) return
        job = viewModelScope.launch { runCheck(root) }
    }

    fun upload(root: File, match: SasayakiMatchData) {
        if (job?.isActive == true) return
        _state.update { it.copy(result = null, error = null) }
        job = viewModelScope.launch {
            if (_state.value.check?.failed != false) runCheck(root)
            val check = _state.value.check
            when {
                check == null || !check.allowed || check.failed -> Unit
                check.replaces != null -> _state.update { it.copy(confirmReplace = check.replaces) }
                else -> send(root, match)
            }
        }
    }

    fun answerReplace(replace: Boolean, root: File, match: SasayakiMatchData) {
        _state.update { it.copy(confirmReplace = null) }
        if (replace && job?.isActive != true) job = viewModelScope.launch { send(root, match) }
    }

    private suspend fun runCheck(root: File) {
        _state.update { it.copy(checking = true) }
        try {
            val check = uploader.check(root)
            _state.update { it.copy(check = check) }
        } finally {
            _state.update { it.copy(checking = false) }
        }
    }

    private suspend fun send(root: File, match: SasayakiMatchData) {
        _state.update { it.copy(uploading = true) }
        try {
            val result = uploader.upload(root, match)
            _state.update { it.copy(result = result) }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            _state.update { it.copy(error = error.absMessage()) }
        } finally {
            _state.update { it.copy(uploading = false) }
        }
        runCheck(root)
    }
}
