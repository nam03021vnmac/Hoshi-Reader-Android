package moe.antimony.hoshi.features.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ReaderDoubleTapTrackerTest {
    private val events = mutableListOf<String>()
    private var timer: Pair<Long, () -> Unit>? = null
    private val tracker = ReaderDoubleTapTracker(slop = 36f) { at, action ->
        val scheduled = at to action
        timer = scheduled
        val cancel = { if (timer === scheduled) timer = null }
        cancel
    }

    private fun touch(down: Long, x: Float = 0f, y: Float = 0f): ReaderDoubleTapTracker.Tap {
        tracker.onDown(down)
        tracker.onUp(down + 40)
        return tracker.tapAt(x, y)
    }

    private fun resolve(tap: ReaderDoubleTapTracker.Tap, name: String, hasCue: Boolean = true) =
        tracker.resolve(tap, hasCue, lookup = { events += "lookup $name" }, seek = { events += "seek $name" })

    private fun fireTimer() = requireNotNull(timer).let { (_, action) -> timer = null; action() }

    @Test
    fun textWithoutACueLooksUpImmediately() {
        resolve(touch(0), "a", hasCue = false)
        resolve(touch(100), "b", hasCue = false)

        assertEquals(listOf("lookup a", "lookup b"), events)
        assertNull(timer)
    }

    @Test
    fun singleTapOnACueLooksUpWhenTheWindowCloses() {
        resolve(touch(1_000), "a")

        assertEquals(emptyList<String>(), events)
        assertEquals(1_290L, timer?.first)
        fireTimer()
        assertEquals(listOf("lookup a"), events)
    }

    @Test
    fun doubleTapSeeksWithoutAnyLookup() {
        resolve(touch(0), "a")
        val second = touch(290, x = 36f, y = -36f)
        assertNull("The second touch must cancel the lookup before it lifts", timer)
        resolve(second, "b")

        assertEquals(listOf("seek b"), events)
        assertNull(timer)
        // A third tap starts over.
        resolve(touch(400), "c")
        assertEquals(listOf("seek b"), events)
        fireTimer()
        assertEquals(listOf("seek b", "lookup c"), events)
    }

    @Test
    fun aSecondTouchBeforeTheFirstResultNeverSchedulesALookup() {
        val first = touch(0)
        tracker.onDown(100)
        resolve(first, "a")
        assertNull(timer)
        tracker.onUp(140)
        resolve(tracker.tapAt(0f, 0f), "b")

        assertEquals(listOf("seek b"), events)
    }

    @Test
    fun lateOrDistantTapsAreSeparate() {
        resolve(touch(0), "a")
        resolve(touch(100, x = 37f), "b")
        resolve(touch(391, x = 37f), "c")
        fireTimer()

        assertEquals(listOf("lookup c"), events)
    }

    @Test
    fun aSwipeOrLongPressDropsTheHeldLookup() {
        resolve(touch(0), "a")
        tracker.onDown(100)

        assertNull(timer)
        assertEquals(emptyList<String>(), events)
    }

    @Test
    fun otherTapsBreakTheSequence() {
        resolve(touch(0), "a")
        touch(80)
        tracker.forgetTap()
        resolve(touch(160), "b")
        fireTimer()
        assertEquals(listOf("lookup b"), events)

        resolve(touch(1_000), "c")
        resolve(touch(1_080), "plain", hasCue = false)
        resolve(touch(1_160), "d")
        tracker.cancel()
        assertNull(timer)
        assertEquals(listOf("lookup b", "lookup plain"), events)
    }

    @Test
    fun onlyTextTargetsAreDecodedFromTapResults() {
        assertEquals(ReaderTapTarget(3, 12), ReaderTapTarget.fromWebViewResult("""{"chapterIndex":3,"normalizedOffset":12}"""))
        assertEquals(ReaderTapTarget(null, 0), ReaderTapTarget.fromWebViewResult("""{"chapterIndex":null,"normalizedOffset":0}"""))
        for (result in listOf(null, "null", "\"image\"", "\"{\"", "{}")) {
            assertNull(result, ReaderTapTarget.fromWebViewResult(result))
        }
    }
}
