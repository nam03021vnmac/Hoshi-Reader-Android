// The checks are ported from monochrome_guard.h in HaoweiLi97/mihon_img_upscale (Apache-2.0).
package moe.antimony.hoshi.features.pdf.upscale

import kotlin.math.max
import kotlin.math.min

/** Decides whether a page is grey, and gives upscaled brightness its colours back. Pixels are ARGB. */
internal object MonochromeGuard {
    private const val SAMPLE_AXIS = 64
    private const val BLOCK_SIZE = 16

    /** Tolerates sparse, weak compression noise. A small coloured panel or a strong accent still counts as colour. */
    fun isNeutral(pixels: IntArray, width: Int, height: Int): Boolean {
        if (width <= 0 || height <= 0) return false
        val stepX = 1 + (width - 1) / SAMPLE_AXIS
        val stepY = 1 + (height - 1) / SAMPLE_AXIS
        var samples = 0
        var weakSamples = 0
        for (y in stepY / 2 until height step stepY) {
            for (x in stepX / 2 until width step stepX) {
                val chroma = chroma(pixels[y * width + x])
                samples++
                if (chroma > 8) return false
                if (chroma > 2) weakSamples++
            }
        }
        if (weakSamples > max(4, samples / 100)) return false

        val count = width * height
        val noiseLimit = max(1, count / 2000)
        var noise = 0
        for (block in 0 until count step BLOCK_SIZE) {
            var blockNoise = 0
            for (index in block until min(block + BLOCK_SIZE, count)) {
                val chroma = chroma(pixels[index])
                if (chroma <= 2) continue
                blockNoise++
                noise++
                if (chroma > 8 || blockNoise > 2 || noise > noiseLimit) return false
            }
        }
        return true
    }

    fun luma(pixel: Int): Int = ((pixel shr 16 and 0xff) * 77 + (pixel shr 8 and 0xff) * 150 + (pixel and 0xff) * 29 + 128) shr 8

    /**
     * Writes row [y] of the page at twice its size: brightness from [luma], and each channel's
     * difference from it interpolated from the source page.
     */
    fun restoreColorRow(luma: ByteArray, y: Int, source: IntArray, width: Int, height: Int, row: IntArray) {
        val lowY = if (y == 0) 0 else (y - 1) / 2
        val highY = min((y + 1) / 2, height - 1)
        val weightY = if (y % 2 == 0) 3 else 1
        for (x in 0 until width * 2) {
            val lowX = if (x == 0) 0 else (x - 1) / 2
            val highX = min((x + 1) / 2, width - 1)
            val weightX = if (x % 2 == 0) 3 else 1
            val topLeft = source[lowY * width + lowX]
            val topRight = source[lowY * width + highX]
            val bottomLeft = source[highY * width + lowX]
            val bottomRight = source[highY * width + highX]
            val lumaTopLeft = luma(topLeft)
            val lumaTopRight = luma(topRight)
            val lumaBottomLeft = luma(bottomLeft)
            val lumaBottomRight = luma(bottomRight)
            val brightness = luma[y * width * 2 + x].toInt() and 0xff
            var pixel = 0xff
            for (shift in 16 downTo 0 step 8) {
                val above = ((topLeft shr shift and 0xff) - lumaTopLeft) * (4 - weightX) +
                    ((topRight shr shift and 0xff) - lumaTopRight) * weightX
                val below = ((bottomLeft shr shift and 0xff) - lumaBottomLeft) * (4 - weightX) +
                    ((bottomRight shr shift and 0xff) - lumaBottomRight) * weightX
                val difference = (above * (4 - weightY) + below * weightY + 8) shr 4
                pixel = pixel shl 8 or (brightness + difference).coerceIn(0, 255)
            }
            row[x] = pixel
        }
    }

    private fun chroma(pixel: Int): Int {
        val red = pixel shr 16 and 0xff
        val green = pixel shr 8 and 0xff
        val blue = pixel and 0xff
        return maxOf(red, green, blue) - minOf(red, green, blue)
    }
}
