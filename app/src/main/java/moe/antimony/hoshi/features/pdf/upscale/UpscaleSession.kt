package moe.antimony.hoshi.features.pdf.upscale

import java.io.Closeable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope

internal sealed interface UpscaleResult {
    data class Ready(val page: UpscaledPage) : UpscaleResult
    data class NotNeeded(val reason: UpscaleSkipReason) : UpscaleResult

    /** The page stays as it is: the device can't run the model, or the page failed. */
    data class Unavailable(val cause: Throwable?) : UpscaleResult
}

/**
 * Orders the work of one open document. Pages run one at a time, requested ones before those only
 * prefetched. All functions can be called from any thread.
 */
internal class UpscaleSession internal constructor(
    scope: CoroutineScope,
    /** Answers without running the model, or null when the page needs work. */
    private val lookup: suspend (page: Int) -> UpscaleResult?,
    private val process: suspend (page: Int) -> UpscaleResult,
    private val prefetchAllowed: () -> Boolean,
    /** Called from the background for every page that has just been upscaled. */
    private val onReady: (page: Int, image: UpscaledPage) -> Unit = { _, _ -> },
    private val onClose: (UpscaleSession) -> Unit = {},
) : Closeable {
    private class Request(val result: CompletableDeferred<UpscaleResult> = CompletableDeferred(), var waiters: Int = 0)
    private class Active(val page: Int, val job: Deferred<UpscaleResult>)

    private val lock = Any()
    private val requests = LinkedHashMap<Int, Request>()
    private var prefetch = emptyList<Int>()
    private var active: Active? = null
    private var closed = false
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val worker = scope.launch {
        for (signal in wake) while (true) if (!runNext()) break
    }

    /** The result if it takes no work, else null. */
    suspend fun find(page: Int): UpscaleResult? = lookup(page)

    /** Upscales a visible page. Interrupts a prefetched page, but not another visible one. */
    suspend fun upscale(page: Int): UpscaleResult {
        lookup(page)?.let { return it }
        val request = synchronized(lock) {
            if (closed) return UpscaleResult.Unavailable(null)
            requests.getOrPut(page) { Request() }.also { request ->
                request.waiters++
                active?.takeIf { it.page !in requests }?.job?.cancel()
            }
        }
        wake.trySend(Unit)
        try {
            return request.result.await()
        } finally {
            synchronized(lock) {
                if (--request.waiters == 0 && requests[page] === request) {
                    requests -= page
                    active?.takeIf { it.page == page && page !in prefetch }?.job?.cancel()
                }
            }
        }
    }

    /**
     * Prepares [pages] in order when nothing is requested. Replaces the earlier list. A hot device or
     * one short of memory drops the list, so call this again on the next page turn.
     */
    fun prefetch(pages: List<Int>) {
        synchronized(lock) {
            if (closed) return
            prefetch = pages.distinct()
            active?.takeIf { it.page !in prefetch && it.page !in requests }?.job?.cancel()
        }
        wake.trySend(Unit)
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            prefetch = emptyList()
            requests.values.forEach { it.result.complete(UpscaleResult.Unavailable(null)) }
            requests.clear()
        }
        worker.cancel()
        onClose(this)
    }

    /** Returns false when there is nothing left to do. */
    private suspend fun runNext(): Boolean = supervisorScope {
        val allowed = prefetchAllowed()
        val next = synchronized(lock) {
            if (!allowed) prefetch = emptyList()
            val page = requests.keys.firstOrNull() ?: prefetch.firstOrNull() ?: return@supervisorScope false
            Active(page, async(start = CoroutineStart.LAZY) { lookup(page) ?: process(page) }).also { active = it }
        }
        val result = try {
            next.job.await()
        } catch (_: CancellationException) {
            currentCoroutineContext().ensureActive()
            null
        } catch (error: Exception) {
            UpscaleResult.Unavailable(error)
        }
        if (result is UpscaleResult.Ready) onReady(next.page, result.page)
        synchronized(lock) {
            active = null
            // An interrupted page stays in its list and starts over later.
            if (result != null) {
                prefetch = prefetch - next.page
                requests.remove(next.page)?.result?.complete(result)
            }
        }
        true
    }
}
