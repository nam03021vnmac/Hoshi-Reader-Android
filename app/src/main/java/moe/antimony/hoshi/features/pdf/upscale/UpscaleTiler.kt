package moe.antimony.hoshi.features.pdf.upscale

import kotlin.math.abs
import kotlin.math.min
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal class UpscaleException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** Runs the model on parts of one page. Calls block and never overlap. */
internal interface UpscaleTileEngine : AutoCloseable {
    /** Starts a page. [pixels] are ARGB with [UpscaleTiler.PADDING] pixels of context around the page itself. */
    fun begin(pixels: IntArray, paddedWidth: Int, paddedHeight: Int)

    /** Queues a tile. Earlier ones may still be running when this returns. */
    fun run(tile: UpscaleTile)

    /** Waits for the queued tiles. */
    fun finish()

    /** Writes the brightness of the page at twice its size, row by row. */
    fun read(output: ByteArray)
}

/** A part of the page, in its own pixels. The model also reads [UpscaleTiler.PADDING] pixels around it. */
internal data class UpscaleTile(val x: Int, val y: Int, val width: Int, val height: Int)

internal object UpscaleTiler {
    /** The model's 18 convolutions see exactly 18 pixels in each direction, so tiles with this much context join without seams. */
    const val PADDING = 18
    const val SCALE = 2

    /** Even, because the engine writes pairs of pixels. */
    const val TILE = 250

    /** Broken output is far off the page's brightness, real output stays close to it. */
    private const val MAX_MEAN_DIFFERENCE = 48

    fun tiles(width: Int, height: Int): List<UpscaleTile> = buildList {
        for (y in 0 until height step TILE) for (x in 0 until width step TILE) {
            add(UpscaleTile(x, y, min(TILE, width - x), min(TILE, height - y)))
        }
    }

    /** The page with its surroundings mirrored from its edges. */
    fun pad(pixels: IntArray, width: Int, height: Int): IntArray {
        val paddedWidth = width + 2 * PADDING
        val padded = IntArray(paddedWidth * (height + 2 * PADDING))
        for (y in 0 until height + 2 * PADDING) {
            val from = reflect(y - PADDING, height) * width
            val to = y * paddedWidth
            pixels.copyInto(padded, to + PADDING, from, from + width)
            for (x in 0 until PADDING) {
                padded[to + x] = pixels[from + reflect(x - PADDING, width)]
                padded[to + PADDING + width + x] = pixels[from + reflect(width + x, width)]
            }
        }
        return padded
    }

    /**
     * Returns the brightness of the page at twice its size. Between tiles, [pause] may wait for more
     * urgent work, and cancellation takes effect. The engine is idle in both cases.
     */
    suspend fun upscale(
        engine: UpscaleTileEngine, pixels: IntArray, width: Int, height: Int, pause: suspend (() -> Unit) -> Unit = {},
    ): ByteArray {
        engine.begin(pad(pixels, width, height), width + 2 * PADDING, height + 2 * PADDING)
        try {
            for (tile in tiles(width, height)) {
                currentCoroutineContext().ensureActive()
                pause(engine::finish)
                engine.run(tile)
            }
        } finally {
            engine.finish()
        }
        val output = ByteArray(width * height * SCALE * SCALE)
        engine.read(output)
        for (tile in tiles(width, height)) check(tile, pixels, output, width)
        return output
    }

    private fun check(tile: UpscaleTile, pixels: IntArray, output: ByteArray, width: Int) {
        var before = 0L
        var after = 0L
        for (y in tile.y until tile.y + tile.height) for (x in tile.x until tile.x + tile.width) {
            before += MonochromeGuard.luma(pixels[y * width + x])
            // One of the four output pixels is enough for a mean.
            after += output[(y * width * SCALE + x) * SCALE].toInt() and 0xff
        }
        if (abs(before - after) > MAX_MEAN_DIFFERENCE.toLong() * tile.width * tile.height) {
            throw UpscaleException("The model returned a damaged image")
        }
    }

    private fun reflect(coordinate: Int, size: Int): Int {
        if (size == 1) return 0
        var result = coordinate
        while (result !in 0 until size) result = if (result < 0) -result else 2 * size - 2 - result
        return result
    }
}
