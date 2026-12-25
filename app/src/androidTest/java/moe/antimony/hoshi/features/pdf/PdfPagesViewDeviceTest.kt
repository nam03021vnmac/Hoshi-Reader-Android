package moe.antimony.hoshi.features.pdf

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.PointF
import android.graphics.RectF
import android.os.Debug
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.graphics.createBitmap
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import moe.antimony.hoshi.features.pdf.engine.PdfDocumentFile
import moe.antimony.hoshi.features.pdf.reader.PdfPageMode
import moe.antimony.hoshi.features.pdf.reader.PdfPageRenderer
import moe.antimony.hoshi.features.pdf.reader.PdfPageTap
import moe.antimony.hoshi.features.pdf.reader.PdfPagesListener
import moe.antimony.hoshi.features.pdf.reader.PdfPagesView
import moe.antimony.hoshi.features.pdf.text.PdfGlyphRef
import moe.antimony.hoshi.features.pdf.text.PdfRect
import moe.antimony.hoshi.features.pdf.text.PdfTextScanner
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** Gestures and drawing of the page view with generated PDFs in its own cache folder. */
class PdfPagesViewDeviceTest {
    @get:Rule val compose = createComposeRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val file = File(instrumentation.targetContext.cacheDir, "pdf-pages-test.pdf")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var document: PdfDocumentFile
    private lateinit var renderer: PdfPageRenderer
    @Volatile private var replacement: Int? = null
    private lateinit var pages: PdfPagesView
    private val taps = mutableListOf<PdfPageTap?>()
    private val turned = mutableListOf<Int>()
    private var moves = 0
    private val drawnWidths = java.util.concurrent.CopyOnWriteArrayList<Int>()

