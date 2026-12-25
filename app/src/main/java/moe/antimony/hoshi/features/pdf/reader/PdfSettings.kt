package moe.antimony.hoshi.features.pdf.reader

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.launch
import moe.antimony.hoshi.R
import moe.antimony.hoshi.features.pdf.ocr.OcrModelSettings
import moe.antimony.hoshi.features.pdf.text.PdfOcrMode
import moe.antimony.hoshi.features.reader.ReaderBottomPanel
import moe.antimony.hoshi.features.reader.ReaderSheetIntegerSliderRow
import moe.antimony.hoshi.features.settings.SettingsActionRow
import moe.antimony.hoshi.features.settings.SettingsDetailScaffold
import moe.antimony.hoshi.features.settings.SettingsGroupSpacing
import moe.antimony.hoshi.features.settings.SettingsMenuRow
import moe.antimony.hoshi.features.settings.SettingsPageMargin
import moe.antimony.hoshi.features.settings.SettingsPagePadding
import moe.antimony.hoshi.features.settings.SettingsSection
import moe.antimony.hoshi.features.settings.SettingsSwitchRow
import moe.antimony.hoshi.features.settings.rememberSettingsLoader
import moe.antimony.hoshi.ui.HoshiAlertDialog

@HiltViewModel
internal class PdfSettingsViewModel @Inject constructor(private val repository: PdfReaderSettingsRepository) : ViewModel() {
    val settings = repository.settings
    fun update(transform: (PdfReaderSettings) -> PdfReaderSettings) {
        viewModelScope.launch { repository.update(transform) }
    }
}

/** The page in the app's settings. */
@Composable
internal fun PdfSettingsView(onClose: () -> Unit, viewModel: PdfSettingsViewModel = hiltViewModel()) {
    val loader = viewModel.settings.rememberSettingsLoader()
    SettingsDetailScaffold(loader.state, stringResource(R.string.pdf_settings_title), onClose, onRetry = loader.retry) { padding, settings ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(SettingsPagePadding),
            verticalArrangement = Arrangement.spacedBy(SettingsGroupSpacing),
        ) { PdfReadingSettings(settings, viewModel::update) }
    }
}

/** The same settings while reading, together with what applies to this book only. */
@Composable
internal fun PdfSettingsSheet(
    settings: PdfReaderSettings,
    onChange: ((PdfReaderSettings) -> PdfReaderSettings) -> Unit,
    ocr: PdfReaderOcr,
    upscaling: PdfReaderUpscaling,
    onRepeatPage: () -> Unit,
    onForceOcr: (Boolean) -> Unit,
    onUseMangaModel: (Boolean) -> Unit,
    onRecognizeWholeBook: () -> Unit,
    onDismiss: () -> Unit,
) {
    ReaderBottomPanel(onDismiss) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = SettingsPageMargin).padding(bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(SettingsGroupSpacing),
        ) {
            PdfReadingSettings(settings, onChange) {
                SettingsSection(title = stringResource(R.string.pdf_ocr_this_book)) {
                    SettingsSwitchRow(
                        label = stringResource(R.string.pdf_upscale),
                        supportingText = stringResource(if (upscaling.hasFailed) R.string.pdf_upscale_failed else R.string.pdf_upscale_description),
                        checked = upscaling.isEnabled,
                        onCheckedChange = upscaling::enable,
                    )
                    if (settings.ocrMode != PdfOcrMode.Off) PdfBookOcrSettings(ocr, onRepeatPage, onForceOcr, onUseMangaModel, onRecognizeWholeBook)
                }
            }
        }
    }
}

