package moe.antimony.hoshi.features.calibre

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.text.HtmlCompat
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.io.File
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale
import moe.antimony.hoshi.R
import moe.antimony.hoshi.features.audiobookshelf.AbsCoverImage
import moe.antimony.hoshi.features.audiobookshelf.AbsLoadError
import moe.antimony.hoshi.features.audiobookshelf.Centered
import moe.antimony.hoshi.features.settings.SettingsActionRow
import moe.antimony.hoshi.features.settings.SettingsItem
import moe.antimony.hoshi.features.settings.SettingsNavigationRow
import moe.antimony.hoshi.features.settings.SettingsPagePadding
import moe.antimony.hoshi.features.settings.SettingsSection
import moe.antimony.hoshi.features.settings.StaticSettingsDetailScaffold
import moe.antimony.hoshi.ui.HoshiButton
import moe.antimony.hoshi.ui.HoshiLinearProgressIndicator
import moe.antimony.hoshi.ui.HoshiPageLoading
import moe.antimony.hoshi.ui.asString
import moe.antimony.hoshi.ui.theme.hoshiSurfaces

@Composable
internal fun CalibreBookView(
    bookId: Int,
    title: String,
    onClose: () -> Unit,
    onOpenSeries: (name: String) -> Unit,
    onOpenDownloads: () -> Unit,
    onOpenReader: (bookId: String) -> Unit,
    model: CalibreBookViewModel = hiltViewModel(),
) {
    LaunchedEffect(model, bookId) { model.load(bookId) }
    val state by model.state.collectAsStateWithLifecycle()
    val jobs by model.downloads.jobs.collectAsStateWithLifecycle()
    val index by model.index.collectAsStateWithLifecycle()
    StaticSettingsDetailScaffold(
        title = state.book?.title ?: title,
        onClose = onClose,
        actions = { DownloadsButton(jobs, onOpenDownloads) },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            val book = state.book
            if (book == null) {
                val error = state.error
                if (error != null) AbsLoadError(error) { model.load(bookId) } else Centered { HoshiPageLoading() }
                return@Box
            }
            val copies = remember(index, book) {
                book.supported.mapNotNull { format -> index.find(book.uuid, book.title, format)?.let { format to it } }.toMap()
            }
            Column(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(SettingsPagePadding),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Header(book, model.covers)
                val job = jobs[book.uuid]
                if (job != null && job.state != CalibreJobState.Done) {
                    SettingsSection(title = stringResource(R.string.action_download)) { CalibreJobRows(job, model.downloads) }
                }
                Actions(book, copies, busy = job?.active == true, model, onOpenReader)
                state.openError?.let { Text(it.asString(), color = MaterialTheme.colorScheme.error) }
                Files(book, copies.keys)
                Details(book, onOpenSeries)
                val comments = remember(book) { book.comments?.let { HtmlCompat.fromHtml(it, HtmlCompat.FROM_HTML_MODE_COMPACT).toString().trim() } }
                if (!comments.isNullOrEmpty()) Text(comments, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

@Composable
private fun Header(book: CalibreBook, covers: CalibreCovers) = Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
    val cover by produceState<File?>(null, book) { value = covers.file(book) }
    Box(Modifier.width(128.dp)) { AbsCoverImage(cover, book.title) }
    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(book.title, style = MaterialTheme.typography.titleLarge)
        book.author?.let { Text(it, color = hoshiSurfaces.muted, style = MaterialTheme.typography.bodyMedium) }
    }
}

@Composable
private fun Actions(
    book: CalibreBook,
    copies: Map<CalibreFormat, CalibreLocalBook>,
    busy: Boolean,
    model: CalibreBookViewModel,
    onOpenReader: (String) -> Unit,
) {
    val start = rememberDownloadStarter()
    if (book.supported.isEmpty()) {
        Text(stringResource(R.string.calibre_book_unsupported), color = hoshiSurfaces.muted)
        return
    }
    book.supported.forEach { format ->
        val local = copies[format]?.bookId
        HoshiButton(
            onClick = {
                if (local != null) {
                    model.open(local, onOpenReader)
                } else {
                    start { model.downloads.enqueue(listOf(CalibreRequest(book, format))) }
                }
            },
            enabled = local != null || !busy,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(stringResource(if (local != null) R.string.calibre_open_format else R.string.calibre_download_format, format.label))
        }
    }
}

@Composable
private fun Files(book: CalibreBook, here: Set<CalibreFormat>) {
    if (book.formats.isEmpty()) return
    SettingsSection(title = stringResource(R.string.abs_files)) {
        val supported = book.supported.map { it.key }
        (supported + (book.formats - supported.toSet())).forEach { format ->
            val known = CalibreFormat.of(format)
            SettingsItem(
                headlineContent = { Text(format.uppercase()) },
                supportingContent = book.sizes[format]?.let { { Text(fileSize(it)) } },
                trailingContent = when (known) {
                    null -> ({ Text(stringResource(R.string.abs_unsupported)) })
                    in here -> ({ Text(stringResource(R.string.abs_downloaded)) })
                    else -> null
                },
            )
        }
    }
}

@Composable
private fun Details(book: CalibreBook, onOpenSeries: (String) -> Unit) {
    val locale = LocalConfiguration.current.locales[0]
    val values = listOfNotNull(
        book.languages.map { Locale.forLanguageTag(it).getDisplayLanguage(locale).ifEmpty { it } }
            .takeIf { it.isNotEmpty() }?.let { R.string.settings_language to it.joinToString() },
        book.tags.takeIf { it.isNotEmpty() }?.let { R.string.abs_filter_tag to it.joinToString() },
        book.publisher?.let { R.string.abs_filter_publisher to it },
        book.published?.let { R.string.calibre_sort_published to it.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(locale)) },
    )
    if (values.isEmpty() && book.series == null) return
    SettingsSection(title = stringResource(R.string.calibre_details)) {
        book.series?.let { series ->
            SettingsNavigationRow(
                label = stringResource(R.string.bookshelf_section_series),
                supportingText = listOfNotNull(series, book.seriesNumber?.let { "#$it" }).joinToString(" "),
            ) { onOpenSeries(series) }
        }
        values.forEach { (label, value) ->
            SettingsItem(
                headlineContent = { Text(stringResource(label)) },
                supportingContent = { Text(value, color = hoshiSurfaces.muted) },
            )
        }
    }
}

/** The state of a job with what can be done about it. */
@Composable
internal fun CalibreJobRows(job: CalibreJob, downloads: CalibreDownloadManager) {
    SettingsItem(
        headlineContent = { Text(jobStatus(job)) },
        supportingContent = when (job.state) {
            CalibreJobState.Downloading -> ({ HoshiLinearProgressIndicator(Modifier.fillMaxWidth(), progress = { job.progress }) })
            CalibreJobState.Failed -> ({ Text(job.error?.asString().orEmpty(), color = MaterialTheme.colorScheme.error) })
            else -> null
        },
    )
    if (job.state == CalibreJobState.Failed) SettingsActionRow(stringResource(R.string.settings_retry)) { downloads.retry(job.uuid) }
    if (job.cancellable) {
        SettingsActionRow(
            stringResource(if (job.active) R.string.abs_cancel_download else R.string.abs_dismiss),
            color = if (job.active) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
        ) { downloads.cancel(job.uuid) }
    }
}
