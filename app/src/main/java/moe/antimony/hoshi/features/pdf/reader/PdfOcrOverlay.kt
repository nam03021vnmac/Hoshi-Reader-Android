package moe.antimony.hoshi.features.pdf.reader

import android.text.format.Formatter
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import moe.antimony.hoshi.R
import moe.antimony.hoshi.features.pdf.ocr.OcrModelPack
import moe.antimony.hoshi.features.pdf.ocr.OcrModelSettingsViewModel
import moe.antimony.hoshi.features.pdf.ocr.OcrModelState
import moe.antimony.hoshi.ui.HoshiAlertDialog
import moe.antimony.hoshi.ui.HoshiLinearProgressIndicator
import moe.antimony.hoshi.ui.HoshiLoadingIndicator
import moe.antimony.hoshi.ui.asString

/** What the models are doing, small enough to read on underneath. Only its button takes touches. */
@Composable
internal fun PdfOcrProgress(
    wholeBook: PdfWholeBookProgress?,
    isRecognizingPage: Boolean,
    isUpscalingPage: Boolean,
    onStopWholeBook: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        if (wholeBook != null) Pill {
            HoshiLinearProgressIndicator(
                Modifier.padding(start = 6.dp).width(72.dp), progress = { wholeBook.done / wholeBook.total.toFloat() }, alreadyWaited = true,
            )
            Text(stringResource(R.string.pdf_ocr_whole_book_progress, wholeBook.done, wholeBook.total), style = MaterialTheme.typography.labelLarge)
            IconButton(onStopWholeBook, Modifier.size(36.dp)) {
                Icon(Icons.Rounded.Close, stringResource(R.string.pdf_ocr_whole_book_stop), Modifier.size(18.dp))
            }
        }
        // The tap waits for the text, so that comes first
        if (isRecognizingPage || isUpscalingPage) Pill {
            HoshiLoadingIndicator(Modifier.size(28.dp), alreadyWaited = true)
            Text(
                stringResource(if (isRecognizingPage) R.string.pdf_ocr_recognizing else R.string.pdf_upscaling),
                Modifier.padding(top = 8.dp, bottom = 8.dp, end = 8.dp), style = MaterialTheme.typography.labelLarge,
            )
        }
    }
}

@Composable
private fun Pill(content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurface) {
        Row(
            Modifier.background(MaterialTheme.colorScheme.surfaceContainerHigh, CircleShape).padding(horizontal = 10.dp, vertical = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) { content() }
    }
}

/** Offers the model a page needs. Closing this leaves a running download alone. */
@Composable
internal fun PdfOcrModelDialog(pack: OcrModelPack, onDismiss: () -> Unit, viewModel: OcrModelSettingsViewModel = hiltViewModel()) {
    val states by viewModel.states.collectAsStateWithLifecycle()
    PdfOcrModelDialog(
        pack, states.getValue(pack), viewModel.totalBytes(pack),
        onDownload = { viewModel.download(pack) }, onCancel = { viewModel.cancel(pack) }, onDismiss = onDismiss,
    )
}

@Composable
internal fun PdfOcrModelDialog(
    pack: OcrModelPack,
    state: OcrModelState,
    totalBytes: Long,
    onDownload: () -> Unit,
    onCancel: () -> Unit,
    onDismiss: () -> Unit,
) {
    val bytes = when (state) {
        is OcrModelState.NotInstalled -> state.downloadBytes
        is OcrModelState.Failed -> state.downloadBytes
        else -> totalBytes
    }
    val size = Formatter.formatShortFileSize(LocalContext.current, bytes)
    HoshiAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.ocr_models_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.pdf_ocr_model_needed))
                Text(stringResource(R.string.pdf_ocr_model_size, stringResource(pack.titleRes), size))
                when (state) {
                    is OcrModelState.Failed -> Text(state.message.asString(), color = MaterialTheme.colorScheme.error)
                    is OcrModelState.Downloading -> {
                        HoshiLinearProgressIndicator(Modifier.fillMaxWidth(), progress = { state.progress })
                        Text(stringResource(R.string.ocr_model_downloading_format, (state.progress * 100).toInt()))
                    }
                    else -> Unit
                }
            }
        },
        confirmButton = {
            when (state) {
                is OcrModelState.NotInstalled -> TextButton(onDownload) { Text(stringResource(R.string.action_download)) }
                is OcrModelState.Failed -> TextButton(onDownload) { Text(stringResource(R.string.settings_retry)) }
                is OcrModelState.Downloading -> TextButton(onDismiss) { Text(stringResource(R.string.pdf_ocr_model_hide)) }
                OcrModelState.Installed -> TextButton(onDismiss) { Text(stringResource(R.string.action_done)) }
                OcrModelState.Checking -> Unit
            }
        },
        dismissButton = {
            when (state) {
                is OcrModelState.Downloading -> TextButton(onCancel) { Text(stringResource(R.string.action_cancel)) }
                is OcrModelState.NotInstalled, is OcrModelState.Failed -> TextButton(onDismiss) { Text(stringResource(R.string.pdf_ocr_model_later)) }
                else -> Unit
            }
        },
    )
}
