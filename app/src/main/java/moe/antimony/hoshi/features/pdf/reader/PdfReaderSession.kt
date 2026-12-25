package moe.antimony.hoshi.features.pdf.reader

import android.graphics.Bitmap
import android.graphics.Rect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import moe.antimony.hoshi.epub.BookEntry
import moe.antimony.hoshi.epub.ReadingSessions
import moe.antimony.hoshi.features.pdf.engine.PdfOutlineEntry
import moe.antimony.hoshi.features.pdf.engine.PdfPageSize
import moe.antimony.hoshi.features.pdf.text.OcrTextLayerBuilder
import moe.antimony.hoshi.features.pdf.text.PdfGlyphRef
import moe.antimony.hoshi.features.pdf.text.PdfPageTextSource
import moe.antimony.hoshi.features.pdf.text.PdfRecognizerMissingException
import moe.antimony.hoshi.features.pdf.text.PdfRect
import moe.antimony.hoshi.features.pdf.text.PdfScanResult
import moe.antimony.hoshi.features.pdf.text.PdfTextLayer
import moe.antimony.hoshi.features.pdf.text.PdfTextLayerProvider
import moe.antimony.hoshi.features.pdf.text.PdfTextRecognizer
import moe.antimony.hoshi.features.pdf.text.PdfTextScanner
import moe.antimony.hoshi.features.pdf.text.pagesAround
import moe.antimony.hoshi.features.reader.ReaderStatisticsState
import moe.antimony.hoshi.features.reader.ReaderStatisticsTracker
import moe.antimony.hoshi.features.reader.shouldAutostartStatistics

/** The parts of an open document the session uses. */
internal interface PdfReaderDocument {
    val pageCount: Int
    fun render(tile: PdfTile, bitmap: Bitmap, region: Rect): Boolean
    fun outline(): List<PdfOutlineEntry>
    fun close()
}

/** Where the session keeps the place and the statistics. Calls return at once and are carried out in order. */
internal fun interface PdfReaderSaver {
    fun save(page: Int, statistics: ReadingSessions?)
}

internal data class PdfScan(val page: Int, val layer: PdfTextLayer, val first: PdfGlyphRef, val result: PdfScanResult)

internal data class PdfStatisticsOptions(val autostartOnOpen: Boolean = false, val autostartOnPageTurn: Boolean = false)

/**
 * One reading of a PDF, from opening to closing the reader. Lives in the view model, so it's the same through
 * rotation, and is used from the main thread.
 */
