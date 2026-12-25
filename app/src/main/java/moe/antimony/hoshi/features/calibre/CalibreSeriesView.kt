package moe.antimony.hoshi.features.calibre

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import moe.antimony.hoshi.R
import moe.antimony.hoshi.features.audiobookshelf.AbsLoadError
import moe.antimony.hoshi.features.audiobookshelf.Centered
import moe.antimony.hoshi.features.settings.SettingsPageMargin
import moe.antimony.hoshi.features.settings.SettingsSection
import moe.antimony.hoshi.features.settings.SettingsSwitchRow
import moe.antimony.hoshi.features.settings.StaticSettingsDetailScaffold
import moe.antimony.hoshi.ui.HoshiAlertDialog
import moe.antimony.hoshi.ui.HoshiButton
import moe.antimony.hoshi.ui.HoshiPageLoading
import moe.antimony.hoshi.ui.UiText
import moe.antimony.hoshi.ui.asString
import moe.antimony.hoshi.ui.theme.hoshiSurfaces

@Composable
internal fun CalibreSeriesView(
    name: String,
    url: String?,
    onClose: () -> Unit,
    onOpenBook: (CalibreBook) -> Unit,
    onOpenDownloads: () -> Unit,
    model: CalibreSeriesViewModel = hiltViewModel(),
) {
    LaunchedEffect(model) { model.open(name, url) }
    val list by model.books.collectAsStateWithLifecycle()
    val index by model.index.collectAsStateWithLifecycle()
    val jobs by model.downloads.jobs.collectAsStateWithLifecycle()
    val prompt by model.prompt.collectAsStateWithLifecycle()
    StaticSettingsDetailScaffold(title = name, onClose = onClose, actions = { DownloadsButton(jobs, onOpenDownloads) }) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            val error = list.error
            when {
                list.books.isEmpty() && error != null -> AbsLoadError(error, model::retry)
                !list.loaded -> Centered { HoshiPageLoading() }
                list.books.isEmpty() -> CalibreMessage(stringResource(R.string.abs_empty_library))
                else -> LazyVerticalGrid(
                    columns = GridCells.Adaptive(140.dp),
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(SettingsPageMargin),
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                    verticalArrangement = Arrangement.spacedBy(20.dp),
                ) {
                    item(span = { GridItemSpan(maxLineSpan) }) { Summary(name, list, error, model) }
                    items(list.books, key = { it.id }) { book ->
                        CalibreBookCell(
                            book = book,
                            covers = model.covers,
                            downloaded = remember(index, book) { index.find(book) != null },
                            job = jobs[book.uuid],
                            onOpen = { onOpenBook(book) },
                            onDownload = null,
                        )
                    }
                }
            }
        }
    }
    prompt?.let { Prompt(it, model) }
}

@Composable
private fun Summary(name: String, list: CalibreListState, error: UiText?, model: CalibreSeriesViewModel) {
    val plan by model.plan.collectAsStateWithLifecycle()
    val settings by model.settings.collectAsStateWithLifecycle()
    val complete = !list.hasMore && error == null
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        val count = list.total ?: list.books.size
        Text(
            listOfNotNull(
                pluralStringResource(R.plurals.abs_series_books, count, count),
                plan.present.size.takeIf { it > 0 }?.let { stringResource(R.string.abs_series_downloaded_format, it) },
                plan.bytes.takeIf { it > 0 && complete }?.let { stringResource(R.string.calibre_series_missing_size_format, fileSize(it)) },
            ).joinToString(" · "),
            color = hoshiSurfaces.muted,
        )
        if (error != null) {
            Text(error.asString(), color = MaterialTheme.colorScheme.error)
            TextButton(model::retry) { Text(stringResource(R.string.settings_retry)) }
        }
        // Until every volume is known, a download would leave some out.
        if (!complete || plan.present.size < list.books.size) {
            HoshiButton(onClick = model::requestDownload, enabled = complete, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(if (plan.present.isEmpty()) R.string.calibre_download_all else R.string.calibre_download_missing))
            }
            SettingsSection {
                SettingsSwitchRow(
                    label = stringResource(R.string.calibre_add_to_shelf_format, name),
                    checked = settings.addToShelf,
                    onCheckedChange = model::setAddToShelf,
                )
            }
        }
    }
}

@Composable
private fun Prompt(prompt: CalibreSeriesPrompt, model: CalibreSeriesViewModel) {
    val start = rememberDownloadStarter()
    val dismiss = { model.answer(download = false) }
    val confirm = prompt is CalibreSeriesPrompt.Confirm
    HoshiAlertDialog(
        onDismissRequest = dismiss,
        title = {
            Text(
                stringResource(
                    when (prompt) {
                        is CalibreSeriesPrompt.Confirm -> R.string.calibre_series_confirm_title
                        is CalibreSeriesPrompt.Nothing -> R.string.calibre_series_nothing_title
                        is CalibreSeriesPrompt.NoSpace -> R.string.calibre_series_no_space_title
                    },
                ),
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                when (prompt) {
                    is CalibreSeriesPrompt.Confirm -> {
                        val count = prompt.plan.requests.size
                        Text(pluralStringResource(R.plurals.calibre_series_confirm_format, count, count, fileSize(prompt.plan.bytes)))
                        LeftOut(prompt.plan)
                    }
                    is CalibreSeriesPrompt.Nothing -> LeftOut(prompt.plan)
                    is CalibreSeriesPrompt.NoSpace -> Text(stringResource(R.string.calibre_series_no_space_format, fileSize(prompt.needed)))
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { if (confirm) start { model.answer(download = true) } else dismiss() }) {
                Text(stringResource(if (confirm) R.string.action_download else R.string.action_ok))
            }
        },
        dismissButton = if (confirm) ({ TextButton(onClick = dismiss) { Text(stringResource(R.string.action_cancel)) } }) else null,
    )
}

@Composable
private fun LeftOut(plan: CalibreSeriesPlan) {
    if (plan.unsupported > 0) Text(pluralStringResource(R.plurals.calibre_series_skipped_format, plan.unsupported, plan.unsupported))
    if (plan.running > 0) Text(pluralStringResource(R.plurals.calibre_series_running_format, plan.running, plan.running))
    if (plan.requests.isEmpty() && plan.unsupported == 0 && plan.running == 0) Text(stringResource(R.string.calibre_series_all_here))
}
