package moe.antimony.hoshi.features.pdf.reader

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import moe.antimony.hoshi.R
import moe.antimony.hoshi.features.pdf.engine.PdfOutlineEntry
import moe.antimony.hoshi.features.reader.ReaderBottomPanel
import moe.antimony.hoshi.features.reader.ReaderSheetIntegerSliderRow
import moe.antimony.hoshi.features.reader.ReaderSheetSlider
import moe.antimony.hoshi.features.settings.SettingsGroup
import moe.antimony.hoshi.features.settings.SettingsMenuRow
import moe.antimony.hoshi.features.settings.SettingsSwitchRow
import moe.antimony.hoshi.ui.theme.hoshiSurfaces

/** The outline entry the page belongs to, the last one that starts on or before it. */
internal fun currentOutlineEntry(outline: List<PdfOutlineEntry>, page: Int): Int? =
    outline.indices.filter { index -> outline[index].pageIndex?.let { it <= page } == true }.maxByOrNull { outline[it].pageIndex ?: 0 }

@Composable
internal fun PdfContentsSheet(page: Int, pageCount: Int, outline: List<PdfOutlineEntry>?, onJump: (Int) -> Unit, onDismiss: () -> Unit) {
    ReaderBottomPanel(onDismiss, allowHalfHeight = false) {
        var target by remember { mutableIntStateOf(page) }
        var input by remember { mutableStateOf((page + 1).toString()) }
        Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.pdf_go_to_page), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                    Text(stringResource(R.string.pdf_page_of, target + 1, pageCount), color = hoshiSurfaces.muted)
                }
                OutlinedTextField(
                    value = input,
                    onValueChange = { text ->
                        input = text.filter(Char::isDigit).take(6)
                        input.toIntOrNull()?.takeIf { it in 1..pageCount }?.let { target = it - 1 }
                    },
                    modifier = Modifier.width(96.dp),
                    singleLine = true,
                    isError = input.toIntOrNull()?.let { it in 1..pageCount } != true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Go),
                    keyboardActions = KeyboardActions(onGo = {
                        input.toIntOrNull()?.takeIf { it in 1..pageCount }?.let { onJump(it - 1) }
                    }),
                )
            }
            if (pageCount > 1) ReaderSheetSlider(
                value = target.toFloat(),
                onValueChange = {
                    target = it.roundToInt()
                    input = (target + 1).toString()
                },
                valueRange = 0f..(pageCount - 1).toFloat(),
                onValueChangeFinished = { if (target != page) onJump(target) },
                colors = SliderDefaults.colors(),
            )
        }
        when {
            outline == null -> Unit
            outline.isEmpty() -> Text(
                stringResource(R.string.pdf_no_outline), Modifier.padding(horizontal = 20.dp, vertical = 16.dp), color = hoshiSurfaces.muted,
            )
            else -> {
                val current = remember(outline, page) { currentOutlineEntry(outline, page) }
                val state = rememberLazyListState(initialFirstVisibleItemIndex = ((current ?: 0) - 2).coerceAtLeast(0))
                LazyColumn(Modifier.fillMaxWidth().weight(1f), state) {
                    itemsIndexed(outline) { index, entry ->
                        val entryPage = entry.pageIndex
                        Row(
                            Modifier.fillMaxWidth()
                                .then(if (entryPage != null) Modifier.clickable { onJump(entryPage) } else Modifier)
                                .padding(start = 20.dp + 16.dp * entry.depth.coerceAtMost(6), end = 20.dp, top = 14.dp, bottom = 14.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            val color = if (index == current) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                            Text(
                                entry.title.ifEmpty { "—" }, Modifier.weight(1f), color = color,
                                fontWeight = if (index == current) FontWeight.SemiBold else null,
                                maxLines = 2, overflow = TextOverflow.Ellipsis,
                            )
                            if (entryPage != null) Text((entryPage + 1).toString(), color = hoshiSurfaces.muted)
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun PdfSettingsSheet(settings: PdfReaderSettings, onChange: ((PdfReaderSettings) -> PdfReaderSettings) -> Unit, onDismiss: () -> Unit) {
    ReaderBottomPanel(onDismiss) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 20.dp)) {
            SettingsGroup {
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
                ReaderSheetIntegerSliderRow(
                    label = stringResource(R.string.pdf_prefetch_pages),
                    value = settings.prefetchPages,
                    range = PdfReaderSettings.PrefetchRange,
                    onChange = { change -> onChange { it.copy(prefetchPages = change(it.prefetchPages)) } },
                )
            }
            Text(
                stringResource(R.string.pdf_prefetch_pages_description), Modifier.padding(horizontal = 32.dp),
                style = MaterialTheme.typography.bodySmall, color = hoshiSurfaces.muted,
            )
        }
    }
}

@Composable
private fun PdfPageMode.label() = stringResource(
    when (this) {
        PdfPageMode.Paged -> R.string.pdf_page_mode_paged
        PdfPageMode.Continuous -> R.string.reader_appearance_continuous
    },
)
