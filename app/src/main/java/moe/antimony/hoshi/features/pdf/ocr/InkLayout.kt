package moe.antimony.hoshi.features.pdf.ocr

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

internal data class Span(val start: Double, val end: Double)

/**
 * Places glyphs on the ink of a recognized line. Detected boxes are wider than the text (padding,
 * furigana beside a column) and CTC peaks only roughly locate characters, so the pixels refine both.
 * Works on the recognition strip: x runs along the line in reading direction, y across it.
 */
internal object InkLayout {
    /** [cross] excludes furigana and box padding. [spans] has one entry per character. */
    data class Result(val cross: Span, val spans: List<Span>)

    /** Rows of the main text, [end] exclusive. */
    data class Band(val start: Int, val end: Int) {
        val thickness: Int get() = end - start
    }

    /** [centers] are CTC positions in strip pixels, [fullwidth] whether the line is fixed-pitch Japanese. */
    fun layout(strip: PixelImage, centers: DoubleArray, fullwidth: Boolean): Result? {
        if (centers.isEmpty() || strip.width < 2 || strip.height < 2) return null
        val ink = inkMask(strip)
        val band = mainBand(ink, strip.width, strip.height, pitch(centers)) ?: return null
        val columns = columnProfile(ink, strip.width, band)
        val extent = inkExtent(columns, band.thickness) ?: return null
        val thickness = band.thickness.toDouble()
        // Strokes on the edge of the band, and taps on them, should stay inside.
        var half = 0.56 * thickness
        val spans = if (fullwidth) {
            val (cell, offset) = alignGrid(columns, extent, fittedPitch(centers, thickness))
            // Fullwidth cells are square; 、 and 。 sit at a cell's edge, outside the other glyphs' ink.
            half = max(half, 0.5 * min(cell, 1.2 * thickness))
            gridSpans(centers, cell, offset)
        } else {
            spansBetween(centers.map { it.coerceIn(extent.start, extent.end) }, extent.start, extent.end)
        }
        val middle = (band.start + band.end) / 2.0
        return Result(Span(max(0.0, middle - half), min(strip.height.toDouble(), middle + half)), spans)
    }

    /** Otsu-thresholded text pixels: normally the dark ones, the light ones on a dark background. */
    fun inkMask(image: PixelImage): BooleanArray {
        val width = image.width
        val height = image.height
        val luminance = IntArray(width * height)
        val histogram = IntArray(256)
        for (index in luminance.indices) {
            val pixel = image.pixels[index]
            val value = ((pixel shr 16 and 0xff) * 299 + (pixel shr 8 and 0xff) * 587 + (pixel and 0xff) * 114) / 1000
            luminance[index] = value
            histogram[value]++
        }
        // Light paper is never ink, even when the strip is almost blank.
        val threshold = min(otsu(histogram, luminance.size), 160)
        // The box padding makes the border background. A mostly dark one means light text.
        var border = 0
        var dark = 0
        for (y in 0 until height) {
            val step = if (y == 0 || y == height - 1) 1 else max(1, width - 1)
            for (x in 0 until width step step) {
                border++
                if (luminance[y * width + x] < threshold) dark++
            }
        }
        val inverted = 2 * dark > border
        return BooleanArray(luminance.size) { (luminance[it] < threshold) != inverted }
    }

    private fun otsu(histogram: IntArray, total: Int): Int {
        var sum = 0.0
        for (value in histogram.indices) sum += value.toDouble() * histogram[value]
        var backgroundSum = 0.0
        var background = 0
        var threshold = 128
        var bestVariance = -1.0
        for (value in histogram.indices) {
            background += histogram[value]
            if (background == 0 || background == total) continue
            backgroundSum += value.toDouble() * histogram[value]
            val foreground = total - background
            val difference = backgroundSum / background - (sum - backgroundSum) / foreground
            val variance = background.toDouble() * foreground * difference * difference
            if (variance > bestVariance) {
                threshold = value + 1
                bestVariance = variance
            }
        }
        return threshold
    }

    /** Grows from the densest row until the ink thins out or a gap separates furigana. */
    fun mainBand(ink: BooleanArray, width: Int, height: Int, pitch: Double?): Band? {
        val profile = IntArray(height) { y ->
            var count = 0
            for (index in y * width until (y + 1) * width) if (ink[index]) count++
            count
        }
        // Boxes are centered on their text. A short furigana box often reaches into the
        // neighbouring column, whose ink is denser than its own, so only look near the middle.
        var peak = height / 4
        for (y in height / 4 until max(height / 4 + 1, height - height / 4)) {
            if (profile[y] > profile[peak]) peak = y
        }
        val maximum = profile[peak]
        if (maximum < 2) return null
        // Specks in the padding stay below this; thin strokes at the band's edge don't.
        val edge = max(2, (0.06 * maximum).toInt())
        val core = max(edge, (0.2 * maximum).toInt())
        var lower = peak
        var upper = peak
        while (lower > 0 && profile[lower - 1] >= core) lower--
        while (upper < height - 1 && profile[upper + 1] >= core) upper++
        // Beyond about one character it's furigana or the next line.
        val limit = pitch?.let { (1.15 * it).toInt() } ?: height
        while (upper - lower + 1 < limit) {
            val above = if (lower > 0) profile[lower - 1] else -1
            val below = if (upper < height - 1) profile[upper + 1] else -1
            if (max(above, below) < edge) break
            if (above >= below) lower-- else upper++
        }
        return Band(lower, upper + 1)
    }

