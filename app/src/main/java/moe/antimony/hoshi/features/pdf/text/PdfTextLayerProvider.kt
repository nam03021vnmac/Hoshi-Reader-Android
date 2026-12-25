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
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Where the provider gets page content from. */
internal interface PdfPageTextSource {
    suspend fun embeddedText(pageIndex: Int): PdfTextLayer?

    suspend fun pageBounds(pageIndex: Int): PdfRect

    /** Renders the page and hands it to [recognizer]. */
    suspend fun recognize(pageIndex: Int, recognizer: PdfTextRecognizer): PdfTextLayer
}

/**
 * Text layers of one open book. Pages with usable text of their own use it, the others are recognized
 * once and cached on disk. Works in [scope] and stops with it.
 *
 * Recognizing a page takes seconds, so only one is at work and it goes to the page that matters most: a tapped
 * one, the current one, its neighbors and then the rest of the book. The first two interrupt the others. Pages
 * nobody waits for anymore are dropped.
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
    private val inFlight = HashMap<Int, Build>()

    /** The current page and those prepared around it, in order of importance. */
    private var window = emptyList<Int>()

    /** False while pages are still going by. */
    private var settled = false
    private var held = false
    private var recognizing: Turn? = null
    private val waiting = mutableListOf<Turn>()

    /** A page being read, with those waiting for it. Pages in [window] go on without any. */
    private class Build(val page: Int) {
        lateinit var result: Deferred<PdfTextLayer>
        val callers = IntArray(Demand.entries.size)
        fun isWaitedFor(demand: Demand) = callers[demand.ordinal] > 0
    }

    private enum class Demand { Reader, WholeBook }

    private class Turn(val build: Build) {
        val granted = CompletableDeferred<Unit>()
        var work: Job? = null
        var interrupted = false
    }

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
     * which ends with the last of them unless the page is being prepared anyway. Throws
     * [PdfRecognizerMissingException] if it takes a model that isn't installed.
     */
    suspend fun layer(pageIndex: Int): PdfTextLayer = layer(pageIndex, Demand.Reader)

    private suspend fun layer(pageIndex: Int, demand: Demand?): PdfTextLayer = await(demand) {
        cache[pageIndex]?.let { return it }
        inFlight[pageIndex] ?: startBuild(pageIndex, forceOcr = false)
    }

    /** Recognizes the page again, even if its embedded text is usable, and keeps that layer from now on. */
    suspend fun rebuildWithOcr(pageIndex: Int): PdfTextLayer {
        if (configuration.recognizer == null) throw PdfRecognizerMissingException()
        val layer = await(Demand.Reader) {
            cache.remove(pageIndex)
            inFlight.remove(pageIndex)?.result?.cancel()
            startBuild(pageIndex, forceOcr = true)
        }
        mutex.withLock {
            info = info.copy(ocrPages = info.ocrPages + pageIndex)
            infoDirty = true
        }
        flushInfo()
        return layer
    }

    private suspend inline fun await(demand: Demand?, find: () -> Build): PdfTextLayer {
        val build = mutex.withLock {
            find().also {
                if (demand != null) it.callers[demand.ordinal]++
                nextTurn()
            }
        }
        try {
            return build.result.await()
        } finally {
            if (demand != null) withContext(NonCancellable) {
                mutex.withLock {
                    build.callers[demand.ordinal]--
                    dropUnwanted(build)
                    nextTurn()
                }
            }
        }
    }

    private fun startBuild(pageIndex: Int, forceOcr: Boolean): Build {
        val started = generation.get()
        val configuration = configuration
        val build = Build(pageIndex)
        build.result = scope.async {
            try {
                val layer = build(build, forceOcr, configuration)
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

    private fun dropUnwanted(build: Build) {
        if (build.page in window || Demand.entries.any(build::isWaitedFor) || build.result.isCompleted) return
        build.result.cancel()
        if (inFlight[build.page] === build) inFlight.remove(build.page)
    }

    /**
     * Prepares the pages around [pageIndex] one at a time, those ahead first. A new call replaces the previous
     * window. With a [radius] of 0 only the current page's own text is read, so that it counts in statistics.
     */
    fun prefetch(pageIndex: Int, radius: Int, forward: Boolean = true) {
        val wanted = pagesAround(pageIndex, radius, forward).filter { it in 0 until info.pageCount }
        prefetchJob?.cancel()
        prefetchJob = scope.launch {
            replaceWindow(wanted)
            launch {
                delay(SETTLE_MS)
                mutex.withLock {
                    settled = true
                    nextTurn()
                }
            }
            wanted.forEach { index ->
                if (radius == 0 && configuration.recognizer != null && needsRecognizer(index)) return@forEach
                try {
                    layer(index, demand = null)
                } catch (_: CancellationException) {
                    // A changed configuration cancels builds, only a cancelled prefetch stops here
                    currentCoroutineContext().ensureActive()
                } catch (_: Exception) {
                    // The page reports its error when it's tapped
                }
            }
        }
    }

    /** Leaves only what someone waits for, until the next [prefetch]. */
    fun stopPrefetch() {
        prefetchJob?.cancel()
        prefetchJob = scope.launch { replaceWindow(emptyList()) }
    }

    /** While held, only tapped pages and the current one are recognized. */
    fun holdPrefetch(value: Boolean) {
        scope.launch {
            mutex.withLock {
                held = value
                nextTurn()
            }
        }
    }

    private suspend fun replaceWindow(pages: List<Int>) = mutex.withLock {
        // Queued pages are asked for again in the order of the new window
        window = emptyList()
        waiting.map { it.build }.forEach(::dropUnwanted)
        window = pages
        settled = false
        inFlight.values.toList().forEach(::dropUnwanted)
        nextTurn()
    }

    // The recognizer. Everything here runs under the mutex except for recognize().

    private fun rank(build: Build): Int = when {
        build.isWaitedFor(Demand.Reader) -> TAPPED
        held && build.page != window.firstOrNull() -> NOT_YET
        settled && build.page in window -> window.indexOf(build.page) + CURRENT
        build.isWaitedFor(Demand.WholeBook) -> LATER
        else -> NOT_YET
    }

    private fun nextTurn() {
        val next = waiting.minByOrNull { rank(it.build) } ?: return
        val rank = rank(next.build)
        if (rank == NOT_YET) return
        val current = recognizing
        if (current == null) {
            waiting -= next
            recognizing = next
            next.granted.complete(Unit)
        } else if (rank <= CURRENT && rank < rank(current.build)) {
            current.interrupted = true
            current.work?.cancel()
        }
    }

    /** Waits for the page's turn, again if another page interrupts it. */
    private suspend fun recognize(build: Build, recognizer: PdfTextRecognizer): PdfTextLayer {
        while (true) {
            val turn = Turn(build)
            try {
                mutex.withLock {
                    waiting += turn
                    nextTurn()
                }
                turn.granted.await()
                return coroutineScope {
                    val work = async { source.recognize(build.page, recognizer) }
                    mutex.withLock {
                        turn.work = work
                        if (turn.interrupted) work.cancel()
                    }
                    work.await()
                }
            } catch (cancelled: CancellationException) {
                currentCoroutineContext().ensureActive()
                if (!turn.interrupted) throw cancelled
            } finally {
                withContext(NonCancellable) {
                    mutex.withLock {
                        waiting -= turn
                        if (recognizing === turn) recognizing = null
                        nextTurn()
                    }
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
                    layer(index, Demand.WholeBook)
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
        inFlight.values.forEach { it.result.cancel() }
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

    private suspend fun build(build: Build, forceOcr: Boolean, configuration: PdfOcrConfiguration): PdfTextLayer {
        val pageIndex = build.page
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
        val layer = recognize(build, recognizer)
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

        /** Pages that go by faster than this aren't recognized. */
        const val SETTLE_MS = 300L

        const val TAPPED = 0
        const val CURRENT = 1
        const val LATER = 1_000
        const val NOT_YET = 1_001
    }
}

/** [page] and those around it, the closest first. */
internal fun pagesAround(page: Int, radius: Int, forward: Boolean): List<Int> {
    val direction = if (forward) 1 else -1
    return listOf(page) + (1..radius).flatMap { listOf(page + it * direction, page - it * direction) }
}
