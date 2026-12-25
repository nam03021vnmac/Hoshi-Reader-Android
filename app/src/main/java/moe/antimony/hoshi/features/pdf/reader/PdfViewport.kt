package moe.antimony.hoshi.features.pdf.reader

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import moe.antimony.hoshi.features.pdf.engine.PdfPageSize

enum class PdfPageMode { Paged, Continuous }

/** A page on screen, in pixels of the view. */
internal data class PdfPlacedPage(val index: Int, val left: Double, val top: Double, val width: Double, val height: Double) {
    val right: Double get() = left + width
    val bottom: Double get() = top + height
}

/** Where the pages are for a zoom of 1, in which a page (or the column of pages) just fits, and its top left corner. */
internal data class PdfCamera(val zoom: Double, val x: Double, val y: Double)

/**
 * Lays pages out in a view and keeps them in it: a page that covers the view never leaves a gap at its edges,
 * and one that doesn't is centered.
 */
internal class PdfViewport(
    private val sizes: List<PdfPageSize>,
    val mode: PdfPageMode,
    private val rightToLeft: Boolean,
    private val gap: Double,
    initialPage: Int = 0,
) {
    init {
        require(sizes.isNotEmpty()) { "A PDF has at least one page" }
    }

    var width = 0
        private set
    var height = 0
        private set
    var page = initialPage.coerceIn(sizes.indices)
        private set
    var camera = PdfCamera(1.0, 0.0, 0.0)
        private set

    /** How far a page turn has moved to the right. Always 0 in continuous mode. */
    var turn = 0.0
        private set

    // Tops of the pages in a column as wide as the view, and its height
    private var tops = DoubleArray(0)
    private val hasSize get() = width > 0 && height > 0

    val isZoomed: Boolean get() = camera.zoom > 1.01

    fun resize(width: Int, height: Int) {
        if (width == this.width && height == this.height) return
        // The place in the middle of the view stays there
        val anchor = if (hasSize && mode == PdfPageMode.Continuous) centerAnchor() else null
        this.width = width
        this.height = height
        if (!hasSize) return
        turn = 0.0
        if (mode == PdfPageMode.Paged) {
            moveTo(PdfCamera(1.0, 0.0, 0.0))
            return
        }
        tops = DoubleArray(sizes.size + 1)
        sizes.forEachIndexed { index, size -> tops[index + 1] = tops[index] + fittedHeight(size) + gap }
        if (anchor == null) goTo(page) else {
            val (index, fraction) = anchor
            val y = tops[index] + fraction * fittedHeight(sizes[index])
            moveTo(PdfCamera(camera.zoom, camera.x, height / 2.0 - y * camera.zoom))
        }
    }

    private fun centerAnchor(): Pair<Int, Double> {
        val index = pageAtBase((height / 2.0 - camera.y) / camera.zoom)
        return index to (((height / 2.0 - camera.y) / camera.zoom - tops[index]) / fittedHeight(sizes[index])).coerceIn(0.0, 1.0)
    }

    private fun fittedHeight(size: PdfPageSize): Double = width.toDouble() * size.height / size.width

    /** Size at a zoom of 1. */
    fun baseSize(index: Int): Pair<Double, Double> {
        val size = sizes[index]
        if (mode == PdfPageMode.Continuous) return width.toDouble() to fittedHeight(size)
        val scale = min(width / size.width.toDouble(), height / size.height.toDouble())
        return size.width * scale to size.height * scale
    }

    private val contentWidth get() = if (mode == PdfPageMode.Continuous) width.toDouble() else baseSize(page).first
    private val contentHeight get() = if (mode == PdfPageMode.Continuous) tops.last() - gap else baseSize(page).second

    fun clamped(target: PdfCamera): PdfCamera {
        val zoom = target.zoom.coerceIn(1.0, MAX_ZOOM)
        return PdfCamera(zoom, clamp(target.x, contentWidth * zoom, width), clamp(target.y, contentHeight * zoom, height))
    }

    private fun clamp(offset: Double, content: Double, view: Int): Double =
        if (content <= view) (view - content) / 2 else offset.coerceIn(view - content, 0.0)

    fun moveTo(target: PdfCamera) {
        if (!hasSize) return
        camera = clamped(target)
        if (mode == PdfPageMode.Continuous) page = scrolledPage()
    }

    /**
     * Part of the way to [target]. The scale changes at an even rate, and every point of the page moves in a straight
     * line, also where [clamped] would hold an edge. [moveTo] ends it.
     */
    fun glide(start: PdfCamera, target: PdfCamera, fraction: Double) {
        if (!hasSize) return
        val zoom = start.zoom * (target.zoom / start.zoom).pow(fraction)
        val way = if (start.zoom == target.zoom) fraction else (zoom - start.zoom) / (target.zoom - start.zoom)
        camera = PdfCamera(zoom, start.x + (target.x - start.x) * way, start.y + (target.y - start.y) * way)
        if (mode == PdfPageMode.Continuous) page = scrolledPage()
    }

    /** Whether the camera can stay where a [glide] has brought it. */
    val isInPlace: Boolean get() = clamped(camera).let { abs(it.x - camera.x) < 1 && abs(it.y - camera.y) < 1 }

    /** The page in the middle of the view. At the ends of the column that can miss a short first or last page. */
    private fun scrolledPage(): Int {
        val end = height - contentHeight * camera.zoom
        return when {
            end >= 0 -> pageAtBase((height / 2.0 - camera.y) / camera.zoom)
            camera.y <= end + 0.5 -> sizes.lastIndex
            camera.y >= -0.5 -> 0
            else -> pageAtBase((height / 2.0 - camera.y) / camera.zoom)
        }
    }

    /** Moves the content and returns how much of [dx] was left over at the edge. */
    fun pan(dx: Double, dy: Double): Double {
        val before = camera
        moveTo(before.copy(x = before.x + dx, y = before.y + dy))
        return dx - (camera.x - before.x)
    }

    /** The camera after zooming to [zoom] with the content under the point staying put. */
    fun zoomed(zoom: Double, focusX: Double, focusY: Double): PdfCamera {
        val target = zoom.coerceIn(1.0, MAX_ZOOM)
        val factor = target / camera.zoom
        return clamped(PdfCamera(target, focusX - (focusX - camera.x) * factor, focusY - (focusY - camera.y) * factor))
    }

    /** Back to the whole page when zoomed, otherwise until the page fills the view, or twice the size if it does. */
    fun doubleTapTarget(x: Double, y: Double): PdfCamera {
        if (isZoomed) return zoomed(1.0, x, y)
        val fill = max(width / contentWidth, height / contentHeight)
        return zoomed(if (mode == PdfPageMode.Continuous || fill < 1.05) 2.0 else fill, x, y)
    }

    /** Range the camera can fling in, as minimum and maximum of x, then of y. */
    fun flingBounds(): DoubleArray {
        val low = clamped(camera.copy(x = -1e12, y = -1e12))
        val high = clamped(camera.copy(x = 1e12, y = 1e12))
        return doubleArrayOf(low.x, high.x, low.y, high.y)
    }

    fun goTo(index: Int) {
        turn = 0.0
        val target = index.coerceIn(sizes.indices)
        if (mode == PdfPageMode.Paged) {
            page = target
            moveTo(PdfCamera(1.0, 0.0, 0.0))
        } else {
            if (!hasSize) {
                page = target
                return
            }
            val zoom = camera.zoom
            val pageHeight = fittedHeight(sizes[target]) * zoom
            // A page shorter than the view would leave the next one in the middle, so it's centered instead
            val y = if (pageHeight < height) (height - pageHeight) / 2 else 0.0
            moveTo(PdfCamera(zoom, camera.x, y - tops[target] * zoom))
            // At the ends of the column another page can be in the middle, the requested one is still what was asked for
            page = target
        }
    }

    /** The page that a turn to the right (positive) or left uncovers. */
    fun neighbor(turn: Double): Int? {
        if (mode != PdfPageMode.Paged || turn == 0.0) return null
        return (if ((turn > 0) == rightToLeft) page + 1 else page - 1).takeIf { it in sizes.indices }
    }

    fun turnBy(dx: Double) {
        val target = (turn + dx).coerceIn(-turnDistance, turnDistance)
        turn = if (neighbor(target) == null) 0.0 else target
    }

    val turnDistance: Double get() = width + gap

    /** The turn that ends on [index], a neighbor of the current page. */
    fun turnTo(index: Int): Double = if ((index > page) == rightToLeft) turnDistance else -turnDistance

    fun finishTurn() {
        val target = neighbor(turn)
        if (target != null && abs(turn) >= turnDistance / 2) goTo(target) else turn = 0.0
    }

    /** The current page is first. */
    fun visiblePages(margin: Double = 0.0, camera: PdfCamera = this.camera): List<PdfPlacedPage> {
        if (!hasSize) return emptyList()
        if (mode == PdfPageMode.Paged) {
            val (pageWidth, pageHeight) = baseSize(page)
            val current = PdfPlacedPage(page, camera.x + turn, camera.y, pageWidth * camera.zoom, pageHeight * camera.zoom)
            val other = neighbor(turn) ?: return listOf(current)
            val (otherWidth, otherHeight) = baseSize(other)
            val shift = if (turn > 0) turn - turnDistance else turn + turnDistance
            return listOf(
                current,
                PdfPlacedPage(other, (width - otherWidth) / 2 + shift, (height - otherHeight) / 2, otherWidth, otherHeight),
            )
        }
        val first = pageAtBase((-margin - camera.y) / camera.zoom)
        return (first until sizes.size).asSequence()
            .map { place(it, camera) }
            .takeWhile { it.top < height + margin }
            .filter { it.bottom > -margin }
            .sortedBy { abs(it.index - page) }
            .toList()
    }

    private fun place(index: Int, camera: PdfCamera) = PdfPlacedPage(
        index, camera.x, camera.y + tops[index] * camera.zoom, width * camera.zoom, fittedHeight(sizes[index]) * camera.zoom,
    )

    private fun pageAtBase(y: Double): Int {
        val found = tops.binarySearch(y)
        return (if (found >= 0) found else -found - 2).coerceIn(sizes.indices)
    }

    companion object {
        const val MAX_ZOOM = 8.0
    }
}
