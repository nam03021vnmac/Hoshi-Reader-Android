package moe.antimony.hoshi.features.pdf.reader

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import moe.antimony.hoshi.di.ApplicationScope
import moe.antimony.hoshi.di.IoDispatcher
import moe.antimony.hoshi.epub.BookEntry
import moe.antimony.hoshi.epub.BookRepository
import moe.antimony.hoshi.epub.Bookmark
import moe.antimony.hoshi.epub.ReadingSessions
import moe.antimony.hoshi.features.pdf.engine.PdfDocumentFile
import moe.antimony.hoshi.features.pdf.engine.PdfOutlineEntry
import moe.antimony.hoshi.features.pdf.engine.PdfPageSize
import moe.antimony.hoshi.features.pdf.engine.PdfRegion
import moe.antimony.hoshi.features.pdf.importing.PdfImporter
import moe.antimony.hoshi.features.pdf.ocr.OcrModelStore
import moe.antimony.hoshi.features.pdf.text.PdfInfo
import moe.antimony.hoshi.features.pdf.text.PdfTextLayerProvider
import moe.antimony.hoshi.features.pdf.text.PdfTextLayerStore
import moe.antimony.hoshi.features.pdf.upscale.PageUpscaler
import moe.antimony.hoshi.features.reader.ReaderStatisticsTracker
import moe.antimony.hoshi.navigation.ReaderAutoSyncExportController

internal sealed interface PdfReaderState {
    data object Loading : PdfReaderState
    data class Ready(val session: PdfReaderSession) : PdfReaderState
    data class Failed(val error: Throwable) : PdfReaderState
}

