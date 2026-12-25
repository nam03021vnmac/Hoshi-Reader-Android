package moe.antimony.hoshi.features.calibre

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Error
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import java.io.File
import moe.antimony.hoshi.R
import moe.antimony.hoshi.features.audiobookshelf.AbsCoverImage
import moe.antimony.hoshi.ui.theme.hoshiSurfaces

/** A book in a grid. [onDownload] is null where the grid has no quick download. */
@Composable
internal fun CalibreBookCell(
    book: CalibreBook,
    covers: CalibreCovers,
    downloaded: Boolean,
    job: CalibreJob?,
    onOpen: () -> Unit,
    onDownload: (() -> Unit)?,
) {
    val file by produceState<File?>(null, book.id, book.lastModified) { value = covers.file(book) }
    Column(Modifier.clickable(onClick = onOpen)) {
        Box {
            AbsCoverImage(file, book.title)
            book.seriesNumber?.let { CoverLabel("#$it", Modifier.align(Alignment.TopStart)) }
            val state = job?.state
            when {
                state != null && state != CalibreJobState.Done -> Box(
                    Modifier.align(Alignment.TopEnd).padding(6.dp).background(hoshiSurfaces.page, RoundedCornerShape(50)).padding(4.dp),
                ) { JobIcon(job) }
                !downloaded && book.preferred != null && onDownload != null -> FilledTonalIconButton(
                    onClick = onDownload,
                    modifier = Modifier.align(Alignment.BottomEnd).padding(4.dp).size(40.dp),
                ) { Icon(Icons.Rounded.Download, stringResource(R.string.action_download)) }
            }
        }
        Text(book.title, Modifier.padding(top = 6.dp), maxLines = 2, overflow = TextOverflow.Ellipsis)
        book.author?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = hoshiSurfaces.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Row(
            Modifier.padding(top = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val formats = book.supported.map { it.label }.ifEmpty { book.formats.take(2).map(String::uppercase) }
            formats.forEach {
                Text(
                    it,
                    style = MaterialTheme.typography.labelSmall,
                    color = hoshiSurfaces.muted,
                    textDecoration = if (book.supported.isEmpty()) TextDecoration.LineThrough else null,
                )
            }
            if (downloaded) {
                Icon(Icons.Rounded.CheckCircle, stringResource(R.string.abs_downloaded), Modifier.size(16.dp), tint = MaterialTheme.colorScheme.primary)
            }
        }
    }
}

@Composable
internal fun JobIcon(job: CalibreJob) = when (job.state) {
    CalibreJobState.Queued -> Icon(Icons.Rounded.Schedule, stringResource(R.string.abs_step_waiting), Modifier.size(20.dp))
    CalibreJobState.Downloading -> CircularProgressIndicator(progress = { job.progress }, Modifier.size(20.dp), strokeWidth = 3.dp)
    CalibreJobState.Importing -> CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 3.dp)
    CalibreJobState.Failed ->
        Icon(Icons.Rounded.Error, stringResource(R.string.abs_step_failed), Modifier.size(20.dp), tint = MaterialTheme.colorScheme.error)
    CalibreJobState.Done ->
        Icon(Icons.Rounded.CheckCircle, stringResource(R.string.action_done), Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
}

/** `Downloading · 12 MB of 40 MB` */
@Composable
internal fun jobStatus(job: CalibreJob): String {
    val label = stringResource(
        when (job.state) {
            CalibreJobState.Queued -> R.string.abs_step_waiting
            CalibreJobState.Downloading -> R.string.abs_step_downloading
            CalibreJobState.Importing -> R.string.calibre_importing
            CalibreJobState.Failed -> R.string.abs_step_failed
            CalibreJobState.Done -> R.string.action_done
        },
    )
    if (job.state != CalibreJobState.Downloading || job.bytes <= 0) return label
    return "$label · ${stringResource(R.string.audio_copied_size_format, fileSize(job.received), fileSize(job.bytes))}"
}

@Composable
internal fun fileSize(bytes: Long): String = Formatter.formatFileSize(LocalContext.current, bytes)

@Composable
internal fun CoverLabel(text: String, modifier: Modifier) = Text(
    text,
    modifier.padding(6.dp).background(Color.Black.copy(alpha = 0.7f), RoundedCornerShape(6.dp)).padding(horizontal = 6.dp, vertical = 2.dp),
    color = Color.White,
    style = MaterialTheme.typography.labelMedium,
)

/** Scrollable, so pulling to refresh still works on an empty list. */
@Composable
internal fun CalibreMessage(text: String) = Box(
    Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(32.dp),
    contentAlignment = Alignment.TopCenter,
) { Text(text, color = hoshiSurfaces.muted, textAlign = TextAlign.Center) }

/** The way to the downloads, shown while there are any. */
@Composable
internal fun DownloadsButton(jobs: Map<String, CalibreJob>, onOpen: () -> Unit) {
    if (jobs.isEmpty()) return
    val active = jobs.values.count { it.active }
    TextButton(onClick = onOpen) {
        Icon(Icons.Rounded.Download, stringResource(R.string.calibre_downloads))
        if (active > 0) Text(active.toString(), Modifier.padding(start = 4.dp))
    }
}

/** Runs a download action and asks for notifications, which only decide whether its progress shows there. */
@Composable
internal fun rememberDownloadStarter(): (() -> Unit) -> Unit {
    val context = LocalContext.current
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    return { action ->
        action()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            ask.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
}
