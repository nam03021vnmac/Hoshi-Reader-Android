package moe.antimony.hoshi.features.audiobookshelf

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.MenuBook
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Headphones
import androidx.compose.material.icons.rounded.Subtitles
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import moe.antimony.hoshi.R
import moe.antimony.hoshi.features.settings.SettingsActionRow
import moe.antimony.hoshi.features.settings.SettingsItem
import moe.antimony.hoshi.features.settings.SettingsPagePadding
import moe.antimony.hoshi.features.settings.SettingsSection
import moe.antimony.hoshi.features.settings.StaticSettingsDetailScaffold
import moe.antimony.hoshi.ui.HoshiButton
import moe.antimony.hoshi.ui.HoshiLinearProgressIndicator
import moe.antimony.hoshi.ui.HoshiPageLoading
import moe.antimony.hoshi.ui.asString
import moe.antimony.hoshi.ui.theme.hoshiSurfaces

@Composable
internal fun AbsItemView(
    itemId: String,
    title: String,
    onClose: () -> Unit,
    onOpenReader: (bookId: String) -> Unit,
    model: AbsItemViewModel = hiltViewModel(),
) {
    LaunchedEffect(model, itemId) { model.open(itemId) }
    LifecycleResumeEffect(model) {
        model.refreshLocal()
        onPauseOrDispose {}
    }
    val state by model.state.collectAsStateWithLifecycle()
    val session by model.session.collectAsStateWithLifecycle()
    val jobs by model.downloads.jobs.collectAsStateWithLifecycle()
    val notices by model.downloads.notices.collectAsStateWithLifecycle()
    val job = jobs[itemId]
    StaticSettingsDetailScaffold(title = state.item?.title ?: title, onClose = onClose) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            val item = state.item
            val eligibility = state.eligibility
            if (item == null || eligibility == null) {
                val error = state.error
                if (error != null) AbsLoadError(error, model::reload) else Centered { HoshiPageLoading() }
                return@Box
            }
            Column(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(SettingsPagePadding),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Header(item, model.covers)
                Files(item, eligibility, state.local)
                if (job != null && job.state != AbsJobState.Done) JobSection(job, model.downloads)
                MainAction(state.action, enabled = job?.active != true && (state.action == AbsItemAction.Open || session.canDownload)) {
                    model.run(it, onOpenReader)
                }
                val hint = when {
                    notices[itemId] != null -> notices[itemId]?.asString()
                    state.action == null -> stringResource(R.string.abs_no_epub)
                    state.action != AbsItemAction.Open && !session.canDownload -> stringResource(R.string.abs_error_download_forbidden)
                    else -> null
                }
                hint?.let { Text(it, color = hoshiSurfaces.muted, style = MaterialTheme.typography.bodyMedium) }
                (state.openError ?: state.error)?.let { Text(it.asString(), color = MaterialTheme.colorScheme.error) }
            }
        }
    }
}

@Composable
private fun Header(item: AbsItemDetail, covers: AbsCovers) = Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
    Box(Modifier.width(112.dp)) {
        AbsCoverImage(rememberAbsCover(covers, item.id, item.updatedAt, item.hasCover), item.displayTitle)
    }
    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(item.displayTitle, style = MaterialTheme.typography.titleLarge)
        listOfNotNull(item.subtitle, item.series, item.author, item.narrator?.let { stringResource(R.string.abs_narrated_by_format, it) })
            .forEach { Text(it, color = hoshiSurfaces.muted, style = MaterialTheme.typography.bodyMedium) }
    }
}

@Composable
private fun Files(item: AbsItemDetail, eligibility: AbsEligibility, local: AbsLocalBook?) {
    val srtCount = item.libraryFiles.count { it.ext == "srt" }
    SettingsSection(title = stringResource(R.string.abs_files)) {
        FileRow(
            R.string.abs_ebook, Icons.AutoMirrored.Rounded.MenuBook, eligibility.ebook, item.ebook?.name, item.ebook?.size,
            R.string.abs_downloaded.takeIf { local?.hasEbook == true },
        )
        FileRow(
            R.string.abs_audio, Icons.Rounded.Headphones, eligibility.audio, item.audioFiles.singleOrNull()?.name,
            item.audioFiles.mapNotNull { it.size }.takeIf { it.isNotEmpty() }?.sum(),
            R.string.abs_downloaded.takeIf { local?.hasAudio == true },
        )
        FileRow(
            R.string.sasayaki_match_source_subtitles, Icons.Rounded.Subtitles, eligibility.srt,
            eligibility.srt.available?.name?.let {
                if (srtCount > 1) stringResource(R.string.abs_more_files_format, it, srtCount - 1) else it
            },
            eligibility.srt.available?.size,
            R.string.abs_matched.takeIf { local?.hasMatch == true },
        )
    }
}

