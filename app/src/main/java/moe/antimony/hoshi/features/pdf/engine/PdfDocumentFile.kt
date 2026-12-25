package moe.antimony.hoshi.features.pdf.engine

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.os.ParcelFileDescriptor
import androidx.core.graphics.createBitmap
import io.legere.pdfiumandroid.api.AlreadyClosedBehavior
import io.legere.pdfiumandroid.api.Bookmark
import io.legere.pdfiumandroid.api.Config
import io.legere.pdfiumandroid.api.PdfPasswordException
import io.legere.pdfiumandroid.core.unlocked.PdfDocumentU
import io.legere.pdfiumandroid.core.unlocked.PdfPageU
import io.legere.pdfiumandroid.core.unlocked.PdfiumCoreU
import java.io.Closeable
import java.io.File
import java.io.IOException
import kotlin.math.max
import kotlin.math.roundToInt
import moe.antimony.hoshi.features.pdf.text.EmbeddedTextExtractor
import moe.antimony.hoshi.features.pdf.text.PdfPageGeometry
import moe.antimony.hoshi.features.pdf.text.PdfRawText
import moe.antimony.hoshi.features.pdf.text.PdfTextLayer

sealed class PdfOpenException(cause: Throwable? = null) : IOException(cause) {
    class Unreadable(cause: Throwable? = null) : PdfOpenException(cause)
    class PasswordProtected : PdfOpenException()
    class Empty : PdfOpenException()
}

data class PdfPageSize(val width: Float, val height: Float)

/** An image on a page. [matrix] places the unit square in user space, in PDF order. */
class PdfPageImage(val width: Int, val height: Int, val isBitonal: Boolean, val matrix: FloatArray)

data class PdfOutlineEntry(val title: String, val depth: Int, val pageIndex: Int?)

/**
 * One open PDF. PDFium keeps global state, so every call of every document runs under the same lock,
 * and callers use a background thread.
 */
