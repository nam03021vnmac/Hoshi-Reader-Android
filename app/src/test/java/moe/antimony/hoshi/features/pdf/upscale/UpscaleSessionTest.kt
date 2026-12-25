package moe.antimony.hoshi.features.pdf.upscale

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import moe.antimony.hoshi.features.pdf.PageInferenceGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class UpscaleSessionTest {
    /** Pages run until the test completes them. */
    private class Pages(scope: TestScope, var prefetchAllowed: Boolean = true) {
        val done = UpscaleResult.NotNeeded(UpscaleSkipReason.SharpEnough)
        val finished = mutableMapOf<Int, UpscaleResult>()
        val started = mutableListOf<Int>()
        val cancelled = mutableListOf<Int>()
        private var current: CompletableDeferred<Unit>? = null

        val session = UpscaleSession(scope.backgroundScope, { finished[it] }, { page ->
            check(current == null) { "Two pages at once" }
            val gate = CompletableDeferred<Unit>().also { current = it }
            started += page
            try {
                gate.await()
                done.also { finished[page] = it }
            } catch (error: kotlinx.coroutines.CancellationException) {
                cancelled += page
                throw error
            } finally {
                current = null
            }
        }, { prefetchAllowed })

        fun complete() = checkNotNull(current).complete(Unit)
        fun fail() = checkNotNull(current).completeExceptionally(IllegalStateException("broken"))
    }

    @Test fun visiblePagesInterruptPrefetchingWhichThenContinues() = runTest {
        val pages = Pages(this)
        pages.session.prefetch(listOf(2, 3))
        runCurrent()
        val visible = async { pages.session.upscale(7) }
        runCurrent()
        assertEquals(listOf(2, 7), pages.started)
        assertEquals(listOf(2), pages.cancelled)
        pages.complete()
        assertEquals(pages.done, visible.await())
        runCurrent()
        pages.complete()
        runCurrent()
        pages.complete()
        runCurrent()
        assertEquals(listOf(2, 7, 2, 3), pages.started)
        // Finished pages answer without the worker.
        assertEquals(pages.done, pages.session.upscale(3))
        assertEquals(4, pages.started.size)
    }

    @Test fun aRequestJoinsThePageBeingPrefetched() = runTest {
        val pages = Pages(this)
        pages.session.prefetch(listOf(4))
        runCurrent()
        val first = async { pages.session.upscale(4) }
        val second = async { pages.session.upscale(4) }
        runCurrent()
        pages.complete()
        assertEquals(pages.done, first.await())
        assertEquals(pages.done, second.await())
        assertEquals(listOf(4), pages.started)
        assertTrue(pages.cancelled.isEmpty())
    }

    @Test fun abandonedPagesStop() = runTest {
        val pages = Pages(this)
        val request = launch { pages.session.upscale(1) }
        runCurrent()
        request.cancel()
        runCurrent()
        assertEquals(listOf(1), pages.cancelled)

        pages.session.prefetch(listOf(5, 6))
        runCurrent()
        pages.session.prefetch(listOf(6))
        runCurrent()
        assertEquals(listOf(1, 5), pages.cancelled)
        assertEquals(listOf(1, 5, 6), pages.started)
    }

    @Test fun failuresAreReportedAndDoNotStopTheWorker() = runTest {
        val pages = Pages(this)
        val broken = async { pages.session.upscale(1) }
        runCurrent()
        pages.fail()
        assertEquals("broken", (broken.await() as UpscaleResult.Unavailable).cause?.message)
        val next = async { pages.session.upscale(2) }
        runCurrent()
        pages.complete()
        assertEquals(pages.done, next.await())
    }

    @Test fun prefetchingWaitsForAHealthyDevice() = runTest {
        val pages = Pages(this, prefetchAllowed = false)
        pages.session.prefetch(listOf(1))
        runCurrent()
        assertTrue(pages.started.isEmpty())
        val visible = async { pages.session.upscale(2) }
        runCurrent()
        pages.complete()
        assertEquals(pages.done, visible.await())
        pages.prefetchAllowed = true
        pages.session.prefetch(listOf(1))
        runCurrent()
        assertEquals(listOf(2, 1), pages.started)
    }

    @Test fun closingStopsWorkAndAnswersWaitingRequests() = runTest {
        val pages = Pages(this)
        val visible = async { pages.session.upscale(1) }
        runCurrent()
        pages.session.close()
        runCurrent()
        assertTrue(visible.await() is UpscaleResult.Unavailable)
        assertEquals(listOf(1), pages.cancelled)
        assertTrue(pages.session.upscale(2) is UpscaleResult.Unavailable)
    }

    @Test fun upscalingHandsOverToTextRecognitionBetweenTiles() = runTest {
        val gate = PageInferenceGate()
        val events = mutableListOf<String>()
        val tile = CompletableDeferred<Unit>()
        val recognition = CompletableDeferred<Unit>()
        val upscaling = launch {
            gate.upscale { handOver ->
                handOver { events += "never" }
                events += "tile 1"
                tile.await()
                handOver { events += "finish" }
                events += "tile 2"
            }
        }
        runCurrent()
        val recognizing = launch { gate.recognize { events += "text"; recognition.await(); events += "text done" } }
        runCurrent()
        assertEquals(listOf("tile 1"), events)
        tile.complete(Unit)
        runCurrent()
        assertEquals(listOf("tile 1", "finish", "text"), events)
        recognition.complete(Unit)
        upscaling.join()
        recognizing.join()
        assertEquals(listOf("tile 1", "finish", "text", "text done", "tile 2"), events)
    }

    @Test fun theGateStaysUsableAfterCancellationWhileWaiting() = runTest {
        val gate = PageInferenceGate()
        val recognizing = launch { gate.recognize { awaitCancellation() } }
        runCurrent()
        val waitingRecognition = launch { gate.recognize { error("Never runs") } }
        val waitingUpscale = launch { gate.upscale { error("Never runs") } }
        runCurrent()
        waitingRecognition.cancel()
        waitingUpscale.cancel()
        runCurrent()
        recognizing.cancel()
        var handedOver = false
        gate.upscale { handOver -> handOver { handedOver = true } }
        assertFalse(handedOver)
    }
}
