package moe.antimony.hoshi.features.reader

import kotlin.math.abs
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Text under a reader tap. A null chapter means the loaded chapter, as in the selection payload. */
@Serializable
internal data class ReaderTapTarget(val chapterIndex: Int?, val normalizedOffset: Int) {
    companion object {
        /** Other tap results are strings or null. */
        fun fromWebViewResult(result: String?): ReaderTapTarget? =
            result?.takeIf { it.startsWith("{") }
                ?.let { runCatching { Json.decodeFromString<ReaderTapTarget>(it) }.getOrNull() }
    }
}

/** Audiobook actions behind a double tap, read when the reader taps. */
internal class ReaderDoubleTapSeek(
    val hasCue: (ReaderTapTarget) -> Boolean,
    val play: (ReaderTapTarget) -> Unit,
)

/**
 * Holds a lookup only when its text has an audiobook cue, so a second tap can seek without
 * flashing the popup. Any new touch cancels a held lookup.
 * All times use [android.os.SystemClock.uptimeMillis].
 */
internal class ReaderDoubleTapTracker(
    private val slop: Float,
    private val schedule: (atMillis: Long, action: () -> Unit) -> (() -> Unit),
) {
    class Tap(val gesture: Int, val downTime: Long, val upTime: Long, val x: Float, val y: Float)

    private var gesture = 0
    private var downTime = 0L
    private var upTime = 0L
    private var held: Tap? = null
    private var cancelLookup: (() -> Unit)? = null

    fun onDown(eventTime: Long) {
        gesture++
        downTime = eventTime
        cancelLookup?.invoke()
        cancelLookup = null
    }

    fun onUp(eventTime: Long) {
        upTime = eventTime
    }

    /** Capture during UP. A later gesture can start before the page reports what was tapped. */
    fun tapAt(x: Float, y: Float) = Tap(gesture, downTime, upTime, x, y)

    /** Page results arrive in tap order. */
    fun resolve(tap: Tap, hasCue: Boolean, lookup: () -> Unit, seek: () -> Unit) {
        val first = held
        held = null
        if (!hasCue) {
            lookup()
            return
        }
        if (first != null && tap.downTime - first.upTime <= TIMEOUT_MILLIS &&
            abs(tap.x - first.x) <= slop && abs(tap.y - first.y) <= slop
        ) {
            seek()
            return
        }
        held = tap
        if (tap.gesture != gesture) return
        cancelLookup = schedule(tap.upTime + TIMEOUT_MILLIS) {
            cancelLookup = null
            held = null
            lookup()
        }
    }

    /** The last tap reached something other than selectable text. */
    fun forgetTap() {
        held = null
    }

    fun cancel() {
        cancelLookup?.invoke()
        cancelLookup = null
        held = null
    }

    companion object {
        const val TIMEOUT_MILLIS = 250L
        const val SLOP_DP = 36f
    }
}
