package moe.antimony.hoshi.features.pdf.upscale

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Bundle
import android.os.Debug
import android.os.PowerManager
import android.view.View
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.core.graphics.createBitmap
import androidx.core.graphics.scale
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.Collections
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.system.measureTimeMillis
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import moe.antimony.hoshi.features.pdf.PageInferenceGate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Opt-in with `-e upscale true`, because it needs a supported GPU. The comparison with the original
 * network reads `page.png` of tools/upscale-model.py from `cache/upscale-device-test/` and writes
 * `actual.png` there.
 */
@RunWith(AndroidJUnit4::class)
class UpscaleDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val arguments = InstrumentationRegistry.getArguments()
    private val root = File(context.cacheDir, "upscale-device-test")
    private val pages = File(root, "pages")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @After fun cleanUp() {
        scope.cancel()
        pages.deleteRecursively()
    }

    @Test fun writesThePageForReferenceComparison() = runBlocking {
        requireDevice()
        val page = checkNotNull(BitmapFactory.decodeFile(File(root, "page.png").path)) { "No fixture in $root" }
        val session = upscaler().open("reference", displayLongSide = 2048, source(page))
        val result = (session.upscale(0) as UpscaleResult.Ready).page
        result.file.copyTo(File(root, "actual.png"), overwrite = true)
        val decoded = checkNotNull(result.decode())
        assertEquals(page.width * 2 to page.height * 2, decoded.width to decoded.height)
        val smaller = checkNotNull(result.decode(maxLongSide = 900))
        assertEquals(900, max(smaller.width, smaller.height))
        session.close()
    }

    @Test fun keepsColoursAndReusesCachedPages() = runBlocking {
        requireDevice()
        val page = createBitmap(501, 333).apply {
            eraseColor(Color.rgb(200, 120, 60))
            Canvas(this).drawCircle(250f, 160f, 90f, Paint().apply { color = Color.rgb(40, 90, 180) })
        }
        val source = source(page)
        val session = upscaler().open("colour", displayLongSide = 1200, source)
        val upscaled = checkNotNull((session.upscale(0) as UpscaleResult.Ready).page.decode())
        assertColor(Color.rgb(200, 120, 60), upscaled.getPixel(20, 20))
        assertColor(Color.rgb(200, 120, 60), upscaled.getPixel(1000, 664))
        assertColor(Color.rgb(40, 90, 180), upscaled.getPixel(500, 320))
        val again = upscaler().open("colour", displayLongSide = 1200, source)
        assertTrue(again.upscale(0) is UpscaleResult.Ready)
        assertEquals(1, source.renders)
        assertEquals(UpscaleResult.NotNeeded(UpscaleSkipReason.SharpEnough), upscaler().open("colour", 501, source).upscale(0))
        session.close()
        again.close()
    }

    @Test fun visiblePageInterruptsPrefetchAndReleaseReloads() = runBlocking {
        requireDevice()
        val source = source(syntheticPage(1000, 1451))
        val upscaler = upscaler()
        val session = upscaler.open("order", displayLongSide = 1764, source)
        session.upscale(0)
        session.prefetch(listOf(1, 2))
        delay(200)
        val visible = async { session.upscale(9) }
        assertTrue(visible.await() is UpscaleResult.Ready)
        assertEquals(listOf(0, 1, 9), source.order.take(3))
        upscaler.release()
        assertTrue(session.upscale(3) is UpscaleResult.Ready)
        session.close()
    }

    /** Arguments: `upscaleBenchmark true`, `upscaleWidth` (1000), `upscalePages` (12), `upscaleAnimate` for frame times. */
    @Test fun benchmark() = runBlocking {
        requireDevice()
        assumeTrue(arguments.getString("upscaleBenchmark") == "true")
        val width = arguments.getString("upscaleWidth", "1000").toInt()
        val page = syntheticPage(width, (width * 1.451).roundToInt())
        val frames = Collections.synchronizedList(mutableListOf<Long>())
        // A visible activity gets the clocks and the competition for the GPU that the reader would.
        val activity = ActivityScenario.launch(ComponentActivity::class.java)
        activity.onActivity {
            it.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            if (arguments.getString("upscaleAnimate") == "true") it.setContentView(AnimatedView(it, frames))
        }
        val power = context.getSystemService(PowerManager::class.java)
        val pixels = IntArray(page.width * page.height).also { page.getPixels(it, 0, page.width, 0, 0, page.width, page.height) }
        delay(500)
        val idle = usedMegabytes()
        lateinit var engine: VulkanTileEngine
        report("load ${measureTimeMillis { engine = VulkanTileEngine.create(context) }} ms")
        frames.clear()
        repeat(arguments.getString("upscalePages", "12").toInt()) { index ->
            val millis = measureTimeMillis { UpscaleTiler.upscale(engine, pixels, page.width, page.height) }
            report("page $index ${page.width}x${page.height} $millis ms, thermal ${power.currentThermalStatus}, headroom ${power.getThermalHeadroom(0)}")
        }
        report("memory MB idle ${idle}, loaded ${usedMegabytes()}")
        if (frames.isNotEmpty()) {
            val sorted = frames.toList().sorted()
            fun percentile(share: Double) = sorted[((sorted.size - 1) * share).toInt()] / 1000.0
            report("${sorted.size} frames, ms: median ${percentile(0.5)}, p95 ${percentile(0.95)}, p99 ${percentile(0.99)}, max ${percentile(1.0)}")
        }
        engine.close()
        val source = source(page)
        val session = upscaler().open("benchmark", displayLongSide = page.height + 1, source)
        repeat(4) { index ->
            lateinit var result: UpscaleResult
            val millis = measureTimeMillis { result = session.upscale(index) }
            val ready = (result as UpscaleResult.Ready).page
            val decoding = measureTimeMillis { assertNotNull(ready.decode(maxLongSide = 1764)) }
            report("whole pipeline $index $millis ms, ${ready.file.length() / 1024} KB, decoding for display $decoding ms")
        }
        session.close()
        activity.close()
    }

    private fun requireDevice() = assumeTrue(arguments.getString("upscale") == "true")

    private fun upscaler() = PageUpscaler(
        UpscaleCache(pages, VulkanTileEngine.MODEL_IDENTIFIER), scope, Dispatchers.IO, PageInferenceGate(), { true },
    ) { VulkanTileEngine.create(context) }

    private fun source(page: Bitmap) = object : UpscalePageSource {
        val order: MutableList<Int> = Collections.synchronizedList(mutableListOf<Int>())
        val renders get() = order.size

        override suspend fun raster(index: Int) = UpscalePageRaster(PageRasterInfo(1.0, 0.0, 1.0), max(page.width, page.height).toDouble())

        override suspend fun render(index: Int, longSide: Int): Bitmap {
            order += index
            return page.scale(page.width * longSide / max(page.width, page.height), page.height * longSide / max(page.width, page.height)).let {
                if (it === page) page.copy(Bitmap.Config.ARGB_8888, false) else it
            }
        }
    }

    /** Line art, text and screentone at the density of a scanned page. */
    private fun syntheticPage(width: Int, height: Int): Bitmap = createBitmap(width, height).apply {
        val canvas = Canvas(this)
        canvas.drawColor(Color.WHITE)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        for (y in height / 2 until height step 6) for (x in 0 until width / 2 step 6) canvas.drawCircle(x + 3f, y + 3f, 1.8f, paint)
        paint.strokeWidth = 2f
        for (offset in 0 until width step 23) canvas.drawLine(offset.toFloat(), 0f, width - offset * 0.7f, height * 0.6f, paint)
        paint.textSize = 24f
        for (line in 1..20) canvas.drawText("日本語の文字と線画 $line", width * 0.55f, height / 2f + line * 34, paint)
    }

    private fun assertColor(expected: Int, actual: Int) {
        val difference = listOf(Color.red(expected) - Color.red(actual), Color.green(expected) - Color.green(actual), Color.blue(expected) - Color.blue(actual))
        assertTrue("${Integer.toHexString(expected)} and ${Integer.toHexString(actual)}", difference.all { abs(it) <= 8 })
    }

    private fun usedMegabytes(): Int = Debug.MemoryInfo().also(Debug::getMemoryInfo).totalPss / 1024

    private fun report(line: String) = instrumentation.sendStatus(0, Bundle().apply { putString("up", line) })

    private class AnimatedView(activity: ComponentActivity, private val frames: MutableList<Long>) : View(activity) {
        private val paint = Paint()
        private var count = 0
        private var last = 0L

        override fun onDraw(canvas: Canvas) {
            val now = System.nanoTime()
            if (last != 0L) frames += (now - last) / 1000
            last = now
            canvas.drawColor(Color.WHITE)
            val left = (count++ * 7 % width).toFloat()
            canvas.drawRect(left, 0f, left + 90, height.toFloat(), paint)
            postInvalidateOnAnimation()
        }
    }
}
