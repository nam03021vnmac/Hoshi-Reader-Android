package moe.antimony.hoshi.features.calibre

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.InputChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.io.File
import kotlinx.coroutines.flow.first
import moe.antimony.hoshi.R
import moe.antimony.hoshi.features.audiobookshelf.AbsCoverImage
import moe.antimony.hoshi.features.audiobookshelf.AbsLoadError
import moe.antimony.hoshi.features.audiobookshelf.Centered
import moe.antimony.hoshi.features.settings.SettingsActionRow
import moe.antimony.hoshi.features.settings.SettingsItem
import moe.antimony.hoshi.features.settings.SettingsPageMargin
import moe.antimony.hoshi.features.settings.SettingsPagePadding
import moe.antimony.hoshi.features.settings.StaticSettingsDetailScaffold
import moe.antimony.hoshi.ui.HoshiMenuChoice
import moe.antimony.hoshi.ui.HoshiModalBottomSheet
import moe.antimony.hoshi.ui.HoshiPageLoading
import moe.antimony.hoshi.ui.HoshiSearchInput
import moe.antimony.hoshi.ui.HoshiTabRow
import moe.antimony.hoshi.ui.HoshiVerticalMenu
import moe.antimony.hoshi.ui.asString
import moe.antimony.hoshi.ui.theme.hoshiSurfaces

private enum class FilterSheet { Tag, Language }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CalibreBrowserView(
    onClose: () -> Unit,
    onOpenBook: (CalibreBook) -> Unit,
    onOpenSeries: (CalibreCategoryItem) -> Unit,
    onOpenDownloads: () -> Unit,
    model: CalibreBrowserViewModel = hiltViewModel(),
) {
    val settings by model.settings.collectAsStateWithLifecycle()
    val jobs by model.downloads.jobs.collectAsStateWithLifecycle()
    val refreshing by model.refreshing.collectAsStateWithLifecycle()
    var sheet by rememberSaveable { mutableStateOf<FilterSheet?>(null) }
    var seriesSearch by rememberSaveable { mutableStateOf("") }
    StaticSettingsDetailScaffold(
        title = settings.connection?.library?.name ?: stringResource(R.string.calibre_title),
        onClose = onClose,
        actions = { DownloadsButton(jobs, onOpenDownloads) },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            when {
                !settings.loaded -> Centered { HoshiPageLoading() }
                settings.connection == null -> Column(
                    Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(SettingsPagePadding),
                ) { CalibreAccountSection() }
                else -> Column(Modifier.fillMaxSize()) {
                    val browser = settings.browser
                    Controls(browser, model, onSeriesSearch = { seriesSearch = it }) { sheet = it }
                    PullToRefreshBox(refreshing, model::refresh, Modifier.weight(1f)) {
                        when (browser.tab) {
                            CalibreTab.Books -> Books(browser, model, jobs, onOpenBook)
                            CalibreTab.Series -> Series(seriesSearch, model, onOpenSeries)
                        }
                    }
                }
            }
        }
    }
    sheet?.let { opened ->
        LaunchedEffect(Unit) { model.loadFilters() }
        ValueSheet(opened, settings.browser, model) { sheet = null }
    }
}

@Composable
private fun Controls(
    browser: CalibreBrowserSettings,
    model: CalibreBrowserViewModel,
    onSeriesSearch: (String) -> Unit,
    onFilter: (FilterSheet) -> Unit,
) = Column(Modifier.padding(horizontal = SettingsPageMargin)) {
    val focus = LocalFocusManager.current
    val query by model.query.collectAsStateWithLifecycle()
    val books = rememberTextFieldState(query)
    val series = rememberTextFieldState()
    HoshiTabRow(
        labels = listOf(stringResource(R.string.abs_tab_library), stringResource(R.string.bookshelf_section_series)),
        selectedIndex = browser.tab.ordinal,
        onSelected = { index -> model.change { it.copy(tab = CalibreTab.entries[index]) } },
    )
    if (browser.tab == CalibreTab.Series) {
        LaunchedEffect(series) { snapshotFlow { series.text.toString() }.collect(onSeriesSearch) }
        HoshiSearchInput(
            state = series,
            placeholder = stringResource(R.string.calibre_search_series),
            onSubmit = { focus.clearFocus() },
            onClear = { series.clearText() },
            modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
        )
        return@Column
    }
    HoshiSearchInput(
        state = books,
        placeholder = stringResource(R.string.calibre_search_books),
        onSubmit = {
            focus.clearFocus()
            model.search(books.text.toString())
        },
        onClear = {
            books.clearText()
            model.search("")
        },
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
    )
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SortMenu(browser) { sort -> model.change { it.picked(sort) } }
        FilterChip(
            selected = browser.supportedOnly,
            onClick = { model.change { it.copy(supportedOnly = !it.supportedOnly) } },
            label = { Text(stringResource(R.string.calibre_supported_only)) },
        )
        ValueChip(R.string.abs_filter_tag, browser.tag, { onFilter(FilterSheet.Tag) }) { model.change { it.copy(tag = null) } }
        ValueChip(R.string.settings_language, browser.language, { onFilter(FilterSheet.Language) }) { model.change { it.copy(language = null) } }
    }
}

