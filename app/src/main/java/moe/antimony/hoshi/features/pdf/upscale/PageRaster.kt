package moe.antimony.hoshi.features.pdf.upscale

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** What a page draws, measured from the images placed on it. */
internal data class PageRasterInfo(
    /** Share of the visible page under continuous tone images, 0 to 1. */
    val coverage: Double = 0.0,
    /** Share of the visible page under 1-bit images and stencil masks, 0 to 1. */
    val bitonalCoverage: Double = 0.0,
    /** Resolution of the image that covers the most of the page, in image pixels per page point. */
    val pixelsPerPoint: Double = 0.0,
)

/**
 * Adds up the images of one page, given its visible box in user space. Pass every image the page
 * really draws, including those inside form objects. The resources alone aren't enough, since a
 * whole book can share them.
 */
internal class PageRasterScan(
    private val left: Double,
    private val bottom: Double,
    private val right: Double,
    private val top: Double,
) {
    private var coverage = 0.0
    private var bitonalCoverage = 0.0
    private var pixelsPerPoint = 0.0
    private var largestShare = 0.0

    /** The matrix places the unit square on the page, in PDF order. */
    fun addImage(width: Int, height: Int, bitonal: Boolean, a: Double, b: Double, c: Double, d: Double, e: Double, f: Double) {
        val placedWidth = abs(a) + abs(c)
        val placedHeight = abs(b) + abs(d)
        val area = (right - left) * (top - bottom)
        if (width <= 0 || height <= 0 || placedWidth <= 0 || placedHeight <= 0 || area <= 0) return
        val x = e + min(a, 0.0) + min(c, 0.0)
        val y = f + min(b, 0.0) + min(d, 0.0)
        val visibleWidth = min(right, x + placedWidth) - max(left, x)
        val visibleHeight = min(top, y + placedHeight) - max(bottom, y)
        if (visibleWidth <= 0 || visibleHeight <= 0) return
        val share = visibleWidth * visibleHeight / area
        if (bitonal) {
            bitonalCoverage = min(1.0, bitonalCoverage + share)
            return
        }
        coverage = min(1.0, coverage + share)
        if (share > largestShare) {
            largestShare = share
            pixelsPerPoint = sqrt(width.toDouble() * height / (placedWidth * placedHeight))
        }
    }

    fun result() = PageRasterInfo(coverage, bitonalCoverage, pixelsPerPoint)
}

internal sealed interface UpscaleDecision {
    data class Upscale(val inputLongSide: Int) : UpscaleDecision
    data class Skip(val reason: UpscaleSkipReason) : UpscaleDecision
}

internal enum class UpscaleSkipReason {
    /** Vector pages, and partly raster pages, whose sharp lettering would be flattened into the image. */
    NotRaster,

    /** 1-bit scans, and stencil masks over a background of low resolution. */
    Bitonal,

    /** Already has the pixels the display can show. */
    SharpEnough,
}

internal object UpscalePolicy {
    const val MAX_INPUT_LONG_SIDE = 2048
    private const val MIN_COVERAGE = 0.9
    private const val MAX_BITONAL_COVERAGE = 0.1

    /**
     * [displayLongSide] is the page's size on screen in pixels. The input keeps the scan's own size,
     * because resampling screentone first damages it.
     */
    fun decide(info: PageRasterInfo, pageLongSidePoints: Double, displayLongSide: Int): UpscaleDecision {
        if (info.bitonalCoverage > MAX_BITONAL_COVERAGE) return UpscaleDecision.Skip(UpscaleSkipReason.Bitonal)
        if (info.coverage < MIN_COVERAGE || info.pixelsPerPoint <= 0) return UpscaleDecision.Skip(UpscaleSkipReason.NotRaster)
        val native = (pageLongSidePoints * info.pixelsPerPoint).roundToInt()
        if (native >= displayLongSide) return UpscaleDecision.Skip(UpscaleSkipReason.SharpEnough)
        return UpscaleDecision.Upscale(native.coerceIn(1, MAX_INPUT_LONG_SIDE))
    }
}
