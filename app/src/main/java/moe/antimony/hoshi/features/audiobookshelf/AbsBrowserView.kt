package moe.antimony.hoshi.features.audiobookshelf

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowDropDown
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.FilterList
import androidx.compose.material.icons.rounded.Headphones
import androidx.compose.material.icons.rounded.Subtitles
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import java.io.File
import kotlinx.coroutines.flow.first
import moe.antimony.hoshi.R
import moe.antimony.hoshi.features.settings.SettingsPageMargin
import moe.antimony.hoshi.features.settings.SettingsPagePadding
import moe.antimony.hoshi.features.settings.StaticSettingsDetailScaffold
import moe.antimony.hoshi.ui.ErrorDetailsText
import moe.antimony.hoshi.ui.HoshiMenuChoice
import moe.antimony.hoshi.ui.HoshiMenuChoices
import moe.antimony.hoshi.ui.HoshiPageLoading
import moe.antimony.hoshi.ui.HoshiTabRow
import moe.antimony.hoshi.ui.HoshiVerticalMenu
import moe.antimony.hoshi.ui.UiText
import moe.antimony.hoshi.ui.asString
import moe.antimony.hoshi.ui.theme.hoshiSurfaces

private const val CoverAspectRatio = 0.709f

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AbsBrowserView(
    onClose: () -> Unit,
    onOpenItem: (AbsItem) -> Unit,
    onOpenSeries: (libraryId: String, series: AbsSeries, epubOnly: Boolean) -> Unit,
    model: AbsBrowserViewModel = hiltViewModel(),
) {
    val session by model.session.collectAsStateWithLifecycle()
    val state by model.state.collectAsStateWithLifecycle()
    var filtering by rememberSaveable { mutableStateOf(false) }
    StaticSettingsDetailScaffold(
        title = state.library?.name?.ifEmpty { null } ?: stringResource(R.string.abs_title),
        onClose = onClose,
        actions = { state.libraries?.let { if (it.size > 1) LibraryMenu(it, state.view.libraryId, model::selectLibrary) } },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            val libraries = state.libraries
            when {
                session.state == AbsSignInState.Loading -> Centered { HoshiPageLoading() }
                !session.signedIn -> Column(
                    Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(SettingsPagePadding),
                ) { AbsAccountSection() }
                state.librariesError != null && libraries == null -> AbsLoadError(checkNotNull(state.librariesError), model::retryLibraries)
                libraries == null -> Centered { HoshiPageLoading() }
                libraries.isEmpty() -> AbsMessage(stringResource(R.string.abs_no_libraries))
                else -> Column(Modifier.fillMaxSize()) {
                    Controls(state, model) { filtering = true }
                    PullToRefreshBox(state.refreshing, model::refresh, Modifier.weight(1f)) { Lists(state, model, onOpenItem, onOpenSeries) }
                }
            }
        }
    }
    if (filtering) {
        LaunchedEffect(Unit) { model.loadFilterData() }
        AbsFilterSheet(
            groups = state.filterGroups,
            current = state.filter,
            data = state.filterData,
            error = state.filterError,
            onRetry = model::loadFilterData,
            onSelect = {
                filtering = false
                model.setFilter(it)
            },
            onDismiss = { filtering = false },
        )
    }
}

@Composable
private fun Lists(
    state: AbsBrowserState,
    model: AbsBrowserViewModel,
    onOpenItem: (AbsItem) -> Unit,
    onOpenSeries: (String, AbsSeries, Boolean) -> Unit,
) {
    val linked by model.linked.collectAsStateWithLifecycle()
    val library = state.view.libraryId.orEmpty()
    when (state.view.tab) {
        AbsTab.Library -> {
            val items by model.items.collectAsStateWithLifecycle()
            // A new sort or filter starts at the top; coming back from a book doesn't.
            val grid = rememberSaveable(library, state.view.itemSort, state.itemFilter, state.epubOnly, saver = LazyGridState.Saver) { LazyGridState() }
            AbsItemGrid(
                list = items,
                grid = grid,
                shelf = model.shelf,
                linked = linked,
                emptyText = when {
                    state.itemFilter != null -> R.string.abs_empty_filtered_books
                    state.epubOnly -> R.string.abs_empty_epub_books
                    else -> R.string.abs_empty_library
                },
                onLoadMore = model::loadMore,
                onRetry = model::retry,
                onOpen = onOpenItem,
            )
        }
        AbsTab.Series -> {
            val series by model.series.collectAsStateWithLifecycle()
            val grid = rememberSaveable(library, state.view.seriesSort, state.seriesFilter, state.epubOnly, saver = LazyGridState.Saver) { LazyGridState() }
            PagedGrid(
                list = series,
                grid = grid,
                key = AbsSeries::id,
                emptyText = when {
                    state.seriesFilter != null -> R.string.abs_empty_filtered_series
                    state.epubOnly -> R.string.abs_empty_epub_series
                    else -> R.string.abs_empty_series
                },
                onLoadMore = model::loadMore,
                onRetry = model::retry,
            ) { entry ->
                val books = if (state.epubOnly) entry.books.filter(AbsItem::hasEpub) else entry.books
                SeriesCell(entry, books, books.count { it.id in linked }, model.shelf.covers) {
                    onOpenSeries(library, entry, state.epubOnly)
                }
            }
        }
    }
}