@Composable
private fun ValueChip(label: Int, value: String?, onOpen: () -> Unit, onClear: () -> Unit) = if (value == null) {
    FilterChip(selected = false, onClick = onOpen, label = { Text(stringResource(label)) })
} else {
    InputChip(
        selected = true,
        onClick = onOpen,
        label = { Text(value, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        trailingIcon = {
            Icon(Icons.Rounded.Close, stringResource(R.string.abs_filter_clear), Modifier.size(18.dp).clickable(onClick = onClear))
        },
    )
}

@Composable
private fun SortMenu(browser: CalibreBrowserSettings, onSelect: (CalibreSort) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val direction = if (browser.descending) Icons.Rounded.ArrowDownward else Icons.Rounded.ArrowUpward
    Box {
        TextButton(onClick = { expanded = true }) {
            Text(stringResource(browser.sort.label))
            Icon(direction, null, Modifier.padding(start = 4.dp).size(18.dp))
        }
        HoshiVerticalMenu(expanded, { expanded = false }) {
            CalibreSort.entries.forEachIndexed { index, sort ->
                val selected = sort == browser.sort
                HoshiMenuChoice(
                    label = stringResource(sort.label),
                    selected = selected,
                    index = index,
                    count = CalibreSort.entries.size,
                    leadingIcon = if (selected) ({ Icon(direction, null) }) else null,
                ) {
                    expanded = false
                    onSelect(sort)
                }
            }
        }
    }
}

@Composable
private fun Books(
    browser: CalibreBrowserSettings,
    model: CalibreBrowserViewModel,
    jobs: Map<String, CalibreJob>,
    onOpen: (CalibreBook) -> Unit,
) {
    val list by model.books.collectAsStateWithLifecycle()
    val index by model.index.collectAsStateWithLifecycle()
    val query by model.query.collectAsStateWithLifecycle()
    val start = rememberDownloadStarter()
    // A new search, sort or filter starts at the top; coming back from a book doesn't.
    val grid = rememberSaveable(browser, query, saver = LazyGridState.Saver) { LazyGridState() }
    // Also runs when a page added nothing: the end is then still on screen and won't appear again.
    LaunchedEffect(grid, list) {
        if (list.loading || !list.hasMore || list.error != null || !list.loaded) return@LaunchedEffect
        snapshotFlow { grid.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0 }.first { it >= list.books.size - LoadAhead }
        model.loadMore()
    }
    val error = list.error
    when {
        list.books.isEmpty() && error != null -> AbsLoadError(error, model::retry)
        !list.loaded -> Centered { HoshiPageLoading() }
        list.books.isEmpty() && !list.hasMore -> CalibreMessage(
            stringResource(if (query.isEmpty() && !browser.supportedOnly && browser.tag == null && browser.language == null) R.string.abs_empty_library else R.string.calibre_empty_search),
        )
        else -> LazyVerticalGrid(
            columns = GridCells.Adaptive(140.dp),
            state = grid,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(SettingsPageMargin),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            items(list.books, key = { it.id }) { book ->
                CalibreBookCell(
                    book = book,
                    covers = model.covers,
                    downloaded = remember(index, book) { index.find(book) != null },
                    job = jobs[book.uuid],
                    onOpen = { onOpen(book) },
                    onDownload = { start { model.download(book) } },
                )
            }
            if (error != null) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(error.asString(), color = MaterialTheme.colorScheme.error)
                        TextButton(model::retry) { Text(stringResource(R.string.settings_retry)) }
                    }
                }
            } else if (list.loading) {
                item(span = { GridItemSpan(maxLineSpan) }) { Box(contentAlignment = Alignment.Center) { HoshiPageLoading() } }
            }
        }
    }
}

