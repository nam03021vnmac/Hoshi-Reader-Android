package moe.antimony.hoshi.features.pdf.ocr

import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.os.PowerManager
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlin.concurrent.thread
import kotlin.system.measureTimeMillis
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import moe.antimony.hoshi.features.sasayaki.transcription.HttpSasayakiModelTransport
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Opt-in with `-e ocr true`. Reads page images and `packs/<pack id>/{det,rec}.onnx` from
 * `cache/ocr-device-test/` and writes results for tools/ocr-reference.py to `out/<pack id>/`.
 */
@RunWith(AndroidJUnit4::class)
class OcrDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val arguments = InstrumentationRegistry.getArguments()
    private val root = File(context.cacheDir, "ocr-device-test")
    private val images = File(root, "images").listFiles().orEmpty().filter { it.extension == "png" }.sorted()

    @Test fun writesResultsForReferenceComparison() = runBlocking {
        requireFixtures()
        for (pack in packs()) {
            val engine = engine(pack, threads = 4)
            val output = File(root, "out/${pack.id}").apply { mkdirs() }
            for (image in images) {
                val result = engine.recognizeTimed(decode(image))
                assertTrue(image.name, result.lines.isNotEmpty())
                File(output, "${image.nameWithoutExtension}.json").writeText(result.toJson().toString())
            }
            engine.release()
        }
    }

    @Test fun switchesPacksSkipsCancelledPagesAndReloads() = runBlocking {
        requireFixtures()
        val page = decode(images.first())
        val first = engine(OcrModelPack.Standard, threads = 4)
        val second = engine(OcrModelPack.Manga, threads = 4)
        val expected = listOf(first, second).map { it.recognize(page) }
        val pageMillis = measureTimeMillis { second.recognize(page) }

        val elapsed = measureTimeMillis {
            val requests = List(8) { index ->
                async(start = CoroutineStart.UNDISPATCHED) { (if (index % 2 == 0) first else second).recognize(page) }
            }
            requests.drop(2).forEach { it.cancel() }
            assertEquals(expected, requests.take(2).awaitAll())
            requests.forEach { it.join() }
        }
        assertTrue("$elapsed ms for 2 of 8 pages at $pageMillis ms each", elapsed < 6 * pageMillis)

        second.release()
        second.release()
        assertEquals(expected[1], second.recognize(page))
        first.release()
        second.release()
    }

    @Test fun telemetryProviderIsNotInstalled() {
        val providers = context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_PROVIDERS).providers
        assertTrue(providers.orEmpty().none { "onnxruntime" in it.name })
    }

    /** Needs `-e ocrDownload true`: fetches 31 MB from the pinned URLs into a scratch directory. */
    @Test fun downloadsVerifiesUsesAndDeletesAPack() = runBlocking<Unit> {
        requireFixtures()
        assumeTrue(arguments.getString("ocrDownload") == "true")
        val directory = File(root, "download")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        try {
            val store = OcrModelStore(directory, HttpSasayakiModelTransport(), scope, Dispatchers.IO, OcrModelManifest::files) { pack, detector, recognizer ->
                PaddleOcrEngine(pack.engineIdentifier, ocrModelSource(context, pack, detector, recognizer), threads = 4)
            }
            fun state() = store.states.value.getValue(OcrModelPack.Standard)
            withContext(Dispatchers.Main) { store.download(OcrModelPack.Standard) }
            store.states.first { (it.getValue(OcrModelPack.Standard) as? OcrModelState.Downloading)?.let { state -> state.progress > 0.1f } == true }
            withContext(Dispatchers.Main) { store.cancelDownload(OcrModelPack.Standard) }
            store.states.first { it.getValue(OcrModelPack.Standard) is OcrModelState.NotInstalled }
            withContext(Dispatchers.Main) { store.download(OcrModelPack.Standard) }
            store.states.first { it.getValue(OcrModelPack.Standard).let { state -> state is OcrModelState.Installed || state is OcrModelState.Failed } }
            assertEquals(OcrModelState.Installed, state())
            assertTrue(checkNotNull(store.engine(OcrModelPack.Standard)).recognize(decode(images.first())).isNotEmpty())
            store.delete(OcrModelPack.Standard).join()
            assertEquals(OcrModelState.NotInstalled(31_039_890), state())
            assertTrue(directory.list().orEmpty().isEmpty())
        } finally {
            scope.cancel()
            directory.deleteRecursively()
        }
    }

    /** Arguments: `ocrThreads` (2,4), `ocrLimit` (detector input), `ocrPages` per configuration, `ocrPage` (file prefix), `ocrVisible`. */
    @Test fun benchmark() = runBlocking<Unit> {
        requireFixtures()
        assumeTrue(arguments.getString("ocrBenchmark") == "true")
        val threads = arguments.getString("ocrThreads", "2,4").split(',').map(String::toInt)
        val limit = arguments.getString("ocrLimit")?.toInt()
        val count = arguments.getString("ocrPages", "10").toInt()
        val pages = images.filter { it.name.startsWith(arguments.getString("ocrPage", "scan_vertical_dense")) }.map(::decode)
        // A visible activity gets the CPU cores and clocks that the reader would.
        val visible = arguments.getString("ocrVisible", "true") == "true"
        val activity = if (visible) ActivityScenario.launch(ComponentActivity::class.java) else null
        activity?.onActivity { it.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
        val power = context.getSystemService(PowerManager::class.java)
        for (pack in packs()) for (threadCount in threads) {
            Runtime.getRuntime().gc()
            val idle = residentMegabytes()
            val engine = engine(pack, threadCount, limit)
            val peak = PeakMemory()
            repeat(count) { index ->
                var result: OcrResult? = null
                val total = measureTimeMillis { result = engine.recognizeTimed(pages[index % pages.size]) }
                val timings = checkNotNull(result).timings
                report("${pack.id} threads=$threadCount limit=${limit ?: "pack"} page=$index lines=${result.lines.size} load=${timings.loadMillis} " +
                    "det=${timings.detectionMillis} rec=${timings.recognitionMillis} total=$total thermal=${power.currentThermalStatus}")
            }
            val between = residentMegabytes()
            val top = peak.stop()
            engine.release()
            Runtime.getRuntime().gc()
            report("${pack.id} threads=$threadCount memory MB idle=$idle peak=$top loaded=$between released=${residentMegabytes()}")
        }
        activity?.close()
    }

    private fun requireFixtures() {
        assumeTrue(arguments.getString("ocr") == "true")
        assertTrue("No fixtures in $root", images.isNotEmpty())
    }

    private fun packs() = OcrModelPack.entries.filter { arguments.getString("ocrPack", it.id) == it.id }

    private fun engine(pack: OcrModelPack, threads: Int, limit: Int? = null): PaddleOcrEngine {
        val models = File(root, "packs/${pack.id}")
        val source = ocrModelSource(context, pack, File(models, "det.onnx"), File(models, "rec.onnx"))
        return PaddleOcrEngine(pack.engineIdentifier, source, threads, limit)
    }

    private fun decode(file: File): Bitmap = checkNotNull(BitmapFactory.decodeFile(file.path))

    private fun report(line: String) = instrumentation.sendStatus(0, Bundle().apply { putString("ocr", line) })

    private fun OcrResult.toJson() = JSONObject().put("lines", JSONArray(lines.map { line ->
        JSONObject()
            .put("box", line.bounds.toJson())
            .put("vertical", line.isVertical)
            .put("text", line.text)
            .put("confidence", line.confidence.toDouble())
            .put("glyphs", JSONArray(line.glyphs.map { JSONObject().put("c", it.character).put("r", it.rect.toJson()) }))
    }))

    private fun OcrRect.toJson() = JSONArray(listOf(left, top, right, bottom))

    private class PeakMemory {
        @Volatile private var running = true
        @Volatile private var peak = 0L
        private val sampler = thread { while (running) { peak = maxOf(peak, residentMegabytes()); Thread.sleep(10) } }

        fun stop(): Long {
            running = false
            sampler.join()
            return peak
        }
    }

    private companion object {
        fun residentMegabytes(): Long = File("/proc/self/status").readLines()
            .first { it.startsWith("VmRSS:") }.filter(Char::isDigit).toLong() / 1024
    }
}