@HiltViewModel
internal class PdfReaderViewModel @Inject constructor(
    private val books: BookRepository,
    private val importer: PdfImporter,
    private val settingsRepository: PdfReaderSettingsRepository,
    private val ocrModels: OcrModelStore,
    private val upscaler: PageUpscaler,
    @param:ApplicationContext private val context: Context,
    @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    @param:ApplicationScope private val appScope: CoroutineScope,
) : ViewModel() {
    private val mutableState = MutableStateFlow<PdfReaderState>(PdfReaderState.Loading)
    val state = mutableState.asStateFlow()
    val settings: StateFlow<PdfReaderSettings?> = settingsRepository.settings.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** A failure that leaves the book open, such as statistics that can't be saved. */
    private val mutableError = MutableStateFlow<Throwable?>(null)
    val error = mutableError.asStateFlow()

    private val saves = ReaderAutoSyncExportController(appScope)
    private var file: PdfDocumentFile? = null
    private var openJob: Job? = null

    /** Opens the book once, later calls keep what's open. */
    fun open(entry: BookEntry) {
        if (openJob != null) return
        openJob = viewModelScope.launch {
            mutableState.value = try {
                PdfReaderState.Ready(load(entry))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w("HoshiPdf", "Unable to open the PDF", error)
                PdfReaderState.Failed(error)
            }
        }
    }

    private suspend fun load(entry: BookEntry): PdfReaderSession {
        val (opened, document) = withContext(ioDispatcher) {
            val pdf = checkNotNull(books.pdfFile(entry)) { "The PDF is missing" }
            PdfDocumentFile.open(pdf) to upscaleDocument(pdf)
        }
        try {
            val prepared = withContext(ioDispatcher) {
                val sizes = pageSizes(opened)
                val store = PdfTextLayerStore(entry.root)
                val saved = store.loadInfo()
                val info = saved?.takeIf { it.pageCount == opened.pageCount }
                    ?: (saved?.resetPages(opened.pageCount) ?: PdfInfo(opened.pageCount)).also(store::saveInfo)
                Triple(sizes, store, info)
            }
            val (sizes, store, info) = prepared
            val sessions = try {
                books.loadSessions(entry.root)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                mutableError.value = error
                null
            }
            val page = books.loadBookmark(entry.root)?.chapterIndex ?: 0
            books.markOpened(entry)
            // Its own scope, the view model ends before the last saves are done
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            val models = PdfOcrModels(settingsRepository.settings.map { it.ocrMode }, ocrModels.states) { OcrPackRecognizer(ocrModels, it) }
            val textLayers = PdfTextLayerProvider(
                scope, PdfDocumentTextSource(opened, sizes), store, ioDispatcher.limitedParallelism(2), info,
                configuration = models.configurations(flowOf(info.ocrPack)).first(),
                onSaveFailed = { mutableError.value = it },
            )
            val upscaling = PdfReaderUpscaling(
                info.upscaleImages, opened.pageCount, scope,
                open = { displayLongSide, onReady -> upscaler.open(document, displayLongSide, PdfDocumentUpscaleSource(opened), onReady) },
                onUrgent = textLayers::holdPrefetch,
                saveEnabled = { value -> textLayers.updateInfo { it.copy(upscaleImages = value) } },
            )
            val session = PdfReaderSession(
                initialEntry = entry,
                document = OpenDocument(opened),
                sizes = sizes,
                textLayers = textLayers,
                ocr = PdfReaderOcr(textLayers, models, scope) { waitUntilCool(context) },
                upscaling = upscaling,
                initialPage = page,
                tracker = sessions?.let { ReaderStatisticsTracker(it, onSaveSessions = { changed -> saveSessions(entry, changed) }) },
                saver = { index, statistics -> save(entry, index, statistics) },
                scope = scope,
                dispatcher = ioDispatcher,
            )
            file = opened
            if (sessions != null) viewModelScope.launch {
                books.statisticsStore.changes.collect { session.applySessions(books.loadSessions(entry.root)) }
            }
            return session
        } catch (error: Throwable) {
            if (file == null) appScope.launch(ioDispatcher) { opened.close() }
            throw error
        }
    }

    private fun pageSizes(document: PdfDocumentFile): List<PdfPageSize> {
        val sizes = List(document.pageCount) { document.pageSize(it) }
        // Damaged pages are shown empty, like their neighbors in size
        val fallback = sizes.firstNotNullOfOrNull { it } ?: PdfPageSize(420f, 595f)
        return sizes.map { it ?: fallback }
    }

    private fun save(entry: BookEntry, page: Int, statistics: ReadingSessions?) = launchSave(entry) {
        val characters = page + 1
        val previous = books.loadBookmark(entry.root)
        if (previous?.chapterIndex != page || previous.characterCount != characters) {
            books.saveBookmark(
                entry.root,
                Bookmark(chapterIndex = page, progress = 0.0, characterCount = characters, lastModified = books.currentAppleReferenceDateSeconds()),
            )
        }
        if (statistics != null) books.saveTrackedSessions(entry.root, statistics)
    }

    private fun saveSessions(entry: BookEntry, sessions: ReadingSessions) =
        launchSave(entry) { books.saveTrackedSessions(entry.root, sessions) }

    private fun launchSave(entry: BookEntry, action: suspend () -> Unit) {
        val job = saves.launchSave {
            // The book can be deleted from another screen while its last save is waiting
            if (!entry.root.isDirectory) return@launchSave
            try {
                action()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                mutableError.value = error
            }
        }
        books.trackReaderSave(entry.root, job)
    }

    fun updateSettings(transform: (PdfReaderSettings) -> PdfReaderSettings) {
        viewModelScope.launch { settingsRepository.update(transform) }
    }

    /** Returns whether the cover was replaced. */
    suspend fun setCover(session: PdfReaderSession, page: Int, region: PdfRegion): Boolean {
        val file = file ?: return false
        return try {
            importer.setCover(session.entry, file, page, region)?.also { session.entry = it } != null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w("HoshiPdf", "Unable to save the cover", error)
            false
        }
    }

    fun dismissError() = mutableError.update { null }

    fun close() {
        (state.value as? PdfReaderState.Ready)?.session?.close { release ->
            appScope.launch {
                release()
                ocrModels.releaseEngine()
            }
        }
    }

    override fun onCleared() = close()

    private class OpenDocument(private val file: PdfDocumentFile) : PdfReaderDocument {
        override val pageCount get() = file.pageCount
        override fun render(tile: PdfTile, bitmap: Bitmap, region: Rect) = file.render(tile.page, bitmap, region, tile.pageWidth, tile.pageHeight)
        override fun outline(): List<PdfOutlineEntry> = file.outline()
        override fun close() = file.close()
    }
}