private const val LoadAhead = 8

@Composable
private fun Series(search: String, model: CalibreBrowserViewModel, onOpen: (CalibreCategoryItem) -> Unit) {
    val state by model.series.collectAsStateWithLifecycle()
    val items = state.items
    val error = state.error
    when {
        items == null && error != null -> AbsLoadError(error, model::retrySeries)
        items == null -> Centered { HoshiPageLoading() }
        items.isEmpty() -> CalibreMessage(stringResource(R.string.abs_empty_series))
        else -> {
            val shown = remember(items, search) { items.filter { it.name.contains(search.trim(), ignoreCase = true) } }
            if (shown.isEmpty()) return CalibreMessage(stringResource(R.string.calibre_empty_series_search))
            LazyVerticalGrid(
                columns = GridCells.Adaptive(140.dp),
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(SettingsPageMargin),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalArrangement = Arrangement.spacedBy(20.dp),
            ) {
                if (error != null) {
                    item(span = { GridItemSpan(maxLineSpan) }) { Text(error.asString(), color = MaterialTheme.colorScheme.error) }
                }
                items(shown, key = { it.name }) { series ->
                    val cover by produceState<File?>(null, series) { value = model.covers.file(series) }
                    Column(Modifier.clickable { onOpen(series) }) {
                        Box {
                            AbsCoverImage(cover, series.name)
                            CoverLabel(series.count.toString(), Modifier.align(Alignment.TopEnd))
                        }
                        Text(series.name, Modifier.padding(top = 6.dp), maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text(
                            pluralStringResource(R.plurals.abs_series_books, series.count, series.count),
                            style = MaterialTheme.typography.bodySmall,
                            color = hoshiSurfaces.muted,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ValueSheet(kind: FilterSheet, browser: CalibreBrowserSettings, model: CalibreBrowserViewModel, onDismiss: () -> Unit) {
    val values by model.filters.collectAsStateWithLifecycle()
    val (label, options, current) = when (kind) {
        FilterSheet.Tag -> Triple(R.string.abs_filter_tag, values.tags, browser.tag)
        FilterSheet.Language -> Triple(R.string.settings_language, values.languages, browser.language)
    }
    fun select(value: String?) {
        model.change { if (kind == FilterSheet.Tag) it.copy(tag = value) else it.copy(language = value) }
        onDismiss()
    }
    HoshiModalBottomSheet(onDismissRequest = onDismiss, fillHeight = true) {
        Text(stringResource(label), Modifier.padding(horizontal = 24.dp, vertical = 8.dp), style = MaterialTheme.typography.titleLarge)
        if (options == null) {
            Column(Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                val error = values.error
                if (error == null) {
                    HoshiPageLoading()
                } else {
                    Text(error.asString(), color = MaterialTheme.colorScheme.error)
                    TextButton(model::loadFilters) { Text(stringResource(R.string.settings_retry)) }
                }
            }
            return@HoshiModalBottomSheet
        }
        val focus = LocalFocusManager.current
        val query = rememberTextFieldState()
        if (options.size > SearchFrom) {
            HoshiSearchInput(
                state = query,
                placeholder = stringResource(label),
                onSubmit = { focus.clearFocus() },
                onClear = { query.clearText() },
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            )
        }
        val shown = options.filter { it.name.contains(query.text.trim(), ignoreCase = true) }
        LazyColumn(Modifier.fillMaxWidth()) {
            if (current != null) item { SettingsActionRow(stringResource(R.string.abs_filter_clear)) { select(null) } }
            if (shown.isEmpty()) item { Text(stringResource(R.string.abs_filter_no_values), Modifier.padding(24.dp)) }
            items(shown, key = { "value ${it.name}" }) { option ->
                SettingsItem(
                    headlineContent = { Text(option.name) },
                    onClick = { select(option.name) },
                    trailingContent = {
                        if (option.name == current) {
                            Icon(Icons.Rounded.Check, null, tint = MaterialTheme.colorScheme.primary)
                        } else {
                            Text(option.count.toString())
                        }
                    },
                )
            }
        }
    }
}

private const val SearchFrom = 12