@Composable
internal fun AbsSeriesView(
    libraryId: String,
    seriesId: String,
    name: String,
    epubOnly: Boolean,
    onClose: () -> Unit,
    onOpenItem: (AbsItem) -> Unit,
    model: AbsSeriesViewModel = hiltViewModel(),
) {
    LaunchedEffect(model) { model.open(libraryId, seriesId, epubOnly) }
    val items by model.items.collectAsStateWithLifecycle()
    val linked by model.linked.collectAsStateWithLifecycle()
    StaticSettingsDetailScaffold(title = name, onClose = onClose) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            AbsItemGrid(
                list = items,
                grid = rememberLazyGridState(),
                shelf = model.shelf,
                linked = linked,
                emptyText = if (epubOnly) R.string.abs_empty_epub_books else R.string.abs_empty_library,
                onLoadMore = model::loadMore,
                onRetry = model::retry,
                onOpen = onOpenItem,
            )
        }
    }
}

@Composable
private fun LibraryMenu(libraries: List<AbsLibrary>, selected: String?, onSelect: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        TextButton(onClick = { expanded = true }) {
            Text(stringResource(R.string.abs_library_picker))
            Icon(Icons.Rounded.ArrowDropDown, null)
        }
        HoshiVerticalMenu(expanded, { expanded = false }) {
            HoshiMenuChoices(libraries, { it.id == selected }, { it.name }) {
                expanded = false
                onSelect(it.id)
            }
        }
    }
}