internal class PdfReaderSession(
    initialEntry: BookEntry,
    val document: PdfReaderDocument,
    val sizes: List<PdfPageSize>,
    val textLayers: PdfTextLayerProvider,
    val ocr: PdfReaderOcr,
    val upscaling: PdfReaderUpscaling,
    initialPage: Int,
    /** Null when the recorded sessions can't be read, so that nothing overwrites them. */
    private val tracker: ReaderStatisticsTracker?,
    private val saver: PdfReaderSaver,
    val scope: CoroutineScope,
    private val dispatcher: CoroutineDispatcher,
) {
    var entry by mutableStateOf(initialEntry)
    val pageCount: Int get() = document.pageCount
    var page by mutableIntStateOf(initialPage.coerceIn(0, document.pageCount - 1))
        private set
    var highlight by mutableStateOf<PdfHighlight?>(null)
        private set

    /** The text of the tapped page takes noticeable time. */
    var isLoadingText by mutableStateOf(false)
        private set
    var statistics by mutableStateOf<ReaderStatisticsState?>(tracker?.state)
        private set
    var outline by mutableStateOf<List<PdfOutlineEntry>?>(null)
        private set
    var statisticsOptions = PdfStatisticsOptions()
    var prefetchPages = PdfReaderSettings.DEFAULT_PREFETCH
        set(value) {
            if (field == value) return
            field = value
            prepareNearbyPages()
        }

    private var current: PdfScan? = null
    private var tapToken = Any()
    private var pendingText: Job? = null
    private var saveJob: Job? = null
    private var tickJob: Job? = null
    private var closed = false
    private var opened = false
    private var resumeTracking = false
    private var stopped = false

    // Characters of the pages turned past, the counter the statistics are measured by
    private var charactersRead = 0

    /** Called when the reader is shown, once per session however often its view is made again. */
    fun start(options: PdfStatisticsOptions, prefetch: Int) {
        statisticsOptions = options
        if (opened) {
            prefetchPages = prefetch
            return
        }
        opened = true
        prefetchPages = prefetch
        prepareNearbyPages()
        ocr.onWholeBookRunning = upscaling::holdPrefetch
        ocr.start(::prepareNearbyPages)
        if (shouldAutostartStatistics(options.autostartOnOpen, entry.metadata.completed)) startTracking()
    }

    private fun prepareNearbyPages() = prepareNearbyPages(forward = true)

    private fun prepareNearbyPages(forward: Boolean) {
        if (closed || !opened || stopped) return
        textLayers.prefetch(page, prefetchPages, forward)
        upscaling.focus(pagesAround(page, prefetchPages, forward))
    }

    // Pages

    fun pageChanged(index: Int, jumped: Boolean) {
        if (index == page || index !in 0 until pageCount || closed) return
        val previous = page
        page = index
        cancelPendingTap()
        clearSelection()
        if (!jumped) {
            if (tracker?.state?.isTracking == false &&
                shouldAutostartStatistics(statisticsOptions.autostartOnPageTurn, entry.metadata.completed)
            ) {
                startTracking()
            } else if (abs(index - previous) <= MAX_TURNED_PAGES) {
                // Turning back takes the characters away again, so paging back and forth doesn't add up
                val characters = (minOf(previous, index) until maxOf(previous, index)).sumOf { textLayers.characterCount(it) ?: 0 }
                charactersRead += if (index > previous) characters else -characters
            }
        }
        updateStatistics()
        prepareNearbyPages(forward = index > previous)
        saveJob?.cancel()
        saveJob = scope.launch {
            delay(SAVE_DELAY_MS)
            save()
        }
    }

    fun loadOutline() {
        if (outline != null) return
        scope.launch { outline = withContext(dispatcher) { document.outline() } }
    }

    /** Saves the place and the statistics so far. */
    fun save() {
        saveJob?.cancel()
        saveJob = null
        if (closed) return
        updateStatistics()
        saver.save(page, tracker?.statisticsForPersistenceOrNull())
    }

    // Lookup

    /**
     * What a tap on a page looks up. Null when there's nothing to look up there, also when the same character is
     * tapped again. Throws [CancellationException] if another tap or a page turn came first, and
     * [PdfRecognizerMissingException] if the page has to be recognized without a model.
     */
    suspend fun scan(tap: PdfPageTap, maxLength: Int, scanNonJapaneseText: Boolean, language: String): PdfScan? {
        val token = Any()
        tapToken = token
        isLoadingText = false
        val layer = textLayers.cachedLayer(tap.page) ?: run {
            val indicator = scope.launch {
                delay(INDICATOR_DELAY_MS)
                if (tapToken === token) isLoadingText = true
            }
            val previous = pendingText
            // Asked for before the previous tap lets go, so that the same page isn't started again
            val text = scope.async(start = CoroutineStart.UNDISPATCHED) { textLayers.layer(tap.page) }
            pendingText = text
            previous?.cancel()
            try {
                text.await()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                throw if (tapToken === token) error else CancellationException("Another tap came first")
            } finally {
                text.cancel()
                indicator.cancel()
                if (tapToken === token) isLoadingText = false
            }
        }
        if (tapToken !== token) throw CancellationException("Another tap came first")
        val previous = current
        clearSelection()
        val first = PdfTextScanner.hitTest(layer, tap.x, tap.y) ?: return null
        if (previous?.page == tap.page && previous.first == first) return null
        val result = PdfTextScanner.scan(layer, first, maxLength, scanNonJapaneseText, language) ?: return null
        return PdfScan(tap.page, layer, first, result)
    }

    /** Marks the first [codePoints] of the text that was found. */
    fun select(scan: PdfScan, codePoints: Int) {
        val text = scan.result.text
        val length = text.offsetByCodePoints(0, codePoints.coerceIn(0, text.codePointCount(0, text.length)))
        current = scan
        highlight = PdfHighlight(scan.page, highlightRects(scan.layer, scan.result.glyphs(length)))
    }

    fun clearSelection() {
        current = null
        highlight = null
    }

    fun cancelPendingTap() {
        tapToken = Any()
        pendingText?.cancel()
        isLoadingText = false
    }

    // Statistics

    fun startTracking() {
        val tracker = tracker ?: return
        tracker.start(charactersRead)
        statistics = tracker.state
        tickJob?.cancel()
        tickJob = scope.launch {
            while (tracker.state.isTracking) {
                delay(1_000)
                updateStatistics()
            }
        }
    }

    fun stopTracking() {
        val tracker = tracker ?: return
        tracker.pause(charactersRead)
        tickJob?.cancel()
        statistics = tracker.state
        save()
    }

    /** Time under a sheet isn't reading time. */
    fun setStatisticsPaused(paused: Boolean) {
        tracker?.setModalPaused(paused, charactersRead)
        statistics = tracker?.state
    }

    fun setStatisticsResetMinutes(minutes: Int) {
        tracker?.resetMinutes = minutes
        statistics = tracker?.state
    }

    fun applySessions(sessions: ReadingSessions) {
        tracker?.applySessions(sessions)
        statistics = tracker?.state
    }

    private fun updateStatistics() {
        val tracker = tracker ?: return
        tracker.update(charactersRead)
        statistics = tracker.state
    }

    // Lifecycle

    fun pause() {
        if (closed) return
        resumeTracking = tracker?.state?.isTracking == true
        if (resumeTracking) stopTracking() else save()
        scope.launch { textLayers.flushInfo() }
    }

    fun resume() {
        if (resumeTracking && !closed) startTracking()
        resumeTracking = false
    }

    /** The models take too much memory and power to go on in the background. Finished pages are saved. */
    fun stop() {
        if (closed || stopped) return
        stopped = true
        ocr.stopWholeBook()
        textLayers.stopPrefetch()
        upscaling.pause()
    }

    fun restart() {
        if (!stopped) return
        stopped = false
        upscaling.resume()
        prepareNearbyPages()
    }

    /** Saves and stops all work. [release] gets what's left to do, which takes until running work has ended. */
    fun close(release: (suspend () -> Unit) -> Unit) {
        if (closed) return
        tracker?.pause(charactersRead)
        save()
        closed = true
        cancelPendingTap()
        clearSelection()
        upscaling.close()
        scope.cancel()
        release {
            textLayers.close()
            withContext(dispatcher) { document.close() }
        }
    }

    private companion object {
        const val SAVE_DELAY_MS = 500L
        const val INDICATOR_DELAY_MS = 150L

        // Fast scrolling can skip a page or two, a longer way is a jump
        const val MAX_TURNED_PAGES = 5
    }
}

