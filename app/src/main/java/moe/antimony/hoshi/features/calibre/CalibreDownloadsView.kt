package moe.antimony.hoshi.features.calibre

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import moe.antimony.hoshi.R
import moe.antimony.hoshi.features.settings.SettingsItem
import moe.antimony.hoshi.features.settings.SettingsPagePadding
import moe.antimony.hoshi.features.settings.StaticSettingsDetailScaffold
import moe.antimony.hoshi.ui.HoshiLinearProgressIndicator
import moe.antimony.hoshi.ui.HoshiMenuAction
import moe.antimony.hoshi.ui.HoshiRemovalDialog
import moe.antimony.hoshi.ui.HoshiVerticalMenu
import moe.antimony.hoshi.ui.asString

@Composable
internal fun CalibreDownloadsView(onClose: () -> Unit, model: CalibreDownloadsViewModel = hiltViewModel()) {
    val downloads = model.downloads
    val all by downloads.jobs.collectAsStateWithLifecycle()
    val jobs = all.values.sortedBy { it.sequence }
    var confirm by rememberSaveable { mutableStateOf(false) }
    StaticSettingsDetailScaffold(
        title = stringResource(R.string.calibre_downloads),
        onClose = onClose,
        actions = { if (jobs.isNotEmpty()) Menu(jobs, downloads) { confirm = true } },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            if (jobs.isEmpty()) return@Box CalibreMessage(stringResource(R.string.calibre_no_downloads))
            LazyColumn(Modifier.fillMaxSize(), contentPadding = SettingsPagePadding, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                section(R.string.calibre_section_active, jobs.filter { it.active }, downloads)
                section(R.string.calibre_section_failed, jobs.filter { it.state == CalibreJobState.Failed }, downloads)
                section(R.string.calibre_section_finished, jobs.filter { it.state == CalibreJobState.Done }, downloads)
            }
        }
    }
    if (confirm) {
        HoshiRemovalDialog(
            title = stringResource(R.string.calibre_cancel_all_title),
            message = stringResource(R.string.abs_cancel_keeps_book),
            label = stringResource(R.string.calibre_cancel_all),
            onDismiss = { confirm = false },
            onConfirm = downloads::cancelAll,
        )
    }
}

private fun LazyListScope.section(title: Int, jobs: List<CalibreJob>, downloads: CalibreDownloadManager) {
    if (jobs.isEmpty()) return
    item(key = title) {
        Text(
            stringResource(title),
            Modifier.padding(start = 16.dp, top = 16.dp, bottom = 8.dp),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary,
        )
    }
    items(jobs, key = { it.id }) { job -> JobRow(job, downloads) }
}

@Composable
private fun JobRow(job: CalibreJob, downloads: CalibreDownloadManager) = SettingsItem(
    headlineContent = { Text(job.title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
    leadingContent = { JobIcon(job) },
    supportingContent = {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            val error = job.error
            if (job.state == CalibreJobState.Failed && error != null) {
                Text(error.asString(), color = MaterialTheme.colorScheme.error)
            } else {
                Text("${job.format.label} · ${jobStatus(job)}")
            }
            if (job.state == CalibreJobState.Downloading) HoshiLinearProgressIndicator(Modifier.fillMaxWidth(), progress = { job.progress })
        }
    },
    trailingContent = {
        Row {
            if (job.state == CalibreJobState.Failed) {
                IconButton(onClick = { downloads.retry(job.uuid) }) { Icon(Icons.Rounded.Refresh, stringResource(R.string.settings_retry)) }
            }
            if (job.cancellable) {
                IconButton(onClick = { downloads.cancel(job.uuid) }) {
                    Icon(Icons.Rounded.Close, stringResource(if (job.active) R.string.abs_cancel_download else R.string.abs_dismiss))
                }
            }
        }
    },
)

@Composable
private fun Menu(jobs: List<CalibreJob>, downloads: CalibreDownloadManager, onCancelAll: () -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { expanded = true }) { Icon(Icons.Rounded.MoreVert, stringResource(R.string.action_more)) }
        HoshiVerticalMenu(expanded, { expanded = false }) {
            val actions = listOf(
                Triple(R.string.calibre_retry_failed, jobs.any { it.state == CalibreJobState.Failed }, downloads::retryFailed),
                Triple(R.string.calibre_clear_finished, jobs.any { it.state == CalibreJobState.Done }, downloads::clearFinished),
                Triple(R.string.calibre_cancel_all, jobs.any { it.active && it.cancellable }, onCancelAll),
            )
            actions.forEachIndexed { index, (label, enabled, action) ->
                HoshiMenuAction({ Text(stringResource(label)) }, index, actions.size, enabled = enabled) {
                    expanded = false
                    action()
                }
            }
        }
    }
}