@Composable
private fun Controls(state: AbsBrowserState, model: AbsBrowserViewModel, onFilter: () -> Unit) {
    Column(Modifier.padding(horizontal = SettingsPageMargin)) {
        HoshiTabRow(
            labels = listOf(stringResource(R.string.abs_tab_library), stringResource(R.string.bookshelf_section_series)),
            selectedIndex = state.view.tab.ordinal,
            onSelected = { model.selectTab(AbsTab.entries[it]) },
        )
        Row(
            Modifier.fillMaxWidth().padding(top = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            FilterChip(
                selected = state.epubOnly,
                onClick = { model.setEpubOnly(!state.epubOnly) },
                label = { Text(stringResource(R.string.abs_epub_only)) },
            )
            val filter = state.filter
            if (filter == null) {
                FilterChip(
                    selected = false,
                    onClick = onFilter,
                    label = { Text(stringResource(R.string.abs_filter)) },
                    leadingIcon = { Icon(Icons.Rounded.FilterList, null, Modifier.size(18.dp)) },
                )
            } else {
                InputChip(
                    selected = true,
                    onClick = onFilter,
                    label = { Text(filter.title.asString(), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    trailingIcon = {
                        Icon(
                            Icons.Rounded.Close,
                            stringResource(R.string.abs_filter_clear),
                            Modifier.size(18.dp).clickable { model.setFilter(null) },
                        )
                    },
                    modifier = Modifier.weight(1f, fill = false),
                )
            }
            Box(Modifier.weight(if (filter == null) 1f else 0.6f), contentAlignment = Alignment.CenterEnd) {
                if (state.view.tab == AbsTab.Library) {
                    SortMenu(AbsItemSort.entries, state.view.itemSort, model::selectSort)
                } else {
                    SortMenu(AbsSeriesSort.entries, state.view.seriesSort, model::selectSort)
                }
            }
        }
    }
}

@Composable
private fun <S : AbsSort> SortMenu(options: List<S>, current: AbsSortState<S>, onSelect: (S) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val direction = if (current.descending) Icons.Rounded.ArrowDownward else Icons.Rounded.ArrowUpward
    Box {
        TextButton(onClick = { expanded = true }) {
            Text(stringResource(current.sort.label), Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis)
            Icon(direction, null, Modifier.padding(start = 4.dp).size(18.dp))
        }
        HoshiVerticalMenu(expanded, { expanded = false }) {
            options.forEachIndexed { index, option ->
                val selected = option == current.sort
                HoshiMenuChoice(
                    label = stringResource(option.label),
                    selected = selected,
                    index = index,
                    count = options.size,
                    leadingIcon = if (selected) ({ Icon(direction, null) }) else null,
                ) {
                    expanded = false
                    onSelect(option)
                }
            }
        }
    }
}

@Composable
private fun AbsItemGrid(
    list: AbsListState<AbsItem>,
    grid: LazyGridState,
    shelf: AbsShelfState,
    linked: Map<String, File>,
    emptyText: Int,
    onLoadMore: () -> Unit,
    onRetry: () -> Unit,
    onOpen: (AbsItem) -> Unit,
) {
    val badges by shelf.badges.collectAsStateWithLifecycle()
    val jobs by shelf.downloads.jobs.collectAsStateWithLifecycle()
    PagedGrid(list, grid, AbsItem::id, emptyText, onLoadMore, onRetry) { item ->
        Column(Modifier.clickable { onOpen(item) }) {
            AbsCover(item, shelf.covers) {
                item.seriesSequence?.let { CoverLabel("#$it", Modifier.align(Alignment.TopStart)) }
                jobs[item.id]?.takeIf { it.active }?.let { job ->
                    Box(
                        Modifier.align(Alignment.TopEnd).padding(6.dp)
                            .background(hoshiSurfaces.page, RoundedCornerShape(50)).padding(4.dp),
                    ) { CircularProgressIndicator(progress = { job.progress }, Modifier.size(20.dp), strokeWidth = 3.dp) }
                }
            }
            Text(item.title, Modifier.padding(top = 6.dp), maxLines = 2, overflow = TextOverflow.Ellipsis)
            item.author?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = hoshiSurfaces.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Badges(item, badges[item.id], item.id in linked)
        }
    }
}

@Composable
private fun Badges(item: AbsItem, badges: AbsItemBadges?, downloaded: Boolean) {
    Row(
        Modifier.padding(top = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val icon = Modifier.size(16.dp)
        item.ebookFormat?.let {
            Text(
                it.uppercase(),
                style = MaterialTheme.typography.labelSmall,
                color = hoshiSurfaces.muted,
                textDecoration = if (item.hasEpub) null else TextDecoration.LineThrough,
            )
        }
        // Until the batch answers, one audio file is the best guess.
        if (badges?.hasPlayableAudio ?: (item.audioFileCount == 1)) {
            Icon(Icons.Rounded.Headphones, stringResource(R.string.abs_audio), icon, tint = hoshiSurfaces.muted)
        }
        if (badges?.hasSrt == true) Icon(Icons.Rounded.Subtitles, stringResource(R.string.sasayaki_match_source_subtitles), icon, tint = hoshiSurfaces.muted)
        if (downloaded) {
            Icon(Icons.Rounded.CheckCircle, stringResource(R.string.abs_downloaded), icon, tint = MaterialTheme.colorScheme.primary)
        }
    }
}

@Composable
private fun SeriesCell(series: AbsSeries, books: List<AbsItem>, downloaded: Int, covers: AbsCovers, onOpen: () -> Unit) {
    Column(Modifier.clickable(onClick = onOpen)) {
        Box(Modifier.fillMaxWidth().aspectRatio(CoverAspectRatio)) {
            // Later books peek out behind the first one.
            val shown = books.take(3)
            shown.indices.reversed().forEach { index ->
                Box(
                    Modifier.align(Alignment.BottomStart).fillMaxHeight(0.8f).aspectRatio(CoverAspectRatio)
                        .offsetFraction(index),
                ) { AbsCover(shown[index], covers) }
            }
            if (shown.isEmpty()) AbsCoverImage(null, series.name)
            CoverLabel(books.size.toString(), Modifier.align(Alignment.TopEnd))
        }
        Text(series.name, Modifier.padding(top = 6.dp), maxLines = 2, overflow = TextOverflow.Ellipsis)
        val count = pluralStringResource(R.plurals.abs_series_books, books.size, books.size)
        Text(
            if (downloaded > 0) "$count · ${stringResource(R.string.abs_series_downloaded_format, downloaded)}" else count,
            style = MaterialTheme.typography.bodySmall,
            color = hoshiSurfaces.muted,
        )
    }
}

/** Shifts up and right by an eighth of its own size per step, within the stack's spare room. */
private fun Modifier.offsetFraction(step: Int): Modifier = then(
    Modifier.graphicsLayer {
        translationX = size.width * step / 8f
        translationY = -size.height * step / 8f
    },
)

@Composable
private fun CoverLabel(text: String, modifier: Modifier) = Text(
    text,
    modifier.padding(6.dp).background(Color.Black.copy(alpha = 0.7f), RoundedCornerShape(6.dp)).padding(horizontal = 6.dp, vertical = 2.dp),
    color = Color.White,
    style = MaterialTheme.typography.labelMedium,
)

@Composable
private fun AbsCover(item: AbsItem, covers: AbsCovers, overlay: @Composable BoxScope.() -> Unit = {}) {
    Box {
        AbsCoverImage(rememberAbsCover(covers, item.id, item.updatedAt, item.hasCover), item.title)
        overlay()
    }
}

@Composable
internal fun rememberAbsCover(covers: AbsCovers, itemId: String, updatedAt: Long, hasCover: Boolean): File? {
    val file by produceState<File?>(null, itemId, updatedAt, hasCover) {
        value = if (hasCover) covers.file(itemId, updatedAt) else null
    }
    return file
}

@Composable
internal fun AbsCoverImage(file: File?, title: String) {
    Box(
        Modifier.fillMaxWidth().aspectRatio(CoverAspectRatio).clip(RoundedCornerShape(8.dp)).background(hoshiSurfaces.group),
        contentAlignment = Alignment.Center,
    ) {
        if (file != null) {
            AsyncImage(file, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        } else {
            Text(title, Modifier.padding(8.dp), color = hoshiSurfaces.muted, textAlign = TextAlign.Center, maxLines = 5, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun <T : Any> PagedGrid(
    list: AbsListState<T>,
    grid: LazyGridState,
    key: (T) -> String,
    emptyText: Int,
    onLoadMore: () -> Unit,
    onRetry: () -> Unit,
    cell: @Composable (T) -> Unit,
) {
    // Also runs when a page added nothing: the end is then still on screen and won't appear again.
    LaunchedEffect(list.items.size, list.loading, list.hasMore, list.error) {
        if (list.loading || !list.hasMore || list.error != null || !list.loaded) return@LaunchedEffect
        snapshotFlow { grid.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0 }.first { it >= list.items.size - LoadAhead }
        onLoadMore()
    }
    when {
        list.items.isEmpty() && list.error != null -> AbsLoadError(list.error, onRetry)
        !list.loaded -> Centered { HoshiPageLoading() }
        list.items.isEmpty() -> AbsMessage(stringResource(emptyText))
        else -> LazyVerticalGrid(
            columns = GridCells.Adaptive(140.dp),
            state = grid,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(SettingsPageMargin),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            items(list.items, key = key) { cell(it) }
            if (list.error != null) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(list.error.asString(), color = MaterialTheme.colorScheme.error)
                        TextButton(onRetry) { Text(stringResource(R.string.settings_retry)) }
                    }
                }
            } else if (list.loading) {
                item(span = { GridItemSpan(maxLineSpan) }) { Box(contentAlignment = Alignment.Center) { HoshiPageLoading() } }
            }
        }
    }
}

private const val LoadAhead = 6

@Composable
internal fun AbsLoadError(error: UiText, onRetry: () -> Unit) = Centered {
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        ErrorDetailsText(error.asString())
        TextButton(onRetry) { Text(stringResource(R.string.settings_retry)) }
    }
}

/** Scrollable, so pulling to refresh still works on an empty list. */
@Composable
private fun AbsMessage(text: String) = Box(
    Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(32.dp),
    contentAlignment = Alignment.TopCenter,
) { Text(text, color = hoshiSurfaces.muted, textAlign = TextAlign.Center) }

@Composable
internal fun Centered(content: @Composable () -> Unit) =
    Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) { content() }
