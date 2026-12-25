package moe.antimony.hoshi.features.pdf.upscale

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.core.graphics.createBitmap
import java.io.File
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

/** An upscaled page in the cache, at twice the size of the scan. */
internal class UpscaledPage internal constructor(internal val file: File, private val dispatcher: CoroutineDispatcher) {
    /**
     * Decodes the page with at most [maxLongSide] pixels. Shrinking happens here because a view that
     * draws the full size smaller would turn screentone into moiré. Null when the system has cleared
     * the cache meanwhile; request the page again then.
     */
    suspend fun decode(maxLongSide: Int = Int.MAX_VALUE): Bitmap? = withContext(dispatcher) {
        val full = BitmapFactory.decodeFile(file.path) ?: return@withContext null
        val scale = maxLongSide.toDouble() / max(full.width, full.height)
        if (scale >= 1) return@withContext full
        val width = (full.width * scale).roundToInt().coerceAtLeast(1)
        val height = (full.height * scale).roundToInt().coerceAtLeast(1)
        val result = createBitmap(width, height)
        areaDownscale(
            full.width, full.height, width, height,
            readRow = { y, row -> full.getPixels(row, 0, full.width, 0, y, full.width, 1) },
            writeRow = { y, row -> result.setPixels(row, 0, width, 0, y, width, 1) },
        )
        full.recycle()
        result.apply { setHasAlpha(false) }
    }
}

/** Averages the source area under each output pixel. Rows are opaque ARGB, read and written in order. */
internal fun areaDownscale(
    sourceWidth: Int, sourceHeight: Int, width: Int, height: Int,
    readRow: (Int, IntArray) -> Unit, writeRow: (Int, IntArray) -> Unit,
) {
    val source = IntArray(sourceWidth)
    val shrunk = FloatArray(width * 3)
    val sums = FloatArray(width * 3)
    val output = IntArray(width)
    val stepX = sourceWidth.toDouble() / width
    val stepY = sourceHeight.toDouble() / height
    var loaded = -1
    for (y in 0 until height) {
        sums.fill(0f)
        val top = y * stepY
        val bottom = min(sourceHeight.toDouble(), top + stepY)
        for (from in top.toInt() until sourceHeight) {
            val weight = (min(bottom, from + 1.0) - max(top, from.toDouble())).toFloat()
            if (weight <= 0) break
            if (from != loaded) {
                readRow(from, source)
                shrinkRow(source, shrunk, width, stepX)
                loaded = from
            }
            for (index in sums.indices) sums[index] += shrunk[index] * weight
        }
        val scale = (1 / (stepX * stepY)).toFloat()
        for (x in 0 until width) {
            var pixel = 0xff
            for (channel in 0..2) pixel = pixel shl 8 or (sums[x * 3 + channel] * scale + 0.5f).toInt().coerceIn(0, 255)
            output[x] = pixel
        }
        writeRow(y, output)
    }
}

private fun shrinkRow(source: IntArray, output: FloatArray, width: Int, step: Double) {
    for (x in 0 until width) {
        val left = x * step
        val right = min(source.size.toDouble(), left + step)
        var red = 0f
        var green = 0f
        var blue = 0f
        for (from in left.toInt() until source.size) {
            val weight = (min(right, from + 1.0) - max(left, from.toDouble())).toFloat()
            if (weight <= 0) break
            val pixel = source[from]
            red += weight * (pixel shr 16 and 0xff)
            green += weight * (pixel shr 8 and 0xff)
            blue += weight * (pixel and 0xff)
        }
        output[x * 3] = red
        output[x * 3 + 1] = green
        output[x * 3 + 2] = blue
    }
}
