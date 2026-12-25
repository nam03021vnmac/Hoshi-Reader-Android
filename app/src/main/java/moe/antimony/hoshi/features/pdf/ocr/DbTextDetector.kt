package moe.antimony.hoshi.features.pdf.ocr

import kotlin.math.max
import kotlin.math.min
import kotlin.math.round

internal class DetectedBox(val rect: OcrRect, val score: Float)

/** Text probability of each pixel of the detector's input. */
internal class ProbabilityMap(val width: Int, val height: Int, val values: FloatArray)

/** DB (Differentiable Binarization) text detection with axis-aligned boxes. */
internal class DbTextDetector(private val runner: OcrModelRunner, private val params: OcrParams.Detection) {
    private val normalization = PixelNormalization(params.channelOrder, params.scale, params.mean, params.std)

    fun detect(image: PixelImage): List<DetectedBox> {
        val (width, height) = inputSize(image.width, image.height, params.limitSideLen)
        val input = runner.input(3 * width * height)
        image.writeTensor(input, 0, width, height, width, normalization)
        val map = runner.run(longArrayOf(1, 3, height.toLong(), width.toLong())) { shape, values ->
            if (shape.size != 4 || shape[0] != 1L || shape[1] != 1L) {
                throw OcrException("Unexpected detection output ${shape.contentToString()}")
            }
            ProbabilityMap(shape[3].toInt(), shape[2].toInt(), values.array())
        }
        return boxes(map, params, image.width, image.height)
    }

    companion object {
        /** Long side at most [limit] (never enlarged), both sides rounded to multiples of 32. */
        fun inputSize(width: Int, height: Int, limit: Int): Pair<Int, Int> {
            val ratio = min(1.0, limit.toDouble() / max(width, height))
            fun inputSide(side: Int) = max(32, round(side * ratio / 32).toInt() * 32)
            return inputSide(width) to inputSide(height)
        }

        /** Threshold, 8-connected components, score, then unclip and scale back to image pixels. */
        fun boxes(map: ProbabilityMap, params: OcrParams.Detection, imageWidth: Int, imageHeight: Int): List<DetectedBox> {
            val width = map.width
            val height = map.height
            val values = map.values
            val scaleX = imageWidth.toDouble() / width
            val scaleY = imageHeight.toDouble() / height
            val visited = BooleanArray(width * height)
            var stack = IntArray(1024)
            val boxes = mutableListOf<DetectedBox>()
            for (start in 0 until width * height) {
                if (visited[start] || values[start] <= params.thresh) continue
                visited[start] = true
                stack[0] = start
                var size = 1
                var minX = start % width
                var maxX = minX
                var minY = start / width
                var maxY = minY
                while (size > 0) {
                    val index = stack[--size]
                    val x = index % width
                    val y = index / width
                    minX = min(minX, x)
                    maxX = max(maxX, x)
                    minY = min(minY, y)
                    maxY = max(maxY, y)
                    if (size + 8 > stack.size) stack = stack.copyOf(stack.size * 2)
                    for (ny in max(0, y - 1)..min(height - 1, y + 1)) {
                        for (nx in max(0, x - 1)..min(width - 1, x + 1)) {
                            val neighbour = ny * width + nx
                            if (!visited[neighbour] && values[neighbour] > params.thresh) {
                                visited[neighbour] = true
                                stack[size++] = neighbour
                            }
                        }
                    }
                }
                val boxWidth = maxX - minX + 1
                val boxHeight = maxY - minY + 1
                if (min(boxWidth, boxHeight) < params.minSize) continue
                // PaddleOCR's "fast" score is the mean over the whole box.
                var sum = 0.0
                for (y in minY..maxY) {
                    for (index in y * width + minX..y * width + maxX) sum += values[index]
                }
                val score = (sum / (boxWidth * boxHeight)).toFloat()
                if (score < params.boxThresh) continue
                // DB is trained on shrunken text regions, so grow them back.
                val distance = boxWidth.toDouble() * boxHeight * params.unclipRatio / (2 * (boxWidth + boxHeight))
                if (min(boxWidth, boxHeight) + 2 * distance < params.minSize + 2) continue
                boxes += DetectedBox(
                    OcrRect(
                        left = max(0.0, (minX - distance) * scaleX),
                        top = max(0.0, (minY - distance) * scaleY),
                        right = min(imageWidth.toDouble(), (maxX + 1 + distance) * scaleX),
                        bottom = min(imageHeight.toDouble(), (maxY + 1 + distance) * scaleY),
                    ),
                    score,
                )
                if (boxes.size >= min(params.maxCandidates, MaxBoxes)) break
            }
            return boxes
        }

        private const val MaxBoxes = 300
    }
}
