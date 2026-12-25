package moe.antimony.hoshi.features.pdf.ocr

import android.text.format.Formatter
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import moe.antimony.hoshi.R
import moe.antimony.hoshi.features.settings.SettingsItem
import moe.antimony.hoshi.features.settings.SettingsRemoveButton
import moe.antimony.hoshi.features.settings.SettingsSection
import moe.antimony.hoshi.ui.HoshiLinearProgressIndicator
import moe.antimony.hoshi.ui.asString

@HiltViewModel
internal class OcrModelSettingsViewModel @Inject constructor(private val store: OcrModelStore) : ViewModel() {
    val states = store.states

    fun totalBytes(pack: OcrModelPack) = store.totalBytes(pack)
    fun download(pack: OcrModelPack) = store.download(pack)
    fun cancel(pack: OcrModelPack) = store.cancelDownload(pack)
    fun delete(pack: OcrModelPack) { store.delete(pack) }
}

/** Status, download and removal of every model pack. Downloads continue after leaving the screen. */
@Composable
internal fun OcrModelSettings(modifier: Modifier = Modifier, viewModel: OcrModelSettingsViewModel = hiltViewModel()) {
    val states by viewModel.states.collectAsStateWithLifecycle()
    OcrModelSection(
        states = states,
        totalBytes = viewModel::totalBytes,
        onDownload = viewModel::download,
        onCancel = viewModel::cancel,
        onDelete = viewModel::delete,
        modifier = modifier,
    )
}

@Composable
internal fun OcrModelSection(
    states: Map<OcrModelPack, OcrModelState>,
    totalBytes: (OcrModelPack) -> Long,
    onDownload: (OcrModelPack) -> Unit,
    onCancel: (OcrModelPack) -> Unit,
    onDelete: (OcrModelPack) -> Unit,
    modifier: Modifier = Modifier,
) {
    SettingsSection(
        modifier = modifier,
        title = stringResource(R.string.ocr_models_title),
        footer = stringResource(R.string.ocr_models_footer),
    ) {
        OcrModelPack.entries.forEach { pack ->
            OcrModelRow(
                pack = pack,
                state = states.getValue(pack),
                totalBytes = totalBytes(pack),
                onDownload = { onDownload(pack) },
                onCancel = { onCancel(pack) },
                onDelete = { onDelete(pack) },
            )
        }
    }
}

@Composable
private fun OcrModelRow(
    pack: OcrModelPack,
    state: OcrModelState,
    totalBytes: Long,
    onDownload: () -> Unit,
    onCancel: () -> Unit,
    onDelete: () -> Unit,
) {
    val title = stringResource(pack.titleRes)
    SettingsItem(
        headlineContent = { Text(title) },
        supportingContent = {
            when (state) {
                OcrModelState.Checking -> Text(size(totalBytes))
                is OcrModelState.NotInstalled -> Text(stringResource(R.string.ocr_model_not_installed_format, size(state.downloadBytes)))
                OcrModelState.Installed -> Text(stringResource(R.string.ocr_model_installed_format, size(totalBytes)))
                is OcrModelState.Failed -> Text(state.message.asString(), color = MaterialTheme.colorScheme.error)
                is OcrModelState.Downloading -> Column {
                    Text(stringResource(R.string.ocr_model_downloading_format, (state.progress * 100).toInt()))
                    HoshiLinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                        progress = { state.progress },
                    )
                }
            }
        },
        trailingContent = {
            when (state) {
                OcrModelState.Checking -> Unit
                is OcrModelState.NotInstalled, is OcrModelState.Failed -> IconButton(onClick = onDownload) {
                    Icon(Icons.Rounded.Download, stringResource(R.string.action_download), tint = MaterialTheme.colorScheme.primary)
                }
                is OcrModelState.Downloading -> IconButton(onClick = onCancel) {
                    Icon(Icons.Rounded.Close, stringResource(R.string.action_cancel))
                }
                OcrModelState.Installed -> SettingsRemoveButton(
                    targetKey = pack,
                    confirmationTitle = stringResource(R.string.ocr_model_delete_title_format, title),
                    enabled = true,
                    onConfirm = onDelete,
                )
            }
        },
    )
}

@Composable
private fun size(bytes: Long): String = Formatter.formatShortFileSize(LocalContext.current, bytes)
