package moe.antimony.hoshi.features.pdf.reader

import android.graphics.Bitmap
import android.graphics.Rect
import androidx.core.graphics.createBitmap
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Part of a page drawn [pageWidth] by [pageHeight] pixels large. */
internal data class PdfTile(val page: Int, val pageWidth: Int, val pageHeight: Int, val left: Int, val top: Int, val width: Int, val height: Int) {
    val isWholePage: Boolean get() = width == pageWidth && height == pageHeight
    val bytes: Long get() = width * height * 4L
}

/** Which images a view needs. The whole page is kept at a bounded size, and parts of it are added when that's too coarse. */
internal object PdfTiles {
    const val TILE = 512

    fun whole(page: Int, width: Double, height: Double, maxPixels: Int): PdfTile {
        val scale = min(1.0, sqrt(maxPixels / (width * height)))
        val pageWidth = (width * scale).roundToInt().coerceAtLeast(1)
        val pageHeight = (height * scale).roundToInt().coerceAtLeast(1)
        return PdfTile(page, pageWidth, pageHeight, 0, 0, pageWidth, pageHeight)
    }

    /** Tiles that cover the visible part of [placed], those in the middle of the view first. */
    fun visible(placed: PdfPlacedPage, viewWidth: Int, viewHeight: Int): List<PdfTile> {
        val pageWidth = placed.width.roundToInt()
        val pageHeight = placed.height.roundToInt()
        if (pageWidth <= 0 || pageHeight <= 0) return emptyList()
        val left = max(0.0, -placed.left)
        val top = max(0.0, -placed.top)
        val right = min(placed.width, viewWidth - placed.left)
        val bottom = min(placed.height, viewHeight - placed.top)
        if (right <= left || bottom <= top) return emptyList()
        val tiles = mutableListOf<PdfTile>()
        for (row in floor(top / TILE).toInt()..(ceil(bottom / TILE).toInt() - 1)) {
            for (column in floor(left / TILE).toInt()..(ceil(right / TILE).toInt() - 1)) {
                val x = column * TILE
                val y = row * TILE
                if (x >= pageWidth || y >= pageHeight) continue
                tiles += PdfTile(placed.index, pageWidth, pageHeight, x, y, min(TILE, pageWidth - x), min(TILE, pageHeight - y))
            }
        }
        val centerX = (left + right) / 2
        val centerY = (top + bottom) / 2
        return tiles.sortedBy {
            val dx = it.left + it.width / 2 - centerX
            val dy = it.top + it.height / 2 - centerY
            dx * dx + dy * dy
        }
    }
}

/** Draws the wanted images one after the other and keeps the latest within a memory budget. Used from the main thread. */
internal class PdfPageRenderer(
    scope: CoroutineScope,
    private val dispatcher: CoroutineDispatcher,
    private val draw: suspend (tile: PdfTile, bitmap: Bitmap, region: Rect) -> Boolean,
) {
    /** Called for every image that's finished. */
    var onChange: () -> Unit = {}
    var budget = MIN_BUDGET

    private val images = LinkedHashMap<PdfTile, Bitmap>(32, 0.75f, true)
    private val failed = HashSet<PdfTile>()

    /** Still shown until they're drawn again. */
    private val outdated = HashSet<PdfTile>()
    private val revisions = HashMap<Int, Int>()
    private var wanted: List<PdfTile> = emptyList()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val worker: Job = scope.launch {
        for (signal in wake) {
            while (true) {
                // Chosen again after each image, so what has left the screen meanwhile isn't drawn
                val tile = wanted.firstOrNull { (it !in images || it in outdated) && it !in failed } ?: break
                val revision = revisions[tile.page]
                val bitmap = withContext(dispatcher) { render(tile) }
                if (bitmap == null) failed += tile else {
                    images[tile] = bitmap
                    // On its way to the GPU before it's drawn, several at once would hold up a frame
                    bitmap.prepareToDraw()
                }
                if (revision == revisions[tile.page]) outdated -= tile
                trim()
                onChange()
            }
        }
    }

    val usedBytes: Long get() = images.keys.sumOf { it.bytes }
    val isIdle: Boolean get() = wanted.all { it in images && it !in outdated || it in failed }

    fun want(tiles: List<PdfTile>) {
        if (tiles == wanted) return
        wanted = tiles
        failed.retainAll(tiles.toSet())
        wake.trySend(Unit)
    }

    /** The page looks different from now on. What's on screen is replaced once the new image is ready. */
    fun redraw(page: Int) {
        revisions.merge(page, 1, Int::plus)
        val keep = wanted.toSet()
        images.keys.removeAll { it.page == page && it !in keep }
        outdated += images.keys.filter { it.page == page }
        wake.trySend(Unit)
    }

    operator fun get(tile: PdfTile): Bitmap? = images[tile]

    /** Parts of a page that were drawn at another zoom, coarse ones first. */
    fun leftovers(page: Int, current: Int): List<Pair<PdfTile, Bitmap>> =
        images.entries.filter { it.key.page == page && !it.key.isWholePage && it.key.pageWidth != current }
            .sortedBy { it.key.pageWidth }.map { it.key to it.value }

    /** An image of the whole page of any size. */
    fun anyWholePage(page: Int): Pair<PdfTile, Bitmap>? =
        images.entries.filter { it.key.page == page && it.key.isWholePage }.maxByOrNull { it.key.pageWidth }?.let { it.key to it.value }

    private suspend fun render(tile: PdfTile): Bitmap? = try {
        val bitmap = createBitmap(tile.width, tile.height)
        val region = Rect(tile.left, tile.top, tile.left + tile.width, tile.top + tile.height)
        bitmap.takeIf { draw(tile, it, region) }
    } catch (_: OutOfMemoryError) {
        null
    }

    private fun trim() {
        var used = usedBytes
        val keep = wanted.toSet()
        val entries = images.entries.iterator()
        // Oldest first. Bitmaps may still be on screen, so the garbage collector frees them
        while (used > budget && entries.hasNext()) {
            val tile = entries.next().key
            if (tile in keep) continue
            entries.remove()
            outdated -= tile
            used -= tile.bytes
        }
    }

    /** Drops everything that isn't on screen. */
    fun trimMemory() {
        images.keys.retainAll(wanted.toSet())
        outdated.retainAll(images.keys)
    }

    fun close() {
        worker.cancel()
        wanted = emptyList()
        images.clear()
    }

    companion object {
        private const val MIN_BUDGET = 64L shl 20
        private const val MAX_BUDGET = 256L shl 20

        /** Enough for the pages around the current one and a zoomed view of it. */
        fun budgetFor(viewWidth: Int, viewHeight: Int): Long = (viewWidth.toLong() * viewHeight * 4 * 7).coerceIn(MIN_BUDGET, MAX_BUDGET)
    }
}