class PdfDocumentFile private constructor(
    private val file: File, private var document: PdfDocumentU, val pageCount: Int,
) : Closeable {
    @Volatile
    private var closed = false

    private val loadedPages = mutableSetOf<Int>()
    private val pagesPerOpen = (MAX_LOADED_BYTES * pageCount / max(1L, file.length())).coerceAtLeast(MIN_PAGES_PER_OPEN)

    val title: String? get() = locked { it.getDocumentMeta().title }?.trim()?.ifEmpty { null }
    val author: String? get() = locked { it.getDocumentMeta().author }?.trim()?.ifEmpty { null }

    /** As displayed, in points. Null when the page is damaged. */
    fun pageSize(pageIndex: Int): PdfPageSize? = locked { document ->
        // Whole pixels, so a fine resolution keeps the fractions of a point. Doesn't load the page
        document.getPageSize(pageIndex, SIZE_SCALE * 72).takeIf { it.width > 0 && it.height > 0 }
            ?.let { PdfPageSize(it.width.toFloat() / SIZE_SCALE, it.height.toFloat() / SIZE_SCALE) }
    }

    fun pageGeometry(pageIndex: Int): PdfPageGeometry? = page(pageIndex) { geometry(it) }

    /** Every image the page draws, or null when it can't be read. */
    fun pageImages(pageIndex: Int): List<PdfPageImage>? = page(pageIndex) { PdfiumNative.pageImages(it.pagePtr) }?.let { values ->
        List(values.size / 9) { image ->
            val at = image * 9
            PdfPageImage(values[at].toInt(), values[at + 1].toInt(), isBitonal = values[at + 2].toInt() == 1, values.copyOfRange(at + 3, at + 9))
        }
    }

    fun embeddedText(pageIndex: Int): PdfTextLayer? {
        val (raw, geometry) = page(pageIndex) { page ->
            val geometry = geometry(page) ?: return@page null
            page.openTextPage().use { text ->
                val codePoints = PdfiumNative.textCodePoints(text.pagePtr) ?: return@page null
                val values = PdfiumNative.textGeometry(text.pagePtr) ?: return@page null
                PdfRawText(codePoints, values) to geometry
            }
        } ?: return null
        // The layout work doesn't touch PDFium, rendering can go on meanwhile
        return EmbeddedTextExtractor.extract(raw, geometry, pageIndex)
    }

    /**
     * Draws [region] of the page into [bitmap], which has the size of the region. The region is in pixels of the
     * whole page at [pageWidth] by [pageHeight]. Returns false when the page can't be drawn.
     */
    fun render(pageIndex: Int, bitmap: Bitmap, region: Rect, pageWidth: Int, pageHeight: Int): Boolean = page(pageIndex) { page ->
        page.renderPageBitmap(
            bitmap, -region.left, -region.top, pageWidth, pageHeight,
            renderAnnot = true, canvasColor = Color.WHITE, pageBackgroundColor = Color.WHITE,
        )
        true
    } ?: false

    /** The whole page, or the part of it in [region] as fractions of its size, with a [longSide] in pixels. */
    fun renderImage(pageIndex: Int, longSide: Int, region: PdfRegion = PdfRegion.Full): Bitmap? {
        val size = pageSize(pageIndex) ?: return null
        val scale = longSide / max(size.width * region.width, size.height * region.height)
        val pageWidth = (size.width * scale).roundToInt().coerceAtLeast(1)
        val pageHeight = (size.height * scale).roundToInt().coerceAtLeast(1)
        val left = (region.left * pageWidth).roundToInt().coerceIn(0, pageWidth - 1)
        val top = (region.top * pageHeight).roundToInt().coerceIn(0, pageHeight - 1)
        val rect = Rect(
            left, top,
            (region.right * pageWidth).roundToInt().coerceIn(left + 1, pageWidth),
            (region.bottom * pageHeight).roundToInt().coerceIn(top + 1, pageHeight),
        )
        val bitmap = createBitmap(rect.width(), rect.height())
        if (render(pageIndex, bitmap, rect, pageWidth, pageHeight)) return bitmap
        bitmap.recycle()
        return null
    }

    fun outline(): List<PdfOutlineEntry> {
        val entries = mutableListOf<PdfOutlineEntry>()
        fun add(bookmarks: List<Bookmark>, depth: Int) {
            bookmarks.forEach { bookmark ->
                entries += PdfOutlineEntry(
                    title = bookmark.title.orEmpty().trim(),
                    depth = depth,
                    pageIndex = bookmark.pageIdx.toInt().takeIf { it in 0 until pageCount },
                )
                add(bookmark.children, depth + 1)
            }
        }
        locked { it.getTableOfContents() }?.let { add(it, 0) }
        return entries
    }

    private fun geometry(page: PdfPageU): PdfPageGeometry? = PdfiumNative.pageGeometry(page.pagePtr)?.let {
        PdfPageGeometry(left = it[0], bottom = it[1], right = it[2], top = it[3], quarterTurns = it[4].toInt())
    }?.takeIf { it.width > 0 && it.height > 0 }

    private fun <T : Any> page(pageIndex: Int, block: (PdfPageU) -> T?): T? = locked { document ->
        if (pageIndex !in 0 until pageCount) return@locked null
        val source = if (loadedPages.add(pageIndex) && loadedPages.size > pagesPerOpen) reopen(pageIndex) else document
        source.openPage(pageIndex)?.use(block)
    }

    /** PDFium keeps the images of every page it has read until the document closes, a whole book of scans adds up. */
    private fun reopen(pageIndex: Int): PdfDocumentU {
        loadedPages.clear()
        loadedPages += pageIndex
        val fresh = try {
            openDocument(file)
        } catch (_: PdfOpenException) {
            // The file is gone, the open one can still be read
            return document
        }
        document.close()
        document = fresh
        return fresh
    }

    private inline fun <T : Any> locked(block: (PdfDocumentU) -> T?): T? = synchronized(PdfiumLock) {
        if (closed) null else block(document)
    }

    override fun close() = synchronized(PdfiumLock) {
        if (!closed) {
            closed = true
            document.close()
        }
    }

    companion object {
        private const val SIZE_SCALE = 100

        private const val MAX_LOADED_BYTES = 64L shl 20
        private const val MIN_PAGES_PER_OPEN = 8L

        /** Throws a [PdfOpenException] that says why the file can't be read. */
        fun open(file: File): PdfDocumentFile = synchronized(PdfiumLock) {
            val document = openDocument(file)
            val count = document.getPageCount()
            if (count <= 0) {
                document.close()
                throw PdfOpenException.Empty()
            }
            PdfDocumentFile(file, document, count)
        }

        private fun openDocument(file: File): PdfDocumentU {
            val descriptor = try {
                ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            } catch (error: IOException) {
                throw PdfOpenException.Unreadable(error)
            }
            return try {
                PdfiumLock.core.newDocument(descriptor)
            } catch (_: PdfPasswordException) {
                descriptor.close()
                throw PdfOpenException.PasswordProtected()
            } catch (error: IOException) {
                descriptor.close()
                throw PdfOpenException.Unreadable(error)
            }
        }
    }
}

/** Part of a page as fractions of its displayed size from the top left. */
data class PdfRegion(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val width: Float get() = right - left
    val height: Float get() = bottom - top

    companion object {
        val Full = PdfRegion(0f, 0f, 1f, 1f)
    }
}

internal object PdfiumLock {
    // Parsed pages can hold decoded scans, so only the one on screen and the next are kept
    private const val RETAINED_PAGES = 2

    val core: PdfiumCoreU by lazy {
        PdfiumCoreU(config = Config(alreadyClosedBehavior = AlreadyClosedBehavior.EXCEPTION, pageRetentionCount = RETAINED_PAGES)).also {
            check(PdfiumNative.isReady()) { "The PDFium library is missing functions" }
        }
    }
}
