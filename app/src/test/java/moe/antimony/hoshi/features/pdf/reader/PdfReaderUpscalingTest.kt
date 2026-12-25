package moe.antimony.hoshi.features.pdf.reader

import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import moe.antimony.hoshi.features.pdf.text.pagesAround
import moe.antimony.hoshi.features.pdf.upscale.UpscaleResult
import moe.antimony.hoshi.features.pdf.upscale.UpscaleSession
import moe.antimony.hoshi.features.pdf.upscale.UpscaleSkipReason
import moe.antimony.hoshi.features.pdf.upscale.UpscaledPage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PdfReaderUpscalingTest {
    /** Ten pages that take a second each. */
    private class Fixture(test: TestScope, enabled: Boolean = true) {
        private val dispatcher = StandardTestDispatcher(test.testScheduler)
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val started = mutableListOf<Int>()
        val saved = mutableMapOf<Int, UpscaleResult>()
        val opened = mutableListOf<Int>()
        val closed = mutableListOf<Int>()
        val changed = mutableListOf<Int>()
        val urgent = mutableListOf<Boolean>()
        val choices = mutableListOf<Boolean>()
        val upscaling = PdfReaderUpscaling(
            enabled, 10, scope,
            open = { longSide, onReady ->
                opened += longSide
                UpscaleSession(
                    scope, lookup = { saved[it] },
                    process = { page ->
                        started += page
                        delay(1_000)
                        UpscaleResult.Ready(UpscaledPage(File("$page"), dispatcher)).also { saved[page] = it }
                    },
                    prefetchAllowed = { true }, onReady = onReady, onClose = { closed += longSide },
                )
            },
            onUrgent = { urgent += it },
        ) { choices += it }.also { it.onPageChanged = changed::add }

        fun show(page: Int) = upscaling.focus(pagesAround(page, 2, forward = true))
    }

    @Test fun theCurrentPageIsReplacedFirstAndItsNeighborsFollow() = runTest {
        val fixture = Fixture(this)
        fixture.show(4)
        advanceUntilIdle()
        assertTrue("The size on screen isn't known yet", fixture.opened.isEmpty())
        fixture.upscaling.setDisplayLongSide(1_800)
        advanceTimeBy(600)
        assertTrue(fixture.upscaling.isBusy)
        assertEquals(listOf(true), fixture.urgent)
        advanceTimeBy(700)
        assertEquals(listOf(4), fixture.changed)
        assertFalse(fixture.upscaling.isBusy)
        assertEquals(listOf(true, false), fixture.urgent)
        advanceUntilIdle()
        assertEquals(listOf(4, 5, 3, 6, 2), fixture.changed)
        fixture.scope.cancel()
    }

    @Test fun pagesTurnedPastAreLeftAlone() = runTest {
        val fixture = Fixture(this)
        fixture.upscaling.setDisplayLongSide(1_800)
        for (page in 0..8) {
            fixture.show(page)
            advanceTimeBy(100)
        }
        advanceTimeBy(1_300)
        assertEquals(listOf(8), fixture.started.take(1))
        assertEquals(8, fixture.changed.first())
        fixture.scope.cancel()
    }

    @Test fun savedPagesShowAtOnce() = runTest {
        val fixture = Fixture(this)
        fixture.saved[4] = UpscaleResult.Ready(UpscaledPage(File("4"), StandardTestDispatcher(testScheduler)))
        fixture.saved[5] = UpscaleResult.NotNeeded(UpscaleSkipReason.SharpEnough)
        fixture.upscaling.setDisplayLongSide(1_800)
        fixture.show(5)
        runCurrent()
        assertEquals("The one next to it is ready for the turn", listOf(4), fixture.changed)
        advanceTimeBy(500)
        assertFalse(fixture.upscaling.isBusy)
        assertTrue(fixture.urgent.isEmpty())
        advanceUntilIdle()
        assertFalse(5 in fixture.changed)
        fixture.scope.cancel()
    }

    @Test fun wholeBookRecognitionLeavesOnlyTheCurrentPage() = runTest {
        val fixture = Fixture(this)
        fixture.upscaling.holdPrefetch(true)
        fixture.upscaling.setDisplayLongSide(1_800)
        fixture.show(4)
        advanceUntilIdle()
        assertEquals(listOf(4), fixture.started)
        fixture.upscaling.holdPrefetch(false)
        advanceUntilIdle()
        assertEquals(listOf(4, 5, 3, 6, 2), fixture.started)
        fixture.scope.cancel()
    }

    @Test fun theSwitchStartsAndStopsWork() = runTest {
        val fixture = Fixture(this, enabled = false)
        fixture.upscaling.setDisplayLongSide(1_800)
        fixture.show(4)
        advanceUntilIdle()
        assertTrue(fixture.opened.isEmpty())
        fixture.upscaling.enable(true)
        advanceTimeBy(1_500)
        assertEquals(listOf(4), fixture.changed)
        fixture.upscaling.enable(false)
        advanceUntilIdle()
        assertEquals("The original returns", listOf(4, 4), fixture.changed)
        assertEquals(listOf(1_800), fixture.closed)
        assertEquals(listOf(true, false), fixture.choices)
        fixture.scope.cancel()
    }

    @Test fun anotherSizeOnScreenOpensAnotherSession() = runTest {
        val fixture = Fixture(this)
        fixture.upscaling.setDisplayLongSide(1_800)
        fixture.show(4)
        advanceUntilIdle()
        fixture.upscaling.setDisplayLongSide(1_800)
        fixture.upscaling.setDisplayLongSide(1_200)
        advanceUntilIdle()
        assertEquals(listOf(1_800, 1_200), fixture.opened)
        assertEquals(listOf(1_800), fixture.closed)
        fixture.scope.cancel()
    }

    @Test fun nothingRunsInTheBackground() = runTest {
        val fixture = Fixture(this)
        fixture.upscaling.setDisplayLongSide(1_800)
        fixture.show(4)
        advanceTimeBy(700)
        fixture.upscaling.pause()
        advanceUntilIdle()
        assertTrue(fixture.changed.isEmpty())
        assertFalse(fixture.upscaling.isBusy)
        assertFalse(fixture.urgent.last())
        fixture.upscaling.resume()
        advanceTimeBy(1_500)
        assertEquals(listOf(4), fixture.changed)
        fixture.scope.cancel()
    }
}
