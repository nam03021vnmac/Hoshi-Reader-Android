package moe.antimony.hoshi.features.pdf.upscale

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.os.Build
import android.os.PowerManager
import androidx.core.graphics.createBitmap
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import moe.antimony.hoshi.di.ApplicationScope
import moe.antimony.hoshi.di.IoDispatcher
import moe.antimony.hoshi.features.pdf.PageInferenceGate

/** The pages of one PDF. Calls come from background threads, one at a time per page. */
internal interface UpscalePageSource {
    /** What the page draws, or null when it can't be read. */
    suspend fun raster(page: Int): UpscalePageRaster?

    /** Draws the whole page on white with [longSide] pixels, or returns null when that fails. */
    suspend fun render(page: Int, longSide: Int): Bitmap?
}

internal class UpscalePageRaster(val info: PageRasterInfo, val longSidePoints: Double)

/**
 * Doubles the resolution of scanned pages with an on-device model and caches the results. One page
 * runs at a time across all documents, and never next to text recognition.
 */
@Singleton
internal class PageUpscaler internal constructor(
    private val cache: UpscaleCache,
    private val scope: CoroutineScope,
    private val dispatcher: CoroutineDispatcher,
    private val gate: PageInferenceGate,
    private val prefetchAllowed: () -> Boolean,
    /** Throws [UpscaleException] when the device can't run the model. */
    private val createEngine: () -> UpscaleTileEngine,
) {
    @Inject
    constructor(
        @ApplicationContext context: Context,
        @ApplicationScope scope: CoroutineScope,
        @IoDispatcher dispatcher: CoroutineDispatcher,
    ) : this(
        cache = UpscaleCache(File(context.cacheDir, "PageUpscale"), VulkanTileEngine.MODEL_IDENTIFIER),
        scope = scope,
        dispatcher = dispatcher,
        gate = PageInferenceGate.shared,
        prefetchAllowed = { devicePrefetchAllowed(context) },
        createEngine = { VulkanTileEngine.create(context) },
    ) {
        context.registerComponentCallbacks(object : ComponentCallbacks2 {
            // Android 14 and later only report the levels after the app leaves the screen.
            override fun onTrimMemory(level: Int) {
                @Suppress("DEPRECATION")
                if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) release()
            }

            @Deprecated("Deprecated in Java")
            override fun onLowMemory() = release()

            override fun onConfigurationChanged(newConfig: Configuration) = Unit
        })
    }

    private val sessions = CopyOnWriteArrayList<UpscaleSession>()

    /** Held for a whole page, also while the page waits for text recognition halfway. */
    private val pageMutex = Mutex()

    // Only used while holding the mutex.
    private var engine: UpscaleTileEngine? = null

    /** Set once the model can't run here, which doesn't change while the app runs. */
    @Volatile private var unsupported: UpscaleException? = null

    /**
     * Starts work on a document and reports finished pages to [onReady] from the background. [document] identifies this exact file, for example by book, size and
     * modification time. [displayLongSide] is how large its pages appear in pixels; open a new session
     * when that changes. Close the session with the reader.
     */
    fun open(
        document: String,
        displayLongSide: Int,
        source: UpscalePageSource,
        onReady: (page: Int, image: UpscaledPage) -> Unit = { _, _ -> },
    ): UpscaleSession {
        val decisions = ConcurrentHashMap<Int, UpscaleDecision>()
        val failures = ConcurrentHashMap<Int, UpscaleResult.Unavailable>()

        suspend fun decide(page: Int): UpscaleDecision? = decisions[page] ?: source.raster(page)?.let {
            UpscalePolicy.decide(it.info, it.longSidePoints, displayLongSide)
        }?.also { decisions[page] = it }

        suspend fun lookup(page: Int): UpscaleResult? = withContext(dispatcher) {
            failures[page]?.let { return@withContext it }
            when (val decision = decide(page)) {
                null -> UpscaleResult.Unavailable(null)
                is UpscaleDecision.Skip -> UpscaleResult.NotNeeded(decision.reason)
                is UpscaleDecision.Upscale -> cache.find(UpscalePageKey(document, page, decision.inputLongSide))
                    ?.let { UpscaleResult.Ready(UpscaledPage(it, dispatcher)) }
                    ?: unsupported?.let { UpscaleResult.Unavailable(it) }
            }
        }

        suspend fun process(page: Int): UpscaleResult = withContext(dispatcher) {
            val decision = decide(page) as UpscaleDecision.Upscale
            try {
                val file = upscale(UpscalePageKey(document, page, decision.inputLongSide), source)
                UpscaleResult.Ready(UpscaledPage(file, dispatcher))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                UpscaleResult.Unavailable(error).also { failures[page] = it }
            } catch (error: OutOfMemoryError) {
                release()
                UpscaleResult.Unavailable(error)
            }
        }

        return UpscaleSession(scope, ::lookup, ::process, prefetchAllowed, onReady) { session ->
            sessions -= session
            if (sessions.isEmpty()) releaseEngine()
        }.also { sessions += it }
    }

    /** Stops prefetching and frees the model. The next requested page loads it again. */
    fun release() {
        sessions.forEach { it.prefetch(emptyList()) }
        releaseEngine()
    }

    /** Deletes the cached pages of a removed book. */
    suspend fun removeDocument(document: String) = withContext(dispatcher) { cache.removeDocument(document) }

    private fun releaseEngine() {
        scope.launch(dispatcher) { pageMutex.withLock { closeEngine() } }
    }

    private suspend fun upscale(key: UpscalePageKey, source: UpscalePageSource): File {
        val bitmap = source.render(key.page, key.inputLongSide) ?: throw UpscaleException("Cannot draw the page")
        val width = bitmap.width
        val height = bitmap.height
        val pixels = IntArray(width * height)
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
        bitmap.recycle()
        val luma = pageMutex.withLock {
            try {
                gate.upscale { handOver -> UpscaleTiler.upscale(loadEngine(), pixels, width, height, handOver) }
            } catch (error: UpscaleException) {
                closeEngine()
                throw error
            }
        }
        return cache.store(key) { output ->
            if (MonochromeGuard.isNeutral(pixels, width, height)) {
                GrayPng.write(luma, width * UpscaleTiler.SCALE, height * UpscaleTiler.SCALE, output)
            } else {
                writeColor(luma, pixels, width, height, output)
            }
        } ?: throw IOException("Cannot store the upscaled page")
    }

    private fun loadEngine(): UpscaleTileEngine = engine ?: try {
        createEngine().also { engine = it }
    } catch (error: UpscaleException) {
        unsupported = error
        throw error
    }

    private fun closeEngine() {
        engine?.close()
        engine = null
    }

    private fun writeColor(luma: ByteArray, pixels: IntArray, width: Int, height: Int, output: OutputStream) {
        val bitmap = createBitmap(width * UpscaleTiler.SCALE, height * UpscaleTiler.SCALE)
        val row = IntArray(bitmap.width)
        for (y in 0 until bitmap.height) {
            MonochromeGuard.restoreColorRow(luma, y, pixels, width, height, row)
            bitmap.setPixels(row, 0, row.size, 0, y, row.size, 1)
        }
        val compressed = bitmap.compress(webp, COLOR_QUALITY, output)
        bitmap.recycle()
        if (!compressed) throw IOException("Cannot encode the upscaled page")
    }

    private companion object {
        const val COLOR_QUALITY = 90

        @Suppress("DEPRECATION")
        val webp = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) Bitmap.CompressFormat.WEBP_LOSSY else Bitmap.CompressFormat.WEBP
    }
}

/** Requested pages always run, but reading ahead waits for a cooler device with memory to spare. */
private fun devicePrefetchAllowed(context: Context): Boolean {
    val memory = ActivityManager.MemoryInfo()
    context.getSystemService(ActivityManager::class.java).getMemoryInfo(memory)
    if (memory.lowMemory) return false
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return true
    return context.getSystemService(PowerManager::class.java).currentThermalStatus < PowerManager.THERMAL_STATUS_SEVERE
}
