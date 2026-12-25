package moe.antimony.hoshi.features.pdf.reader

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import moe.antimony.hoshi.features.pdf.text.PdfOcrMode

data class PdfReaderSettings(
    val pageMode: PdfPageMode = PdfPageMode.Paged,
    /** The next page is to the left, as in Japanese books. */
    val rightToLeft: Boolean = true,
    /** Pages around the current one whose text is prepared. */
    val prefetchPages: Int = DEFAULT_PREFETCH,
    val ocrMode: PdfOcrMode = PdfOcrMode.Auto,
) {
    companion object {
        const val DEFAULT_PREFETCH = 2
        val PrefetchRange = 0..5
    }
}

private val Context.pdfReaderSettingsDataStore by preferencesDataStore(name = "pdf-reader-settings")

internal fun Context.pdfReaderSettingsRepository() = PdfReaderSettingsRepository(pdfReaderSettingsDataStore)

class PdfReaderSettingsRepository(private val dataStore: DataStore<Preferences>) {
    val settings: Flow<PdfReaderSettings> = dataStore.data.map { it.toSettings() }

    suspend fun update(transform: (PdfReaderSettings) -> PdfReaderSettings) {
        dataStore.edit { preferences ->
            val settings = transform(preferences.toSettings())
            preferences[PAGE_MODE] = settings.pageMode.name
            preferences[RIGHT_TO_LEFT] = settings.rightToLeft
            preferences[PREFETCH_PAGES] = settings.prefetchPages
            preferences[OCR_MODE] = settings.ocrMode.name
        }
    }

    private fun Preferences.toSettings() = PdfReaderSettings(
        pageMode = PdfPageMode.entries.firstOrNull { it.name == this[PAGE_MODE] } ?: PdfPageMode.Paged,
        rightToLeft = this[RIGHT_TO_LEFT] ?: true,
        prefetchPages = (this[PREFETCH_PAGES] ?: PdfReaderSettings.DEFAULT_PREFETCH).coerceIn(PdfReaderSettings.PrefetchRange),
        ocrMode = PdfOcrMode.entries.firstOrNull { it.name == this[OCR_MODE] } ?: PdfOcrMode.Auto,
    )

    private companion object {
        val PAGE_MODE = stringPreferencesKey("pageMode")
        val RIGHT_TO_LEFT = booleanPreferencesKey("rightToLeft")
        val PREFETCH_PAGES = intPreferencesKey("prefetchPages")
        val OCR_MODE = stringPreferencesKey("ocrMode")
    }
}