@Composable
private fun FileRow(label: Int, icon: ImageVector, part: AbsPart, name: String?, size: Long?, localLabel: Int?) {
    val context = LocalContext.current
    SettingsItem(
        headlineContent = { Text(stringResource(label)) },
        leadingContent = { Icon(icon, null) },
        supportingContent = {
            Column {
                listOfNotNull(name, size?.let { Formatter.formatFileSize(context, it) }).takeIf { it.isNotEmpty() }
                    ?.let { Text(it.joinToString(" · ")) }
                if (part is AbsPart.Unsupported) Text(part.reason.asString(), color = MaterialTheme.colorScheme.error)
            }
        },
        trailingContent = {
            if (localLabel != null) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Icon(Icons.Rounded.CheckCircle, null, tint = MaterialTheme.colorScheme.primary)
                    Text(stringResource(localLabel))
                }
            } else {
                Text(
                    stringResource(
                        when (part) {
                            is AbsPart.Available -> R.string.abs_available
                            is AbsPart.Unsupported -> R.string.abs_unsupported
                            AbsPart.Missing -> R.string.abs_not_on_server
                        },
                    ),
                )
            }
        },
    )
}

@Composable
private fun MainAction(action: AbsItemAction?, enabled: Boolean, onRun: (AbsItemAction) -> Unit) {
    val context = LocalContext.current
    // Downloads run without it too; the answer only decides whether their notification shows.
    val askForNotifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    HoshiButton(
        onClick = {
            if (action == null) return@HoshiButton
            onRun(action)
            if (action != AbsItemAction.Open && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                askForNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        },
        enabled = enabled && action != null,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(
            stringResource(
                when (action) {
                    AbsItemAction.GetMissing -> R.string.abs_get_missing
                    AbsItemAction.Open -> R.string.abs_open_book
                    else -> R.string.action_download
                },
            ),
        )
    }
}

@Composable
private fun JobSection(job: AbsDownloadJob, downloads: AbsDownloadManager) {
    val context = LocalContext.current
    SettingsSection(
        title = stringResource(R.string.action_download),
        footer = if (job.active && job.folder != null) stringResource(R.string.abs_cancel_keeps_book) else null,
    ) {
        job.steps.forEach { step ->
            val current = step == job.step
            val status = when {
                step in job.finished -> R.string.action_done
                !current -> R.string.abs_step_waiting
                job.state == AbsJobState.Failed -> R.string.abs_step_failed
                job.state == AbsJobState.Matching -> R.string.abs_step_matching
                job.state == AbsJobState.Downloading -> R.string.abs_step_downloading
                else -> R.string.abs_step_waiting
            }
            SettingsItem(
                headlineContent = {
                    Text(
                        stringResource(
                            when (step) {
                                AbsStep.Ebook -> R.string.abs_ebook
                                AbsStep.Audio -> R.string.abs_audio
                                AbsStep.Srt -> R.string.sasayaki_match_source_subtitles
                            },
                        ),
                    )
                },
                supportingContent = if (current && job.state == AbsJobState.Downloading) ({
                    val total = job.total?.takeIf { it > 0 }
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        HoshiLinearProgressIndicator(
                            Modifier.fillMaxWidth(),
                            progress = total?.let { { (job.received.toFloat() / it).coerceIn(0f, 1f) } },
                        )
                        val received = Formatter.formatFileSize(context, job.received)
                        Text(total?.let { stringResource(R.string.audio_copied_size_format, received, Formatter.formatFileSize(context, it)) } ?: received)
                    }
                }) else null,
                trailingContent = { Text(stringResource(status)) },
            )
        }
        job.error?.takeIf { job.state == AbsJobState.Failed }?.let { error ->
            SettingsItem(headlineContent = { Text(error.asString(), color = MaterialTheme.colorScheme.error) })
            SettingsActionRow(stringResource(R.string.settings_retry)) { downloads.retry(job.itemId) }
        }
        if (job.state == AbsJobState.ConfirmReplace) {
            SettingsItem(
                headlineContent = { Text(stringResource(R.string.abs_replace_match)) },
                supportingContent = {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = { downloads.resolveReplace(job.itemId, false) }) { Text(stringResource(R.string.abs_keep_match)) }
                        TextButton(onClick = { downloads.resolveReplace(job.itemId, true) }) {
                            Text(stringResource(R.string.abs_replace), color = MaterialTheme.colorScheme.error)
                        }
                    }
                },
            )
        }
        SettingsActionRow(
            stringResource(if (job.active) R.string.abs_cancel_download else R.string.abs_dismiss),
            color = if (job.active) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
        ) { downloads.cancel(job.itemId) }
    }
}
