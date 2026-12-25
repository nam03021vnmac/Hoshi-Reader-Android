package moe.antimony.hoshi.features.pdf.ocr

import java.nio.FloatBuffer
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/** Best class and its probability at each timestep. */
internal class CtcSteps(val indices: IntArray, val probabilities: FloatArray)

/** [start] and [end] are the first and last timesteps of the collapsed run. */
internal data class DecodedCharacter(val character: String, val start: Int, val end: Int, val probability: Float)

/**
 * Each of [runners] recognizes batches on its own thread. Lines are independent, while splitting
 * one line's many small operations across threads scales poorly.
 */
internal class CtcTextRecognizer(
    private val runners: List<OcrModelRunner>,
    private val params: OcrParams.Recognition,
    private val dictionary: List<String>,
) {
    private val normalization = PixelNormalization(params.channelOrder, params.scale, params.mean, params.std)
    private val classes: Int
    private val stride: Int

    init {
        // A small run reveals the output size, so batches can write into reused buffers,
        // and rejects a dictionary that doesn't belong to the model before it yields garbage.
        val width = params.minWidth
        val runner = runners.first()
        val input = runner.input(3 * params.imageHeight * width)
        for (index in 0 until input.limit()) input.put(index, 0f)
        val shape = runner.run(inputShape(1, width)) { shape, _ -> shape }
        if (shape.size != 3 || shape[1] <= 0 || width % shape[1] != 0L) {
            throw OcrException("Unexpected recognition output ${shape.contentToString()}")
        }
        stride = (width / shape[1]).toInt()
        classes = shape[2].toInt()
        val hasSpace = classes == dictionary.size + 2
        if (!hasSpace && classes != dictionary.size + 1 || params.useSpaceChar?.let { it != hasSpace } == true) {
            throw OcrException("Recognition model has $classes classes for ${dictionary.size} dictionary entries")
        }
    }

    /** An integer pixel rect of the image and the size of its horizontal strip. */
    private class Crop(val left: Int, val top: Int, val width: Int, val height: Int, imageHeight: Int, maxWidth: Int) {
        val isVertical = height >= 1.5 * width
        val stripWidth = if (isVertical) height else width
        val stripHeight = if (isVertical) width else height
        val aspectRatio = stripWidth.toDouble() / stripHeight
        val resizedWidth = ceil(imageHeight.toDouble() * stripWidth / stripHeight).toInt().coerceIn(1, maxWidth)
    }

    suspend fun recognize(image: PixelImage, boxes: List<DetectedBox>): List<OcrLine> {
        val crops = boxes.mapNotNull { box ->
            val left = floor(box.rect.left).toInt()
            val top = floor(box.rect.top).toInt()
            val width = ceil(box.rect.right).toInt() - left
            val height = ceil(box.rect.bottom).toInt() - top
            if (width < 1 || height < 1) null else Crop(left, top, width, height, params.imageHeight, params.maxWidth)
        }
        val order = crops.indices.sortedBy { crops[it].aspectRatio }
        val lines = arrayOfNulls<OcrLine>(crops.size)
        // The longest lines come last. Starting with them keeps the workers busy until the end.
        val batches = batches(order.map { crops[it].resizedWidth }, params).asReversed()
            .map { batch -> batch.map { order[it] } }
        val next = AtomicInteger()
        coroutineScope {
            for (runner in runners.take(batches.size)) launch {
                while (true) {
                    ensureActive()
                    val batch = batches.getOrNull(next.getAndIncrement()) ?: break
                    recognize(runner, image, batch.map { crops[it] }).forEachIndexed { row, line -> lines[batch[row]] = line }
                }
            }
        }
        return lines.filterNotNull()
    }

    private fun recognize(runner: OcrModelRunner, image: PixelImage, batch: List<Crop>): List<OcrLine?> {
        val paddedWidth = paddedWidth(batch.maxOf { it.resizedWidth }, params)
        val strips = batch.map { image.crop(it.left, it.top, it.width, it.height, rotate = it.isVertical) }
        val itemSize = 3 * params.imageHeight * paddedWidth
        val input = runner.input(batch.size * itemSize)
        batch.forEachIndexed { row, crop ->
            fillPadding(input, row * itemSize, crop.resizedWidth, paddedWidth)
            strips[row].writeTensor(input, row * itemSize, crop.resizedWidth, params.imageHeight, paddedWidth, normalization)
        }
        val steps = paddedWidth / stride
        val outputShape = longArrayOf(batch.size.toLong(), steps.toLong(), classes.toLong())
        val output = runner.runPinned(inputShape(batch.size, paddedWidth), outputShape)
        return batch.mapIndexed { row, crop ->
            // Later timesteps only saw padding.
            val validSteps = min(steps, ceil(steps.toDouble() * crop.resizedWidth / paddedWidth).toInt())
            line(crop, strips[row], argmax(output, row * steps * classes, validSteps, classes))
        }
    }

    private fun inputShape(count: Int, width: Int) =
        longArrayOf(count.toLong(), 3, params.imageHeight.toLong(), width.toLong())

    /** The input buffer is reused; padding is zero after normalization. */
    private fun fillPadding(input: FloatBuffer, offset: Int, width: Int, paddedWidth: Int) {
        if (width == paddedWidth) return
        val zeros = FloatArray(paddedWidth - width)
        for (row in 0 until 3 * params.imageHeight) {
            input.position(offset + row * paddedWidth + width)
            input.put(zeros)
        }
        input.position(0)
    }

    private fun line(crop: Crop, strip: PixelImage, steps: CtcSteps): OcrLine? {
        val characters = decode(steps, dictionary)
        if (characters.isEmpty()) return null
        val confidence = characters.sumOf { it.probability.toDouble() }.toFloat() / characters.size
        val text = characters.joinToString("") { it.character }
        if (confidence < params.minConfidence || text.isBlank()) return null

        val toStrip = strip.width.toDouble() / crop.resizedWidth
        val centers = DoubleArray(characters.size) { (characters[it].start + characters[it].end + 1) / 2.0 * stride * toStrip }
        val fullwidth = characters.all { it.character == " " || isFullwidth(it.character) }
        val layout = InkLayout.layout(strip, centers, fullwidth) ?: InkLayout.Result(
            cross = Span(0.0, strip.height.toDouble()),
            spans = glyphSpans(characters, stride.toDouble(), crop.resizedWidth.toDouble())
                .map { Span(it.start * toStrip, it.end * toStrip) },
        )

        val glyphs = mutableListOf<OcrGlyph>()
        characters.forEachIndexed { index, decoded ->
            if (decoded.character == " ") return@forEachIndexed
            val (start, end) = layout.spans[index]
            val (crossStart, crossEnd) = layout.cross
            // In a turned strip, x runs down the column and y runs leftwards from its right edge.
            val rect = if (crop.isVertical) {
                val right = (crop.left + crop.width).toDouble()
                OcrRect(right - crossEnd, crop.top + start, right - crossStart, crop.top + end)
            } else {
                OcrRect(crop.left + start, crop.top + crossStart, crop.left + end, crop.top + crossEnd)
            }
            val previous = glyphs.lastOrNull()
            if (previous != null && isCombining(decoded.character)) {
                glyphs[glyphs.lastIndex] = OcrGlyph(previous.character + decoded.character, previous.rect.union(rect))
            } else {
                glyphs += OcrGlyph(decoded.character, rect)
            }
        }
        if (glyphs.isEmpty()) return null
        return OcrLine(glyphs.map { it.rect }.reduce(OcrRect::union), crop.isVertical, text, confidence, glyphs)
    }

    companion object {
        /** Groups positions of the aspect-sorted crops, limiting both batch size and output memory. */
        fun batches(resizedWidths: List<Int>, params: OcrParams.Recognition): List<IntRange> {
            val result = mutableListOf<IntRange>()
            var first = 0
            var widest = 0
            resizedWidths.forEachIndexed { position, width ->
                val count = position - first
                val next = max(widest, width)
                if (count > 0 && (count >= params.batchSize || (count + 1) * paddedWidth(next, params) > params.maxBatchWidth)) {
                    result += first until position
                    first = position
                    widest = width
                } else {
                    widest = next
                }
            }
            if (first < resizedWidths.size) result += first..resizedWidths.lastIndex
            return result
        }

        fun paddedWidth(widest: Int, params: OcrParams.Recognition): Int =
            min(max(params.minWidth, (widest + params.endPadding + 7) / 8 * 8), params.maxWidth)

        /** Class 0, the blank, wins most timesteps. Past half of the softmax no other class can win. */
        fun argmax(output: FloatBuffer, offset: Int, steps: Int, classes: Int): CtcSteps {
            val indices = IntArray(steps)
            val probabilities = FloatArray(steps)
            val scores = FloatArray(classes)
            for (step in 0 until steps) {
                val base = offset + step * classes
                var bestIndex = 0
                var best = output.get(base)
                if (best <= 0.5f) {
                    output.position(base)
                    output.get(scores)
                    for (index in 1 until classes) {
                        val score = scores[index]
                        if (score > best) {
                            best = score
                            bestIndex = index
                            if (score > 0.5f) break
                        }
                    }
                }
                indices[step] = bestIndex
                probabilities[step] = best
            }
            output.position(0)
            return CtcSteps(indices, probabilities)
        }

        /** Greedy CTC: collapse repeats, drop blanks, map class i to entry i - 1. The class after the last entry is a space. */
        fun decode(steps: CtcSteps, dictionary: List<String>): List<DecodedCharacter> {
            val result = mutableListOf<DecodedCharacter>()
            var previous = 0
            steps.indices.forEachIndexed { step, index ->
                if (index != 0) {
                    if (index == previous) {
                        result[result.lastIndex] = result.last().copy(end = step)
                    } else {
                        val character = if (index <= dictionary.size) dictionary[index - 1] else " "
                        result += DecodedCharacter(character, step, step, steps.probabilities[step])
                    }
                }
                previous = index
            }
            return result.filter { it.character.isNotEmpty() }
        }

        /** Extent of each character in model input pixels, from CTC peaks alone. */
        fun glyphSpans(characters: List<DecodedCharacter>, stride: Double, validWidth: Double): List<Span> {
            val centers = characters.map { (it.start + it.end + 1) / 2.0 * stride }
            if (centers.size < 2) return centers.map { Span(0.0, validWidth) }
            val gaps = centers.zipWithNext { a, b -> b - a }.sorted()
            val spacing = (gaps[(gaps.size - 1) / 2] + gaps[gaps.size / 2]) / 2
            val first = max(0.0, centers.first() - spacing / 2)
            val last = max(first, min(validWidth, centers.last() + spacing / 2))
            // Japanese is close to fixed pitch, where equal cells beat raw peaks.
            if (characters.all { isFullwidth(it.character) }) {
                val cell = (last - first) / centers.size
                return centers.indices.map { Span(first + it * cell, first + (it + 1) * cell) }
            }
            return InkLayout.spansBetween(centers, first, last)
        }

        fun isFullwidth(character: String): Boolean {
            val code = character.codePointAt(0)
            return code >= 0x2E80 && code !in 0xFF61..0xFF9F
        }

        private fun isCombining(character: String) = character.codePoints().allMatch {
            val type = Character.getType(it)
            type == Character.NON_SPACING_MARK.toInt() || type == Character.ENCLOSING_MARK.toInt()
        }
    }
}