/** One rectangle per line, so the marked characters don't show gaps or overlaps. */
internal fun highlightRects(layer: PdfTextLayer, glyphs: List<PdfGlyphRef>): List<PdfRect> =
    glyphs.groupBy { it.line }.map { (line, refs) -> refs.map { layer.lines[line].glyphs[it.glyph].rect }.reduce(PdfRect::union) }

internal class PdfDocumentTextSource(
    private val document: moe.antimony.hoshi.features.pdf.engine.PdfDocumentFile,
    private val sizes: List<PdfPageSize>,
) : PdfPageTextSource {
    override suspend fun embeddedText(pageIndex: Int): PdfTextLayer? = document.embeddedText(pageIndex)

    override suspend fun pageBounds(pageIndex: Int): PdfRect = sizes[pageIndex].let { PdfRect(0f, 0f, it.width, it.height) }

    override suspend fun recognize(pageIndex: Int, recognizer: PdfTextRecognizer): PdfTextLayer {
        val size = sizes[pageIndex]
        val bitmap = document.renderImage(pageIndex, OCR_LONG_SIDE)
            ?: return OcrTextLayerBuilder.layer(emptyList(), pageIndex, recognizer.identifier)
        try {
            val scale = maxOf(bitmap.width, bitmap.height) / maxOf(size.width, size.height)
            return OcrTextLayerBuilder.layer(recognizer.recognize(bitmap), scale, size.height, pageIndex, recognizer.identifier)
        } finally {
            bitmap.recycle()
        }
    }

    private companion object {
        const val OCR_LONG_SIDE = 2048
    }
}
