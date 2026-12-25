package moe.antimony.hoshi.features.pdf.reader

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.TimeInterpolator
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.Build
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import android.view.animation.PathInterpolator
import android.widget.OverScroller
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt
import moe.antimony.hoshi.features.pdf.engine.PdfPageSize
import moe.antimony.hoshi.features.pdf.engine.PdfRegion
import moe.antimony.hoshi.features.pdf.text.PdfRect

/** Marked text of a page, in page space. */
internal data class PdfHighlight(val page: Int, val rects: List<PdfRect>)

/** A tap on a page in page space, with the place in the view it was at. */
internal data class PdfPageTap(val page: Int, val x: Float, val y: Float)

internal interface PdfPagesListener {
    /** [page] is null beside the pages. [viewY] is in pixels from the top of the view. */
    fun onTap(page: PdfPageTap?, viewY: Float)
    fun onPageChanged(page: Int)

    /** The reader moved or zoomed the page, what's anchored to it is no longer in place. */
    fun onViewportMoved()

    /** [longSide] is that of a typical page before zooming, in pixels. */
    fun onDisplaySizeChanged(longSide: Int) = Unit
}

/** Shows the pages of a PDF with scrolling, page turns and zooming. */
@SuppressLint("ViewConstructor")
internal class PdfPagesView(
    context: Context,
    private val sizes: List<PdfPageSize>,
    private val renderer: PdfPageRenderer,
) : View(context) {
    var listener: PdfPagesListener? = null

    /** Page turns and zooms jump to their end on E-ink screens. */
    var animate = true
    var highlight: PdfHighlight? = null
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }
    var highlightColor = Color.TRANSPARENT
        set(value) {
            field = value
            invalidate()
        }

    /** Underlines instead of tinting, for screens without colors. */
    var underlineHighlight = false

    /** Off while something above the pages is being used. */
    var gesturesEnabled = true

    private var viewport: PdfViewport? = null
    private var reportedPage = -1
    private val gap = PAGE_GAP_DP * resources.displayMetrics.density
    private val pageGap get() = gap.toDouble()
    private val scroller = OverScroller(context)
    private var animator: ValueAnimator? = null
    private var glide: Glide? = null
    private var scaling = false
    private var suppressTap = false
    private val chromeBlur = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PdfChromeBlur(resources.displayMetrics.density) else null

    /** The pages are blurred behind controls. Before Android 12 they stay sharp. */
    var chromeEdges: PdfChromeEdges? = null
        set(value) {
            if (field == value) return
            field = value
            if (value == null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) chromeBlur?.release()
            invalidate()
        }
    private var turning = false
    // Set when a drag starts with the page already at that edge, so panning a zoomed page doesn't turn it
    private var canTurnRight = false
    private var canTurnLeft = false

    private val imagePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val exactPaint = Paint()
    private val pagePaint = Paint().apply { color = Color.WHITE }
    private val highlightPaint = Paint()
    private val destination = RectF()

    init {
        renderer.onChange = ::invalidate
        isFocusable = false
    }

    val isZoomed: Boolean get() = viewport?.isZoomed == true

    /** Changing the mode keeps the page. */
    fun configure(mode: PdfPageMode, rightToLeft: Boolean, page: Int) {
        stopMotion()
        val previous = viewport
        viewport = PdfViewport(sizes, mode, rightToLeft, pageGap, previous?.page ?: page).also {
            it.resize(width, height)
            reportedPage = it.page
        }
        reportDisplaySize()
        invalidate()
    }

    fun goTo(page: Int) {
        stopMotion()
        viewport?.goTo(page) ?: return
        reportPage()
        invalidate()
    }

    /** Turns or scrolls by one page. Returns false at the end of the book. */
    fun step(forward: Boolean): Boolean {
        val viewport = viewport ?: return false
        stopMotion()
        listener?.onViewportMoved()
        val target = viewport.page + if (forward) 1 else -1
        if (viewport.mode == PdfPageMode.Continuous) {
            val distance = height * CONTINUOUS_STEP
            val before = viewport.camera
            val after = viewport.clamped(before.copy(y = before.y + if (forward) -distance else distance))
            if (after == before) return false
            moveCamera(after)
            return true
        }
        if (target !in sizes.indices) return false
        animateTurn(viewport.turnTo(target))
        return true
    }

    /** Where [rect] of [page] is in the view. Null when the page isn't visible. */
    fun toView(page: Int, rect: PdfRect): RectF? {
        val placed = viewport?.visiblePages()?.firstOrNull { it.index == page } ?: return null
        return toView(placed, rect)
    }

    /** The part of the page under [box], moved onto the page and shrunk to fit it. */
    fun pageRegion(box: RectF): Pair<Int, PdfRegion>? {
        val pages = viewport?.visiblePages().orEmpty()
        val placed = pages.firstOrNull { box.centerX() in it.left..it.right && box.centerY() in it.top..it.bottom }
            ?: pages.minByOrNull { abs((it.top + it.bottom) / 2 - box.centerY()) + abs((it.left + it.right) / 2 - box.centerX()) }
            ?: return null
        return placed.index to fitCoverBox(box.left, box.top, box.right, box.bottom, placed)
    }

    private fun toView(placed: PdfPlacedPage, rect: PdfRect): RectF {
        val size = sizes[placed.index]
        val scaleX = placed.width / size.width
        val scaleY = placed.height / size.height
        return RectF(
            (placed.left + rect.left * scaleX).toFloat(), (placed.bottom - rect.top * scaleY).toFloat(),
            (placed.left + rect.right * scaleX).toFloat(), (placed.bottom - rect.bottom * scaleY).toFloat(),
        )
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        stopMotion()
        renderer.budget = PdfPageRenderer.budgetFor(w, h)
        viewport?.resize(w, h)
        listener?.onViewportMoved()
        reportDisplaySize()
        reportPage()
    }

    override fun onDraw(canvas: Canvas) {
        val viewport = viewport ?: return
        val visible = viewport.visiblePages()
        // While zooming the images on hand are stretched. After a double tap the right ones are drawn meanwhile
        if (glide == null && (!scaling && animator?.isRunning != true || renderer.isIdle)) renderer.want(wantedTiles(viewport, visible))
        val edges = chromeEdges
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && chromeBlur != null && edges != null && canvas.isHardwareAccelerated) {
            chromeBlur.draw(canvas, width, height, edges) { drawPages(it, viewport, visible) }
        } else {
            drawPages(canvas, viewport, visible)
        }
    }

    private fun drawPages(canvas: Canvas, viewport: PdfViewport, visible: List<PdfPlacedPage>) {
        visible.forEach { drawPage(canvas, viewport, it) }
        highlight?.let { highlight ->
            visible.firstOrNull { it.index == highlight.page }?.let { placed -> drawHighlight(canvas, placed, highlight.rects) }
        }
    }

    private fun whole(viewport: PdfViewport, index: Int): PdfTile {
        val (pageWidth, pageHeight) = viewport.baseSize(index)
        return PdfTiles.whole(index, pageWidth, pageHeight, width * height * 2)
    }

    private fun needsTiles(placed: PdfPlacedPage, whole: PdfTile) = placed.width > whole.pageWidth * 1.02

    private fun wantedTiles(viewport: PdfViewport, visible: List<PdfPlacedPage>): List<PdfTile> = buildList {
        visible.forEach { add(whole(viewport, it.index)) }
        visible.forEach { placed ->
            if (needsTiles(placed, whole(viewport, placed.index))) addAll(PdfTiles.visible(placed, width, height))
        }
        // The next page is ready before it's turned to
        listOf(viewport.page + 1, viewport.page - 1).forEach { index ->
            if (index in sizes.indices && visible.none { it.index == index }) add(whole(viewport, index))
        }
    }

    private fun drawPage(canvas: Canvas, viewport: PdfViewport, placed: PdfPlacedPage) {
        destination.set(placed.left.toFloat(), placed.top.toFloat(), placed.right.toFloat(), placed.bottom.toFloat())
        canvas.drawRect(destination, pagePaint)
        val whole = whole(viewport, placed.index)
        val image = renderer[whole] ?: renderer.anyWholePage(placed.index)?.second
        val zoom = glide?.takeIf { it.changesZoom }
        val exact = zoom == null && placed.width.roundToInt() == image?.width
        if (image != null) canvas.drawBitmap(image, null, destination, if (exact) exactPaint else imagePaint)
        if (!needsTiles(placed, whole)) return
        // The sharp images of a zoom come all at once when it ends, not one by one while the page is moving
        val pageWidth = (zoom?.let { viewport.baseSize(placed.index).first * it.target.zoom } ?: placed.width).roundToInt()
        renderer.leftovers(placed.index, pageWidth).forEach { (tile, bitmap) ->
            val scaleX = placed.width / tile.pageWidth
            val scaleY = placed.height / tile.pageHeight
            destination.set(
                (placed.left + tile.left * scaleX).toFloat(), (placed.top + tile.top * scaleY).toFloat(),
                (placed.left + (tile.left + tile.width) * scaleX).toFloat(), (placed.top + (tile.top + tile.height) * scaleY).toFloat(),
            )
            canvas.drawBitmap(bitmap, null, destination, imagePaint)
        }
        if (zoom != null) return
        // Whole pixels, or the tiles show seams
        val left = placed.left.roundToInt().toFloat()
        val top = placed.top.roundToInt().toFloat()
        PdfTiles.visible(placed, width, height).forEach { tile ->
            renderer[tile]?.let { canvas.drawBitmap(it, left + tile.left, top + tile.top, exactPaint) }
        }
    }

    @Suppress("DEPRECATION") // The replacement needs API 30
    private fun Canvas.quickReject(rect: RectF) = quickReject(rect, Canvas.EdgeType.BW)

    private fun drawHighlight(canvas: Canvas, placed: PdfPlacedPage, rects: List<PdfRect>) {
        highlightPaint.color = highlightColor
        rects.forEach { rect ->
            val box = toView(placed, rect)
            if (underlineHighlight) {
                highlightPaint.style = Paint.Style.STROKE
                highlightPaint.strokeWidth = 2 * resources.displayMetrics.density
            } else {
                highlightPaint.style = Paint.Style.FILL
            }
            canvas.drawRect(box, highlightPaint)
        }
    }

    private fun stopMotion() {
        scroller.forceFinished(true)
        animator?.end()
        animator = null
        glide = null
        if (turning) {
            viewport?.finishTurn()
            turning = false
        }
    }

    /** A touch stops the pages where they are, unless they're past an edge on the way. Then they arrive first. */
    private fun holdMotion() {
        val viewport = viewport
        if (glide == null || viewport == null) return stopMotion()
        if (!viewport.isInPlace) return
        animator?.run {
            removeAllListeners()
            cancel()
        }
        animator = null
        glide = null
        viewport.moveTo(viewport.camera)
        reportPage()
        invalidate()
    }

    /** Books can hold a few odd pages, so the middle one counts. */
    private fun reportDisplaySize() {
        val viewport = viewport ?: return
        if (width == 0 || height == 0) return
        val longSides = sizes.indices.map { index -> viewport.baseSize(index).let { max(it.first, it.second) } }.sorted()
        listener?.onDisplaySizeChanged(longSides[longSides.size / 2].roundToInt())
    }

    private fun reportPage() {
        val page = viewport?.page ?: return
        if (page == reportedPage) return
        reportedPage = page
        listener?.onPageChanged(page)
    }

    private fun moveCamera(target: PdfCamera) {
        val viewport = viewport ?: return
        val move = Glide(viewport.camera, target)
        animator?.end()
        if (animate) {
            glide = move
            // What's on screen now stays until the end, the budget could take it otherwise
            val shown = wantedTiles(viewport, viewport.visiblePages()).filter { renderer[it] != null }
            renderer.want((wantedTiles(viewport, viewport.visiblePages(camera = target)) + shown).distinct())
        }
        animate(
            if (move.changesZoom) ZOOM_MS else ANIMATION_MS, if (move.changesZoom) zoomCurve else moveCurve,
            onUpdate = { fraction -> viewport.glide(move.start, target, fraction) },
        ) {
            glide = null
            viewport.moveTo(target)
            reportPage()
        }
    }

    private fun animateTurn(target: Double) {
        val viewport = viewport ?: return
        val start = viewport.turn
        turning = true
        animate(ANIMATION_MS, moveCurve, onUpdate = { fraction -> viewport.turnBy(start + (target - start) * fraction - viewport.turn) }) {
            viewport.turnBy(target - viewport.turn)
            viewport.finishTurn()
            turning = false
            reportPage()
        }
    }

    private fun animate(time: Long, curve: TimeInterpolator, onUpdate: (Double) -> Unit, onEnd: () -> Unit) {
        animator?.end()
        if (!animate) {
            onEnd()
            invalidate()
            return
        }
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = time
            interpolator = curve
            addUpdateListener {
                onUpdate((it.animatedValue as Float).toDouble())
                invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    animator = null
                    onEnd()
                    invalidate()
                }
            })
            start()
        }
    }

    override fun computeScroll() {
        val viewport = viewport ?: return
        if (!scroller.computeScrollOffset()) return
        viewport.moveTo(viewport.camera.copy(x = scroller.currX.toDouble(), y = scroller.currY.toDouble()))
        reportPage()
        postInvalidateOnAnimation()
    }

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        private var doubleTapped = false

        override fun onDown(event: MotionEvent): Boolean {
            // The second touch of a double tap gets here after onDoubleTap, and must not stop the zoom it started
            if (doubleTapped) {
                doubleTapped = false
                return true
            }
            suppressTap = !scroller.isFinished || animator?.isRunning == true
            holdMotion()
            val viewport = viewport ?: return true
            val camera = viewport.camera
            val bounds = viewport.flingBounds()
            canTurnRight = camera.x >= bounds[1] - 1
            canTurnLeft = camera.x <= bounds[0] + 1
            return true
        }

        // Doesn't wait for a second tap, which takes back what the first one opened
        override fun onSingleTapUp(event: MotionEvent): Boolean {
            if (!suppressTap) listener?.onTap(pageTap(event.x, event.y), event.y)
            return true
        }

        override fun onDoubleTap(event: MotionEvent): Boolean {
            doubleTapped = true
            canTurnRight = false
            canTurnLeft = false
            val viewport = viewport ?: return true
            listener?.onViewportMoved()
            moveCamera(viewport.doubleTapTarget(event.x.toDouble(), event.y.toDouble()))
            return true
        }

        override fun onScroll(start: MotionEvent?, current: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
            val viewport = viewport ?: return true
            if (scaling || glide != null) return true
            listener?.onViewportMoved()
            if (viewport.mode == PdfPageMode.Paged && (turning || canStartTurn(start, current, distanceX, distanceY))) {
                turning = true
                viewport.turnBy(-distanceX.toDouble())
            } else {
                viewport.pan(-distanceX.toDouble(), -distanceY.toDouble())
                reportPage()
            }
            invalidate()
            return true
        }

        override fun onFling(start: MotionEvent?, current: MotionEvent, velocityX: Float, velocityY: Float): Boolean {
            val viewport = viewport ?: return true
            if (scaling || glide != null) return true
            if (turning) {
                settleTurn(velocityX)
                return true
            }
            if (!animate) return true
            val bounds = viewport.flingBounds()
            val camera = viewport.camera
            scroller.fling(
                camera.x.roundToInt(), camera.y.roundToInt(), velocityX.roundToInt(), velocityY.roundToInt(),
                bounds[0].roundToInt(), bounds[1].roundToInt(), bounds[2].roundToInt(), bounds[3].roundToInt(),
            )
            postInvalidateOnAnimation()
            return true
        }
    }).apply { setIsLongpressEnabled(false) }

    private fun canStartTurn(start: MotionEvent?, current: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
        val totalX = current.x - (start?.x ?: (current.x + distanceX))
        val totalY = current.y - (start?.y ?: (current.y + distanceY))
        // A zoomed page is moved up and down too, so a turn has to be clearly sideways
        val sideways = abs(totalX) > abs(totalY) * if (isZoomed) 2f else 1f
        return sideways && if (totalX > 0) canTurnRight else canTurnLeft
    }

    private fun settleTurn(velocityX: Float) {
        val viewport = viewport ?: return
        val turn = viewport.turn
        val fast = abs(velocityX) > ViewConfiguration.get(context).scaledMinimumFlingVelocity * 4
        val complete = if (fast) (velocityX > 0) == (turn > 0) else abs(turn) > width * 0.3
        val distance = viewport.turnDistance
        animateTurn(if (!complete || turn == 0.0) 0.0 else if (turn > 0) distance else -distance)
    }

    private val scales = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        private var focusX = 0f
        private var focusY = 0f

        override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
            if (turning || glide != null) return false
            scaling = true
            focusX = detector.focusX
            focusY = detector.focusY
            listener?.onViewportMoved()
            return true
        }

        override fun onScale(detector: ScaleGestureDetector): Boolean {
            val viewport = viewport ?: return true
            val target = viewport.zoomed(viewport.camera.zoom * detector.scaleFactor, detector.focusX.toDouble(), detector.focusY.toDouble())
            viewport.moveTo(target.copy(x = target.x + detector.focusX - focusX, y = target.y + detector.focusY - focusY))
            focusX = detector.focusX
            focusY = detector.focusY
            reportPage()
            invalidate()
            return true
        }

        override fun onScaleEnd(detector: ScaleGestureDetector) {
            scaling = false
            invalidate()
        }
    }).apply { isQuickScaleEnabled = false }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!gesturesEnabled) return false
        scales.onTouchEvent(event)
        val handled = gestures.onTouchEvent(event)
        if (!handled && turning && animator == null &&
            (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL)
        ) settleTurn(0f)
        if (event.actionMasked == MotionEvent.ACTION_CANCEL) scaling = false
        return true
    }

    private fun pageTap(x: Float, y: Float): PdfPageTap? {
        val placed = viewport?.visiblePages()?.firstOrNull { x in it.left..it.right && y in it.top..it.bottom } ?: return null
        val size = sizes[placed.index]
        return PdfPageTap(
            placed.index,
            ((x - placed.left) / placed.width * size.width).toFloat(),
            ((placed.bottom - y) / placed.height * size.height).toFloat(),
        )
    }

    /** The camera on its way after a double tap or a step. */
    private class Glide(val start: PdfCamera, val target: PdfCamera) {
        val changesZoom = abs(target.zoom / start.zoom - 1) > 0.001
    }

    private companion object {
        const val PAGE_GAP_DP = 8f
        const val ANIMATION_MS = 220L
        val moveCurve = DecelerateInterpolator(1.6f)

        // Starts slowly, since closing a popup can take the first frames
        const val ZOOM_MS = 320L
        val zoomCurve = PathInterpolator(0.4f, 0f, 0.2f, 1f)
        const val CONTINUOUS_STEP = 0.9
    }
}

/** Moves a box onto the page and shrinks it to the same shape if it's bigger, so a cover has no blank edges. */
internal fun fitCoverBox(left: Float, top: Float, right: Float, bottom: Float, page: PdfPlacedPage): PdfRegion {
    val boxWidth = (right - left).toDouble()
    val boxHeight = (bottom - top).toDouble()
    val scale = minOf(1.0, page.width / boxWidth, page.height / boxHeight)
    val width = boxWidth * scale
    val height = boxHeight * scale
    val x = ((left + right) / 2.0 - width / 2 - page.left).coerceIn(0.0, page.width - width)
    val y = ((top + bottom) / 2.0 - height / 2 - page.top).coerceIn(0.0, page.height - height)
    return PdfRegion(
        (x / page.width).toFloat(), (y / page.height).toFloat(),
        ((x + width) / page.width).toFloat(), ((y + height) / page.height).toFloat(),
    )
}
