package moe.antimony.hoshi.features.pdf.ocr

import android.graphics.Bitmap
import java.nio.FloatBuffer

/** Maps an 8-bit channel to `(value * scale - mean) / std`, in the model's channel order. */
internal class PixelNormalization(channelOrder: String, scale: Float, mean: List<Float>, std: List<Float>) {
    /** Bit offset in an ARGB pixel of each model channel. */
    val shifts: IntArray = if (channelOrder.equals("RGB", ignoreCase = true)) intArrayOf(16, 8, 0) else intArrayOf(0, 8, 16)
    val tables: Array<FloatArray> = Array(3) { channel ->
        FloatArray(256) { value -> value * (scale / std[channel]) - mean[channel] / std[channel] }
    }
}

/** ARGB pixels, top-left origin, rows tightly packed. */
internal class PixelImage(val width: Int, val height: Int, val pixels: IntArray) {
    init {
        require(width > 0 && height > 0 && pixels.size == width * height)
    }

    /**
     * Copies an integer rect inside the image. With [rotate], turns it counterclockwise like
     * numpy's rot90: the top of a vertical line becomes the left of the strip.
     */
    fun crop(x: Int, y: Int, cropWidth: Int, cropHeight: Int, rotate: Boolean): PixelImage {
        require(x >= 0 && y >= 0 && x + cropWidth <= width && y + cropHeight <= height)
        val output = IntArray(cropWidth * cropHeight)
        if (!rotate) {
            for (row in 0 until cropHeight) {
                pixels.copyInto(output, row * cropWidth, (y + row) * width + x, (y + row) * width + x + cropWidth)
            }
            return PixelImage(cropWidth, cropHeight, output)
        }
        for (row in 0 until cropHeight) {
            val source = (y + row) * width + x + cropWidth - 1
            var target = row
            for (column in 0 until cropWidth) {
                output[target] = pixels[source - column]
                target += cropHeight
            }
        }
        return PixelImage(cropHeight, cropWidth, output)
    }

    /**
     * Resizes with OpenCV's INTER_LINEAR sampling (no antialiasing, as PaddleOCR does) and writes
     * three normalized planes from [offset]. Rows are [rowStride] floats apart; padding is untouched.
     */
    fun writeTensor(
        target: FloatBuffer,
        offset: Int,
        targetWidth: Int,
        targetHeight: Int,
        rowStride: Int,
        normalization: PixelNormalization,
    ) {
        val xs = Samples(targetWidth, width)
        val ys = Samples(targetHeight, height)
        val planeSize = rowStride * targetHeight
        val rows = Array(3) { FloatArray(targetWidth) }
        val (first, second, third) = rows
        val (firstTable, secondTable, thirdTable) = normalization.tables
        val (firstShift, secondShift, thirdShift) = normalization.shifts
        for (y in 0 until targetHeight) {
            val upper = ys.lower[y] * width
            val lower = ys.upper[y] * width
            val wy = ys.weight[y]
            for (x in 0 until targetWidth) {
                val left = xs.lower[x]
                val right = xs.upper[x]
                val wx = xs.weight[x]
                val a = pixels[upper + left]
                val b = pixels[upper + right]
                val c = pixels[lower + left]
                val d = pixels[lower + right]
                first[x] = firstTable[interpolate(a, b, c, d, firstShift, wx, wy)]
                second[x] = secondTable[interpolate(a, b, c, d, secondShift, wx, wy)]
                third[x] = thirdTable[interpolate(a, b, c, d, thirdShift, wx, wy)]
            }
            for (channel in 0 until 3) {
                target.position(offset + channel * planeSize + y * rowStride)
                target.put(rows[channel], 0, targetWidth)
            }
        }
        target.position(0)
    }

    private class Samples(count: Int, source: Int) {
        val lower = IntArray(count)
        val upper = IntArray(count)
        val weight = FloatArray(count)

        init {
            val scale = source.toDouble() / count
            for (index in 0 until count) {
                val position = ((index + 0.5) * scale - 0.5).coerceIn(0.0, (source - 1).toDouble())
                lower[index] = position.toInt()
                upper[index] = minOf(lower[index] + 1, source - 1)
                weight[index] = (position - lower[index]).toFloat()
            }
        }
    }

    companion object {
        fun from(bitmap: Bitmap): PixelImage {
            val pixels = IntArray(bitmap.width * bitmap.height)
            if (bitmap.config == Bitmap.Config.HARDWARE) {
                val copy = bitmap.copy(Bitmap.Config.ARGB_8888, false) ?: throw OcrException("Unsupported page image")
                copy.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                copy.recycle()
            } else {
                bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            }
            return PixelImage(bitmap.width, bitmap.height, pixels)
        }

        @Suppress("NOTHING_TO_INLINE")
        private inline fun interpolate(a: Int, b: Int, c: Int, d: Int, shift: Int, wx: Float, wy: Float): Int {
            val top = (a shr shift and 0xff) * (1 - wx) + (b shr shift and 0xff) * wx
            val bottom = (c shr shift and 0xff) * (1 - wx) + (d shr shift and 0xff) * wx
            return (top * (1 - wy) + bottom * wy + 0.5f).toInt()
        }
    }
}
