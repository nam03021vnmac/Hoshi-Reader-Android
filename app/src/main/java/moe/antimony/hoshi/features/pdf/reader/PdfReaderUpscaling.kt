package moe.antimony.hoshi.features.pdf.reader

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.max
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import moe.antimony.hoshi.features.pdf.engine.PdfDocumentFile
import moe.antimony.hoshi.features.pdf.upscale.PageRasterScan
import moe.antimony.hoshi.features.pdf.upscale.UpscalePageRaster
import moe.antimony.hoshi.features.pdf.upscale.UpscalePageSource
import moe.antimony.hoshi.features.pdf.upscale.UpscaleResult
import moe.antimony.hoshi.features.pdf.upscale.UpscaleSession
import moe.antimony.hoshi.features.pdf.upscale.UpscaledPage

/**
 * The upscaled pages of one open book. The original is on screen until a page is ready, and stays if it
 * doesn't need upscaling or that fails. Used from the main thread except for [draw].
 */
internal class PdfReaderUpscaling(
    enabled: Boolean,
    private val pageCount: Int,
    private val scope: CoroutineScope,
    /** Starts work for pages shown with this long side in pixels. */
    private val open: (displayLongSide: Int, onReady: (page: Int, image: UpscaledPage) -> Unit) -> UpscaleSession,
    /** Keeps other work off the device while the page on screen is upscaled. */
    private val onUrgent: (Boolean) -> Unit = {},
    private val saveEnabled: suspend (Boolean) -> Unit,
) {
    var isEnabled by mutableStateOf(enabled)
        private set

    /** The page on screen takes noticeable time. */
    var isBusy by mutableStateOf(false)
        private set

    /** The page on screen couldn't be upscaled. */
    var hasFailed by mutableStateOf(false)
        private set

    /** Called for every page that looks different from now on. */
    var onPageChanged: (Int) -> Unit = {}

    private var session: UpscaleSession? = null
    private var displayLongSide = 0
    private var window = emptyList<Int>()
    private var prefetched = emptyList<Int>()
    private var prefetchHeld = false
    private var paused = false
    private var closed = false
    private var work: Job? = null
    private val images: MutableMap<Int, UpscaledPage> = ConcurrentHashMap()
    private val drawing = Mutex()
    private var decoded: Decoded? = null
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)

    private class Decoded(val page: UpscaledPage, val longSide: Int, val bitmap: Bitmap) {
        /** A page that's shown larger than it is only has one size. */
        fun fits(other: Int) = longSide == other || max(bitmap.width, bitmap.height).let { it < longSide && it <= other }
    }

    fun enable(value: Boolean) {
        if (isEnabled == value || closed) return
        isEnabled = value
        scope.launch { saveEnabled(value) }
        if (value) {
            refresh()
        } else {
            closeSession()
            val shown = images.keys.toList()
            images.clear()
            shown.forEach(onPageChanged)
            trimMemory()
        }
    }

    /** How large a fitted page is on screen, in pixels. */
    fun setDisplayLongSide(value: Int) {
        if (value <= 0 || value == displayLongSide) return
        displayLongSide = value
        // The next one is opened first, so the model stays loaded
        session?.let { previous ->
            work?.cancel()
            session = openSession()
            previous.close()
        }
        refresh()
    }

    /** The current page and those around it, in order of importance. */
    fun focus(pages: List<Int>) {
        window = pages.filter { it in 0 until pageCount }
        refresh()
    }

    /** Recognizing the whole book has the device for itself, apart from the page on screen. */
    fun holdPrefetch(value: Boolean) {
        if (prefetchHeld == value) return
        prefetchHeld = value
        refresh()
    }

    fun pause() {
        paused = true
        work?.cancel()
        prefetch(emptyList())
    }

    fun resume() {
        paused = false
        refresh()
    }

    private fun refresh() {
        work?.cancel()
        hasFailed = false
        val pages = window
        val page = pages.firstOrNull() ?: return
        if (!isEnabled || paused || closed || displayLongSide == 0) return
        val session = session ?: openSession().also { session = it }
        // Work on pages left behind ends here, but nothing new starts while pages are still going by
        prefetch(if (prefetchHeld) emptyList() else prefetched.filter { it in pages })
        work = scope.launch {
            // What's saved already is shown without waiting, also on the pages next to this one
            pages.take(NEARBY).forEach { near ->
                if (near !in images) (session.find(near) as? UpscaleResult.Ready)?.let { show(near, it.page) }
            }
            delay(SETTLE_MS)
            if (page !in images) upscale(session, page)
            if (!prefetchHeld) prefetch(pages)
        }
    }

    private suspend fun upscale(session: UpscaleSession, page: Int) = coroutineScope {
        val found = session.find(page)
        val result = if (found != null) found else {
            val indicator = launch {
                delay(INDICATOR_DELAY_MS)
                isBusy = true
            }
            onUrgent(true)
            try {
                session.upscale(page)
            } finally {
                indicator.cancel()
                isBusy = false
                onUrgent(false)
            }
        }
        if (result is UpscaleResult.Ready) show(page, result.page)
        hasFailed = result is UpscaleResult.Unavailable && result.cause != null
    }

    private fun prefetch(pages: List<Int>) {
        prefetched = pages
        session?.prefetch(pages)
    }

    private fun openSession() = open(displayLongSide) { page, image ->
        scope.launch { if (isEnabled && !closed) show(page, image) }
    }

    private fun show(page: Int, image: UpscaledPage) {
        if (images.put(page, image) == null) onPageChanged(page)
    }

    /** Draws like [PdfDocumentFile.render], or returns false when the original has to be drawn. */
    suspend fun draw(tile: PdfTile, bitmap: Bitmap, region: Rect): Boolean {
        val image = images[tile.page] ?: return false
        return drawing.withLock {
            val longSide = max(tile.pageWidth, tile.pageHeight)
            val source = decoded?.takeIf { it.page === image && it.fits(longSide) } ?: run {
                decoded = null
                val decodedPage = image.decode(longSide)
                if (decodedPage == null) {
                    // The system cleared the cache. The page is upscaled again when it's turned to
                    images.remove(tile.page, image)
                    return false
                }
                Decoded(image, longSide, decodedPage).also { decoded = it }
            }
            val canvas = Canvas(bitmap)
            canvas.translate(-region.left.toFloat(), -region.top.toFloat())
            canvas.drawBitmap(source.bitmap, null, Rect(0, 0, tile.pageWidth, tile.pageHeight), paint)
            if (abs(source.bitmap.width - tile.pageWidth) <= 1 && abs(source.bitmap.height - tile.pageHeight) <= 1) {
                // Stretching by a rounded pixel would blur the page
                canvas.drawBitmap(source.bitmap, 0f, 0f, null)
            }
            // Parts of a zoomed page follow each other, the whole page is drawn once
            if (tile.isWholePage) decoded = null
            true
        }
    }

    fun trimMemory() {
        scope.launch { drawing.withLock { decoded = null } }
    }

    fun close() {
        closed = true
        closeSession()
    }

    private fun closeSession() {
        work?.cancel()
        session?.close()
        session = null
    }

    private companion object {
        /** Pages that go by faster than this aren't upscaled. */
        const val SETTLE_MS = 250L
        const val INDICATOR_DELAY_MS = 150L
        const val NEARBY = 3
    }
}

/** Changes whenever the file does. */
internal fun upscaleDocument(file: File) = "${file.path}|${file.length()}|${file.lastModified()}"

internal class PdfDocumentUpscaleSource(private val document: PdfDocumentFile) : UpscalePageSource {
    override suspend fun raster(page: Int): UpscalePageRaster? {
        val geometry = document.pageGeometry(page) ?: return null
        val scan = PageRasterScan(geometry.left.toDouble(), geometry.bottom.toDouble(), geometry.right.toDouble(), geometry.top.toDouble())
        document.pageImages(page).orEmpty().forEach { image ->
            val matrix = DoubleArray(6) { image.matrix[it].toDouble() }
            scan.addImage(
                image.width, image.height, image.isBitonal, matrix[0], matrix[1], matrix[2], matrix[3], matrix[4], matrix[5],
            )
        }
        return UpscalePageRaster(scan.result(), max(geometry.width, geometry.height).toDouble())
    }

    override suspend fun render(page: Int, longSide: Int): Bitmap? = document.renderImage(page, longSide)
}
