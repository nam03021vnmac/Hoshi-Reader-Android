package moe.antimony.hoshi.features.pdf.text

import java.io.IOException
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Where the provider gets page content from. */
interface PdfPageTextSource {
    suspend fun embeddedText(pageIndex: Int): PdfTextLayer?

    suspend fun pageBounds(pageIndex: Int): PdfRect

    /** Renders the page and hands it to [recognizer]. */
    suspend fun recognize(pageIndex: Int, recognizer: PdfTextRecognizer): PdfTextLayer
}

/**
 * Text layers of one open book. Pages with usable text of their own use it, the others are recognized
 * once and cached on disk. Works in [scope] and stops with it.
 */
internal class PdfTextLayerProvider(
    scope: CoroutineScope,
    private val source: PdfPageTextSource,
    private val store: PdfTextLayerStore,
    private val dispatcher: CoroutineDispatcher,
    initialInfo: PdfInfo,
    configuration: PdfOcrConfiguration = PdfOcrConfiguration.Off,
    /** Results that couldn't be saved. They stay usable for as long as they're in memory. */
    private val onSaveFailed: (IOException) -> Unit = {},
) {
    // A failed build belongs to its callers and must not end the reader's scope
    private val scope = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]) + dispatcher)
    private val mutex = Mutex()
    private val writes = Mutex()
    private val cache = LinkedHashMap<Int, PdfTextLayer>(MEMORY_PAGES, 0.75f, true)
    private val inFlight = HashMap<Int, Deferred<PdfTextLayer>>()

    // Bumped when cached layers become invalid, results of builds started before are dropped
    private val generation = AtomicLong()
    private var prefetchJob: Job? = null
    private var infoSaveJob: Job? = null
    private var infoDirty = false

    @Volatile
    var info: PdfInfo = initialInfo
        private set

    @Volatile
    private var configuration = configuration

    suspend fun configure(configuration: PdfOcrConfiguration) = mutex.withLock {
        val changed = configuration != this.configuration
        this.configuration = configuration
        if (changed) invalidate()
    }

    /** Changes the book's own choices, such as [PdfInfo.forceOCR] or [PdfInfo.isManga]. */
    suspend fun updateInfo(transform: (PdfInfo) -> PdfInfo) {
        mutex.withLock {
            val previous = info
            val updated = transform(previous)
            if (updated == previous) return
            info = updated
            infoDirty = true
            if (updated.forceOCR != previous.forceOCR || updated.ocrPages != previous.ocrPages) invalidate()
        }
        flushInfo()
    }

    fun characterCount(pageIndex: Int): Int? = info.pageCharacterCounts.getOrNull(pageIndex)

    suspend fun cachedLayer(pageIndex: Int): PdfTextLayer? = mutex.withLock { cache[pageIndex] }

    /**
     * The page's layer from memory, disk, its own text or the recognizer. Concurrent requests share one build,
     * which goes on when a caller is cancelled. Throws [PdfRecognizerMissingException] if it takes a model
     * that isn't installed.
     */
    suspend fun layer(pageIndex: Int): PdfTextLayer = request(pageIndex, forceOcr = false).await()

    /** Recognizes the page again, even if its embedded text is usable, and keeps that layer from now on. */
    suspend fun rebuildWithOcr(pageIndex: Int): PdfTextLayer {
        if (configuration.recognizer == null) throw PdfRecognizerMissingException()
        val build = mutex.withLock {
            cache.remove(pageIndex)
            inFlight.remove(pageIndex)?.cancel()
            startBuild(pageIndex, forceOcr = true)
        }
        val layer = build.await()
        mutex.withLock {
            info = info.copy(ocrPages = info.ocrPages + pageIndex)
            infoDirty = true
        }
        flushInfo()
        return layer
    }

    private suspend fun request(pageIndex: Int, forceOcr: Boolean): Deferred<PdfTextLayer> = mutex.withLock {
        cache[pageIndex]?.let { return@withLock CompletableDeferred(it) }
        inFlight[pageIndex] ?: startBuild(pageIndex, forceOcr)
    }

    private fun startBuild(pageIndex: Int, forceOcr: Boolean): Deferred<PdfTextLayer> {
        val started = generation.get()
        val configuration = configuration
        lateinit var build: Deferred<PdfTextLayer>
        build = scope.async {
            try {
                val layer = build(pageIndex, forceOcr, configuration)
                mutex.withLock {
                    if (started == generation.get()) {
                        cache[pageIndex] = layer
                        while (cache.size > MEMORY_PAGES) cache.remove(cache.keys.first())
                    }
                }
                layer
            } finally {
                withContext(NonCancellable) {
                    mutex.withLock { if (inFlight[pageIndex] === build) inFlight.remove(pageIndex) }
                }
            }
        }
        inFlight[pageIndex] = build
        return build
    }

    /**
     * Prepares the pages around [pageIndex] one at a time, those ahead first. A new call replaces the previous
     * window. With a [radius] of 0 only the current page's own text is read, so that it counts in statistics.
     */
    fun prefetch(pageIndex: Int, radius: Int, forward: Boolean = true) {
        prefetchJob?.cancel()
        val direction = if (forward) 1 else -1
        val wanted = (listOf(pageIndex) + (1..radius).flatMap { listOf(pageIndex + it * direction, pageIndex - it * direction) })
            .filter { it in 0 until info.pageCount }
        prefetchJob = scope.launch {
            wanted.forEach { index ->
                if (radius == 0 && configuration.recognizer != null && needsRecognizer(index)) return@forEach
                try {
                    layer(index)
                } catch (_: CancellationException) {
                    // A changed configuration cancels builds, only a cancelled prefetch stops here
                    currentCoroutineContext().ensureActive()
                } catch (_: Exception) {
                    // The page reports its error when it's tapped
                }
            }
        }
    }

    private suspend fun needsRecognizer(pageIndex: Int): Boolean =
        embedded(pageIndex, forceOcr = false, configuration) == null && store.loadLayer(pageIndex) == null

    /** Recognizes every page that needs it. Finished pages stay cached, so it can be stopped and resumed. */
    suspend fun recognizeAll(waitUntilReady: suspend () -> Unit = {}, progress: (done: Int, total: Int) -> Unit) {
        if (configuration.recognizer == null) throw PdfRecognizerMissingException()
        repeat(info.pageCount) { index ->
            waitUntilReady()
            while (true) {
                try {
                    layer(index)
                    break
                } catch (_: CancellationException) {
                    // A changed configuration cancels builds, the page is then built with the new one
                    currentCoroutineContext().ensureActive()
                    scope.ensureActive()
                }
            }
            progress(index + 1, info.pageCount)
        }
        flushInfo()
    }

    suspend fun clearMemory() = mutex.withLock { cache.clear() }

    /** Stops all work and writes what's pending. The provider can't be used afterwards. */
    suspend fun close() = withContext(NonCancellable) {
        generation.incrementAndGet()
        checkNotNull(scope.coroutineContext[Job]).cancelAndJoin()
        flushInfo()
    }

    suspend fun flushInfo() {
        val pending = mutex.withLock {
            infoSaveJob = null
            if (!infoDirty) return
            infoDirty = false
            info
        }
        saving { store.saveInfo(pending) }
    }

    private suspend fun saving(write: () -> Unit) = withContext(dispatcher) {
        writes.withLock {
            try {
                write()
            } catch (error: IOException) {
                onSaveFailed(error)
            }
        }
    }

    private fun invalidate() {
        generation.incrementAndGet()
        inFlight.values.forEach { it.cancel() }
        inFlight.clear()
        cache.clear()
    }

    private suspend fun embedded(pageIndex: Int, forceOcr: Boolean, configuration: PdfOcrConfiguration): PdfTextLayer? {
        val info = info
        val preferOcr = info.forceOCR || configuration.mode == PdfOcrMode.Always || pageIndex in info.ocrPages
        if (forceOcr || (configuration.mode != PdfOcrMode.Off && preferOcr)) return null
        return source.embeddedText(pageIndex)?.takeIf {
            EmbeddedTextQuality.isUsable(it, source.pageBounds(pageIndex), acceptSparse = configuration.mode == PdfOcrMode.Off)
        }
    }

    private suspend fun build(pageIndex: Int, forceOcr: Boolean, configuration: PdfOcrConfiguration): PdfTextLayer {
        embedded(pageIndex, forceOcr, configuration)?.let { layer ->
            // Reading it again is cheap, so it isn't written to disk
            record(layer)
            return layer
        }
        if (configuration.mode == PdfOcrMode.Off && !forceOcr) return PdfTextLayer.empty(pageIndex)
        val recognizer = configuration.recognizer
        if (!forceOcr) {
            // Another model's result is still better than nothing until the selected one is installed
            store.loadLayer(pageIndex)?.takeIf { recognizer == null || it.engine == configuration.engineIdentifier }?.let {
                record(it)
                return it
            }
        }
        if (recognizer == null) throw PdfRecognizerMissingException()
        val layer = source.recognize(pageIndex, recognizer)
        currentCoroutineContext().ensureActive()
        saving { store.saveLayer(layer) }
        record(layer)
        return layer
    }

    private suspend fun record(layer: PdfTextLayer) = mutex.withLock {
        val index = layer.pageIndex
        val info = info
        if (index !in info.pageSources.indices) return@withLock
        if (info.pageSources[index] == layer.source && info.pageCharacterCounts[index] == layer.characterCount) return@withLock
        this.info = info.copy(
            pageSources = info.pageSources.toMutableList().also { it[index] = layer.source },
            pageCharacterCounts = info.pageCharacterCounts.toMutableList().also { it[index] = layer.characterCount },
        )
        infoDirty = true
        if (infoSaveJob == null) infoSaveJob = scope.launch {
            delay(INFO_SAVE_DELAY_MS)
            flushInfo()
        }
    }

    private companion object {
        const val MEMORY_PAGES = 12
        const val INFO_SAVE_DELAY_MS = 3_000L
    }
}