    fun columnProfile(ink: BooleanArray, width: Int, band: Band): IntArray {
        val columns = IntArray(width)
        for (y in band.start until band.end) {
            for (x in 0 until width) if (ink[y * width + x]) columns[x]++
        }
        return columns
    }

    /** First and last ink column; a speck needs an inked neighbour to count. */
    fun inkExtent(columns: IntArray, thickness: Int): Span? {
        val minimum = max(1, thickness / 20)
        fun inked(x: Int) = x in columns.indices && columns[x] >= minimum
        fun solid(x: Int) = inked(x) && (inked(x - 1) || inked(x + 1))
        val first = columns.indices.firstOrNull(::solid) ?: return null
        val last = columns.indices.last(::solid)
        return if (last > first) Span(first.toDouble(), last + 1.0) else null
    }

    /** Median distance of neighbouring peaks. */
    fun pitch(centers: DoubleArray): Double? {
        if (centers.size < 3) return null
        val gaps = (1 until centers.size).map { centers[it] - centers[it - 1] }.filter { it > 0 }.sorted()
        return gaps.getOrNull(gaps.size / 2)
    }

    /**
     * Gives each character the cell under its peak. Missed characters, often 、 and 。, leave
     * their cell empty instead of shifting the rest of the line.
     */
    private fun gridSpans(centers: DoubleArray, cell: Double, offset: Double): List<Span> {
        var previous: Int? = null
        return centers.map { center ->
            val index = max(floor((center - offset) / cell).toInt(), previous?.plus(1) ?: Int.MIN_VALUE)
            previous = index
            Span(offset + index * cell, offset + (index + 1) * cell)
        }
    }

    /** Numbers the cells (a double gap is a missed character), then fits a line through all peaks. */
    fun fittedPitch(centers: DoubleArray, thickness: Double): Double {
        // A fullwidth character is about as long as the line is thick.
        val lowest = 0.8 * thickness
        val highest = 2 * thickness
        var pitch = (pitch(centers) ?: thickness).coerceIn(lowest, highest)
        if (centers.size < 3) return pitch
        val cells = IntArray(centers.size)
        val meanCenter = centers.average()
        repeat(3) {
            for (index in 1 until centers.size) {
                cells[index] = cells[index - 1] + max(1, floor((centers[index] - centers[index - 1]) / pitch + 0.5).toInt())
            }
            val meanCell = cells.average()
            var covariance = 0.0
            var variance = 0.0
            for (index in cells.indices) {
                covariance += (cells[index] - meanCell) * (centers[index] - meanCenter)
                variance += (cells[index] - meanCell) * (cells[index] - meanCell)
            }
            pitch = (covariance / variance).coerceIn(lowest, highest)
        }
        return pitch
    }

    /**
     * Cell size and offset whose boundaries fall on the blanks between characters. Only searches
     * near [estimate], since every multiple of the true pitch also lines up with gaps.
     */
    fun alignGrid(columns: IntArray, extent: Span, estimate: Double): Pair<Double, Double> {
        if (estimate < 2) return max(estimate, 1.0) to extent.start
        // Smoothed, so a boundary that just touches a stroke doesn't count as blank.
        val smoothed = IntArray(columns.size + 1) { x ->
            (max(x - 1, 0)..min(x + 1, columns.lastIndex)).sumOf { columns[it] }
        }
        var bestScore = Double.POSITIVE_INFINITY
        var bestCell = estimate
        var bestOffset = extent.start
        for (step in -20..20) {
            val cell = estimate * (1 + step * 0.0025)
            // When the ink can't tell (short lines, touching glyphs), prefer the estimate.
            val penalty = abs(step) * 0.01
            var offset = 0.0
            while (offset < cell) {
                var total = 0
                var count = 0
                // The outer boundaries are always on blank paper, so only score the inner ones.
                var boundary = offset + (floor((extent.start - offset) / cell) + 1) * cell
                while (boundary < extent.end) {
                    total += smoothed[(boundary + 0.5).toInt()]
                    count++
                    boundary += cell
                }
                val score = (if (count > 0) total.toDouble() / count else 0.0) + penalty
                if (score < bestScore) {
                    bestScore = score
                    bestCell = cell
                    bestOffset = offset
                }
                offset += 0.5
            }
        }
        return bestCell to bestOffset
    }

    /** Proportional text: boundaries halfway between peaks, in order and within the given extent. */
    fun spansBetween(centers: List<Double>, start: Double, end: Double): List<Span> {
        var previous = start
        return centers.indices.map { index ->
            val boundary = if (index == centers.lastIndex) end
            else min(max((centers[index] + centers[index + 1]) / 2, previous), end)
            Span(previous, boundary).also { previous = boundary }
        }
    }
}