    @Before fun open() {
        instrumentation.context.assets.open("pdf/vertical.pdf").use { input -> file.outputStream().use(input::copyTo) }
        document = PdfDocumentFile.open(file)
        val sizes = List(document.pageCount) { checkNotNull(document.pageSize(it)) }
        renderer = PdfPageRenderer(scope, Dispatchers.IO.limitedParallelism(1)) { tile, bitmap, region ->
            drawnWidths += tile.pageWidth
            replacement?.let {
                bitmap.eraseColor(it)
                true
            } ?: document.render(tile.page, bitmap, region, tile.pageWidth, tile.pageHeight)
        }
        compose.setContent {
            AndroidView(modifier = Modifier.fillMaxSize(), factory = { context ->
                FrameLayout(context).apply {
                    setBackgroundColor(Color.MAGENTA)
                    pages = PdfPagesView(context, sizes, renderer).apply {
                        listener = object : PdfPagesListener {
                            override fun onTap(page: PdfPageTap?, viewY: Float) { taps += page }
                            override fun onPageChanged(page: Int) { turned += page }
                            override fun onViewportMoved() { moves++ }
                        }
                        configure(PdfPageMode.Paged, rightToLeft = true, page = 0)
                    }
                    addView(pages, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                }
            })
        }
        settle()
    }

    @After fun close() {
        instrumentation.runOnMainSync { renderer.close() }
        scope.cancel()
        document.close()
        file.delete()
    }

    private fun settle() {
        compose.waitUntil(20_000) { instrumentation.runOnMain { pages.width > 0 && renderer.isIdle && !pages.isDirty } }
        SystemClock.sleep(400)
        compose.waitUntil(20_000) { instrumentation.runOnMain { renderer.isIdle } }
    }

    private fun <T> android.app.Instrumentation.runOnMain(block: () -> T): T {
        var result: Result<T>? = null
        runOnMainSync { result = runCatching(block) }
        return checkNotNull(result).getOrThrow()
    }

    private fun event(started: Long, action: Int, x: Float, y: Float) = instrumentation.runOnMain {
        val event = MotionEvent.obtain(started, SystemClock.uptimeMillis(), action, x, y, 0)
        (pages.parent as FrameLayout).dispatchTouchEvent(event)
        event.recycle()
    }

    private fun tap(x: Float, y: Float) {
        val started = SystemClock.uptimeMillis()
        event(started, MotionEvent.ACTION_DOWN, x, y)
        SystemClock.sleep(20)
        event(started, MotionEvent.ACTION_UP, x, y)
    }

    private fun drag(fromX: Float, fromY: Float, toX: Float, toY: Float) {
        val started = SystemClock.uptimeMillis()
        event(started, MotionEvent.ACTION_DOWN, fromX, fromY)
        for (step in 1..12) {
            SystemClock.sleep(12)
            event(started, MotionEvent.ACTION_MOVE, fromX + (toX - fromX) * step / 12, fromY + (toY - fromY) * step / 12)
        }
        event(started, MotionEvent.ACTION_UP, toX, toY)
        settle()
    }

    /** Two fingers above and below a point. Android ignores pinches with less than 27 mm between them. */
    private fun pinch(x: Float, y: Float, from: Float, to: Float) {
        val started = SystemClock.uptimeMillis()
        fun fingers(action: Int, distance: Float, count: Int = 2) = instrumentation.runOnMain {
            val properties = Array(count) { MotionEvent.PointerProperties().apply { id = it; toolType = MotionEvent.TOOL_TYPE_FINGER } }
            val places = Array(count) {
                MotionEvent.PointerCoords().apply {
                    this.x = x
                    this.y = y + (if (it == 0) -distance else distance) / 2
                    pressure = 1f
                    size = 1f
                }
            }
            val event = MotionEvent.obtain(
                started, SystemClock.uptimeMillis(), action, count, properties, places, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0,
            )
            (pages.parent as FrameLayout).dispatchTouchEvent(event)
            event.recycle()
        }
        val second = 1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT
        fingers(MotionEvent.ACTION_DOWN, from, count = 1)
        fingers(MotionEvent.ACTION_POINTER_DOWN or second, from)
        for (step in 1..20) {
            SystemClock.sleep(12)
            fingers(MotionEvent.ACTION_MOVE, from + (to - from) * step / 20)
        }
        fingers(MotionEvent.ACTION_POINTER_UP or second, to)
        fingers(MotionEvent.ACTION_UP, to, count = 1)
        settle()
    }

    private fun screenshot(): Bitmap = instrumentation.runOnMain {
        createBitmap(pages.width, pages.height).also { (pages.parent as FrameLayout).draw(Canvas(it)) }
    }

    private fun assertNoBackground(shot: Bitmap) {
        val edges = (0 until shot.width step 3).flatMap { listOf(shot.getPixel(it, 0), shot.getPixel(it, shot.height - 1)) } +
            (0 until shot.height step 3).flatMap { listOf(shot.getPixel(0, it), shot.getPixel(shot.width - 1, it)) }
        assertEquals(0, edges.count { it == Color.MAGENTA })
    }

    @Test fun twoFingersZoomAroundTheirMiddleAndBack() {
        val layer = checkNotNull(document.embeddedText(0))
        // Away from the edges, where the page is held in place
        val middle = PointF(pages.width / 2f, pages.height / 2f)
        val target = layer.lines.flatMapIndexed { line, content -> content.glyphs.indices.map { PdfGlyphRef(line, it) } }
            .filter { !layer.lines[it.line].isRuby }
            .minBy { ref ->
                val place = instrumentation.runOnMain { checkNotNull(pages.toView(0, layer.lines[ref.line].glyphs[ref.glyph].rect)) }
                hypot(place.centerX() - middle.x, place.centerY() - middle.y)
            }
        val glyph = layer.lines[target.line].glyphs[target.glyph].rect
        fun place() = instrumentation.runOnMain { checkNotNull(pages.toView(0, glyph)) }
        val before = place()
        pinch(before.centerX(), before.centerY(), from = 600f, to = 1_400f)
        val zoomed = place()
        val factor = zoomed.width() / before.width()
        // The fingers have to move apart a little before it counts as a pinch
        assertTrue("$factor", factor in 1.8f..2.4f)
        assertEquals(before.centerX(), zoomed.centerX(), before.height())
        assertEquals(before.centerY(), zoomed.centerY(), before.height())
        assertTrue(turned.isEmpty())
        tap(zoomed.centerX(), zoomed.centerY())
        compose.waitUntil(2_000) { taps.isNotEmpty() }
        val tap = checkNotNull(taps.single())
        assertEquals(target, PdfTextScanner.hitTest(layer, tap.x, tap.y))
        pinch(zoomed.centerX(), zoomed.centerY(), from = 1_400f, to = 500f)
        assertEquals("The whole page is the smallest size", before.width(), place().width(), 0.5f)
        assertTrue(turned.isEmpty())
    }

    @Test fun aChangedPageReplacesTheOneOnScreenAlsoWhenZoomed() {
        val x = pages.width / 2f
        val y = pages.height / 2f
        fun color() = screenshot().getPixel(x.toInt(), y.toInt())
        fun change(color: Int) {
            replacement = color
            instrumentation.runOnMain { renderer.redraw(0) }
            settle()
        }
        change(Color.GREEN)
        assertEquals(Color.GREEN, color())
        tap(x, y)
        SystemClock.sleep(60)
        tap(x, y)
        settle()
        change(Color.BLUE)
        assertTrue(instrumentation.runOnMain { pages.isZoomed })
        assertEquals(Color.BLUE, color())
        assertNoBackground(screenshot())
    }

    @Test fun aTapHitsTheCharacterThatIsDrawnThere() {
        val layer = checkNotNull(document.embeddedText(0))
        val line = layer.lines.indexOfFirst { it.text.startsWith("吾輩は猫") }
        val cat = layer.lines[line].glyphs[3].rect
        fun lookUp(): String? {
            val place = instrumentation.runOnMain { checkNotNull(pages.toView(0, cat)) }
            taps.clear()
            tap(place.centerX(), place.centerY())
            compose.waitUntil(2_000) { taps.isNotEmpty() }
            val tap = checkNotNull(taps.single())
            return PdfTextScanner.hitTest(layer, tap.x, tap.y)?.let { PdfTextScanner.scan(layer, it, 16, true)?.text }
        }
        assertEquals(true, lookUp()?.startsWith("猫である"))
        settle()
        val place = instrumentation.runOnMain { checkNotNull(pages.toView(0, cat)) }
        tap(place.centerX(), place.centerY())
        SystemClock.sleep(60)
        tap(place.centerX(), place.centerY())
        settle()
        assertTrue(instrumentation.runOnMain { pages.isZoomed })
        assertEquals(true, lookUp()?.startsWith("猫である"))
    }

    @Test fun aTapIsReportedAtOnceAndASecondOneTakesItBack() {
        val x = pages.width / 2f
        val y = pages.height / 2f
        val before = moves
        tap(x, y)
        assertEquals("Reported when the finger leaves", 1, taps.size)
        assertEquals(before, moves)
        SystemClock.sleep(60)
        tap(x, y)
        assertEquals("The second tap isn't another lookup", 1, taps.size)
        assertEquals("What the first one opened is closed", before + 1, moves)
        settle()
        assertTrue(instrumentation.runOnMain { pages.isZoomed })
    }

    private val wholePage by lazy { checkNotNull(document.pageSize(0)).let { PdfRect(0f, 0f, it.width, it.height) } }

    private fun page() = instrumentation.runOnMain { checkNotNull(pages.toView(0, wholePage)) }

    private fun doubleTap(x: Float, y: Float) {
        tap(x, y)
        SystemClock.sleep(60)
        tap(x, y)
    }

    private fun placesFor(millis: Long): List<RectF> = buildList {
        val end = SystemClock.uptimeMillis() + millis
        while (SystemClock.uptimeMillis() < end) {
            add(page())
            SystemClock.sleep(4)
        }
    }

    @Test fun aDoubleTapZoomsGraduallyAndOnlyDrawsTheFinalSize() {
        val x = pages.width / 2f
        val y = pages.height / 2f
        val fitted = page()
        for (zoomingIn in listOf(true, false)) {
            val start = page()
            drawnWidths.clear()
            doubleTap(x, y)
            val places = placesFor(600)
            settle()
            val end = page()
            val between = places.map { it.width() }.filter { it > minOf(start.width(), end.width()) + 1 && it < maxOf(start.width(), end.width()) - 1 }
            assertTrue("${between.size} sizes on the way", between.distinct().size >= 8)
            places.zipWithNext { a, b -> assertTrue(if (zoomingIn) b.width() >= a.width() else b.width() <= a.width()) }
            places.forEach {
                assertEquals((x - start.left) / start.width(), (x - it.left) / it.width(), 1.5f / it.width())
                assertEquals((y - start.top) / start.height(), (y - it.top) / it.height(), 1.5f / it.height())
            }
            val expected = setOf(fitted.width().roundToInt(), end.width().roundToInt())
            assertTrue("$drawnWidths, not $expected", drawnWidths.all { it in expected })
        }
        assertEquals(fitted, page())
    }

    @Test fun aTouchStopsAZoomWhereItIs() {
        val x = pages.width / 2f
        val y = pages.height / 2f
        val fitted = page()
        doubleTap(x, y)
        SystemClock.sleep(130)
        val touched = SystemClock.uptimeMillis()
        event(touched, MotionEvent.ACTION_DOWN, x, y)
        val stopped = page()
        SystemClock.sleep(400)
        assertEquals(stopped, page())
        event(touched, MotionEvent.ACTION_UP, x, y)
        settle()
        assertEquals("Not a lookup", 1, taps.size)
        assertEquals(stopped, page())
        doubleTap(x, y)
        settle()
        if (page() != fitted) {
            doubleTap(x, y)
            settle()
        }
        assertEquals(fitted, page())
    }

    @Test fun withoutAnimationsADoubleTapZoomsAtOnce() {
        instrumentation.runOnMainSync { pages.animate = false }
        val fitted = page()
        doubleTap(pages.width / 2f, pages.height / 2f)
        val zoomed = page()
        assertTrue(zoomed.width() > fitted.width() * 1.5f)
        settle()
        assertEquals(zoomed, page())
    }

    @Test fun aZoomedPageNeverShowsWhatIsBehindIt() {
        val width = pages.width.toFloat()
        val height = pages.height.toFloat()
        tap(width / 2, height / 2)
        SystemClock.sleep(60)
        tap(width / 2, height / 2)
        settle()
        assertNoBackground(screenshot())
        for ((x, y) in listOf(0.45f to 0.45f, -0.45f to -0.45f, 0.2f to -0.45f)) {
            drag(width / 2, height / 2, width * (0.5f + x), height * (0.5f + y))
            assertNoBackground(screenshot())
        }
    }

    @Test fun pagesTurnToTheRightAndTheHighlightStaysOnItsText() {
        val width = pages.width.toFloat()
        val height = pages.height.toFloat()
        drag(width * 0.8f, height / 2, width * 0.2f, height / 2)
        assertTrue("There's no page before the first", turned.isEmpty())
        drag(width * 0.2f, height / 2, width * 0.8f, height / 2)
        assertEquals(listOf(1), turned)
        drag(width * 0.8f, height / 2, width * 0.2f, height / 2)
        assertEquals(listOf(1, 0), turned)

        val rect = checkNotNull(document.embeddedText(0)).lines.first { it.text.startsWith("吾輩は猫") }.bounds
        instrumentation.runOnMainSync {
            pages.highlightColor = Color.argb(77, 0, 0, 255)
            pages.highlight = moe.antimony.hoshi.features.pdf.reader.PdfHighlight(0, listOf(rect))
        }
        settle()
        fun assertHighlighted() {
            val place = instrumentation.runOnMain { checkNotNull(pages.toView(0, rect)) }
            val shot = screenshot()
            val x = (place.left + 2).toInt().coerceIn(0, shot.width - 1)
            val y = place.centerY().toInt().coerceIn(0, shot.height - 1)
            val pixel = shot.getPixel(x, y)
            assertTrue("%08x".format(pixel), Color.blue(pixel) > Color.red(pixel) + 40)
        }
        assertHighlighted()
        instrumentation.runOnMainSync { pages.configure(PdfPageMode.Continuous, rightToLeft = true, page = 0) }
        settle()
        assertHighlighted()
    }

    @Test fun scrollingThroughABookKeepsMemoryBounded() {
        instrumentation.runOnMainSync { pages.configure(PdfPageMode.Continuous, rightToLeft = true, page = 0) }
        settle()
        repeat(6) { round ->
            for (page in 0 until document.pageCount) {
                instrumentation.runOnMainSync { pages.goTo(page) }
                if (round % 2 == 0) {
                    tap(pages.width / 2f, pages.height / 2f)
                    SystemClock.sleep(60)
                    tap(pages.width / 2f, pages.height / 2f)
                    settle()
                }
            }
        }
        val used = instrumentation.runOnMain { renderer.usedBytes }
        report("Images ${used shr 20} MB of ${renderer.budget shr 20} MB, native heap ${Debug.getNativeHeapAllocatedSize() shr 20} MB")
        assertTrue(used <= renderer.budget)
    }
}
