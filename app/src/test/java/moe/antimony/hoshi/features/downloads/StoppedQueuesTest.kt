package moe.antimony.hoshi.features.downloads

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class StoppedQueuesTest {
    private val waiting = mutableSetOf<String>()
    private val running = mutableSetOf<String>()
    private val started = mutableListOf<String>()
    private val queues = StoppedQueues({ waiting }, { it in running }) { started += it }

    private fun TestScope.passDelay() {
        advanceTimeBy(StoppedQueues.DelayMillis)
        runCurrent()
    }

    @Test
    fun startsAQueueOnceThatStoppedWhileTheAppWasHidden() = runTest {
        queues.add("a")
        backgroundScope.launch { queues.startAgain() }
        passDelay()
        assertEquals(listOf("a"), started)

        passDelay()
        assertEquals(listOf("a"), started)
    }

    @Test
    fun startsAQueueThatStopsWhileTheAppIsVisible() = runTest {
        backgroundScope.launch { queues.startAgain() }
        passDelay()
        assertEquals(emptyList<String>(), started)

        queues.add("a")
        passDelay()
        queues.add("a")
        passDelay()
        assertEquals(listOf("a", "a"), started)
    }

    @Test
    fun startsAJobThatWaitsSinceAnEarlierProcess() = runTest {
        waiting += "a"
        backgroundScope.launch { queues.startAgain() }
        passDelay()
        assertEquals(listOf("a"), started)
    }

    @Test
    fun leavesAQueueAloneThatTheSystemStartsItself() = runTest {
        waiting += listOf("a", "b")
        backgroundScope.launch { queues.startAgain() }
        runCurrent()
        running += "a"
        passDelay()
        assertEquals(listOf("b"), started)
    }

    @Test
    fun keepsAStoppedQueueWhenTheAppIsHiddenBeforeItCouldStart() = runTest {
        queues.add("a")
        val visible = backgroundScope.launch { queues.startAgain() }
        runCurrent()
        visible.cancel()
        passDelay()
        assertEquals(emptyList<String>(), started)

        backgroundScope.launch { queues.startAgain() }
        passDelay()
        assertEquals(listOf("a"), started)
    }
}