@Composable
private fun PdfReadingSettings(
    settings: PdfReaderSettings,
    onChange: ((PdfReaderSettings) -> PdfReaderSettings) -> Unit,
    bookSettings: @Composable () -> Unit = {},
) {
    SettingsSection(footer = stringResource(R.string.pdf_prefetch_pages_description)) {
        SettingsMenuRow(
            label = stringResource(R.string.pdf_page_mode),
            value = settings.pageMode.label(),
            options = PdfPageMode.entries,
            isSelected = { it == settings.pageMode },
            itemLabel = { it.label() },
        ) { mode -> onChange { it.copy(pageMode = mode) } }
        SettingsSwitchRow(
            label = stringResource(R.string.pdf_right_to_left),
            supportingText = stringResource(R.string.pdf_right_to_left_description),
            checked = settings.rightToLeft,
            enabled = settings.pageMode == PdfPageMode.Paged,
            onCheckedChange = { value -> onChange { it.copy(rightToLeft = value) } },
        )
        SettingsMenuRow(
            label = stringResource(R.string.pdf_ocr_mode),
            value = settings.ocrMode.label(),
            supportingText = settings.ocrMode.description(),
            options = PdfOcrMode.entries,
            isSelected = { it == settings.ocrMode },
            itemLabel = { it.label() },
        ) { mode -> onChange { it.copy(ocrMode = mode) } }
        ReaderSheetIntegerSliderRow(
            label = stringResource(R.string.pdf_prefetch_pages),
            value = settings.prefetchPages,
            range = PdfReaderSettings.PrefetchRange,
            onChange = { change -> onChange { it.copy(prefetchPages = change(it.prefetchPages)) } },
        )
    }
    bookSettings()
    OcrModelSettings()
}

@Composable
private fun PdfBookOcrSettings(
    ocr: PdfReaderOcr,
    onRepeatPage: () -> Unit,
    onForce: (Boolean) -> Unit,
    onUseMangaModel: (Boolean) -> Unit,
    onRecognizeWholeBook: () -> Unit,
) {
    var confirming by remember { mutableStateOf(false) }
    SettingsSwitchRow(
        label = stringResource(R.string.pdf_ocr_force),
        supportingText = stringResource(R.string.pdf_ocr_force_description),
        checked = ocr.isForced,
        onCheckedChange = onForce,
    )
    SettingsSwitchRow(
        label = stringResource(R.string.pdf_ocr_manga),
        supportingText = stringResource(R.string.pdf_ocr_manga_description),
        checked = ocr.isManga,
        onCheckedChange = onUseMangaModel,
    )
    SettingsActionRow(stringResource(R.string.pdf_ocr_repeat_page), enabled = ocr.repeatedPage == null, onClick = onRepeatPage)
    val progress = ocr.wholeBook
    if (progress == null) {
        SettingsActionRow(stringResource(R.string.pdf_ocr_whole_book), onClick = { confirming = true })
    } else {
        SettingsActionRow(
            stringResource(R.string.pdf_ocr_whole_book_stop),
            supportingContent = { Text(stringResource(R.string.pdf_ocr_whole_book_progress, progress.done, progress.total)) },
            onClick = ocr::stopWholeBook,
        )
    }
    if (confirming) HoshiAlertDialog(
        onDismissRequest = { confirming = false },
        title = { Text(stringResource(R.string.pdf_ocr_whole_book)) },
        text = { Text(stringResource(R.string.pdf_ocr_whole_book_message)) },
        confirmButton = {
            TextButton(onClick = {
                confirming = false
                onRecognizeWholeBook()
            }) { Text(stringResource(R.string.pdf_ocr_whole_book_start)) }
        },
        dismissButton = { TextButton(onClick = { confirming = false }) { Text(stringResource(R.string.action_cancel)) } },
    )
}

@Composable
private fun PdfPageMode.label() = stringResource(
    when (this) {
        PdfPageMode.Paged -> R.string.pdf_page_mode_paged
        PdfPageMode.Continuous -> R.string.reader_appearance_continuous
    },
)

@Composable
private fun PdfOcrMode.label() = stringResource(
    when (this) {
        PdfOcrMode.Auto -> R.string.sync_mode_auto
        PdfOcrMode.Always -> R.string.pdf_ocr_mode_always
        PdfOcrMode.Off -> R.string.reader_count_off
    },
)

@Composable
private fun PdfOcrMode.description() = stringResource(
    when (this) {
        PdfOcrMode.Auto -> R.string.pdf_ocr_mode_auto_description
        PdfOcrMode.Always -> R.string.pdf_ocr_mode_always_description
        PdfOcrMode.Off -> R.string.pdf_ocr_mode_off_description
    },
)
