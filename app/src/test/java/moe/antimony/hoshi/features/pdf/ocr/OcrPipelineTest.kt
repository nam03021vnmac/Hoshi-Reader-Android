package moe.antimony.hoshi.features.pdf.ocr

import java.io.File
import java.nio.FloatBuffer
import java.security.MessageDigest
import kotlin.math.abs
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element

class OcrPipelineTest {
    private val black = 0xff000000.toInt()
    private val white = 0xffffffff.toInt()

    // Bundled parameters

    @Test fun bundledFilesMatchThePublishedPacks() {
        val hashes = mapOf(
            OcrModelPack.Standard.dictionaryAsset to "b5f2bfe2bdd9448429e3e82b51c789775d9b42f2403d082b00662eb77e401c5d",
            OcrModelPack.Standard.paramsAsset to "f9ee78dee2e91e21808ccd6e82cd38219c137e5a179bfaf9196e4b1a8b021452",
            OcrModelPack.Manga.paramsAsset to "36a0c86524d02951b39dc07b0d4dfe645c9662efe0397c3232c055677171f02f",
        )
        for ((asset, expected) in hashes) {
            val digest = MessageDigest.getInstance("SHA-256").digest(asset(asset))
            assertEquals(asset, expected, digest.joinToString("") { "%02x".format(it) })
        }
    }

    @Test fun parsesBundledParametersAndDictionary() {
        for (pack in OcrModelPack.entries) {
            val params = OcrParams.parse(asset(pack.paramsAsset).decodeToString())
            assertEquals(1536, params.det.limitSideLen)
            assertEquals(0.2f, params.det.thresh)
            assertEquals(0.45f, params.det.boxThresh)
            assertEquals(1.4f, params.det.unclipRatio)
            assertEquals(48, params.rec.imageHeight)
            assertEquals(true, params.rec.useSpaceChar)
        }
        val dictionary = parseOcrDictionary(asset(OcrModelPack.Standard.dictionaryAsset))
        assertEquals(18_708, dictionary.size)
        assertTrue("。" in dictionary)
    }

    @Test fun missingParametersUseDefaultsAndMalformedOnesFail() {
        val params = OcrParams.parse("""{"det":{"thresh":0.25},"future":1}""")
        assertEquals(0.25f, params.det.thresh)
        assertEquals(0.6f, params.det.boxThresh)
        assertEquals("BGR", params.rec.channelOrder)
        assertThrows(OcrException::class.java) { OcrParams.parse("{") }
        assertThrows(OcrException::class.java) { parseOcrDictionary(ByteArray(0)) }
        assertEquals(listOf("a", " ", "b"), parseOcrDictionary("a\n \nb\n".toByteArray()))
    }

    @Test fun removesTheOnnxRuntimeTelemetryProvider() {
        val document = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File("src/main/AndroidManifest.xml"))
        val providers = document.getElementsByTagName("provider")
        val telemetry = (0 until providers.length).map { providers.item(it) as Element }
            .single { it.getAttribute("android:name") == "ai.onnxruntime.TelemetryInitializer" }
        assertEquals("remove", telemetry.getAttribute("tools:node"))
    }

    // Pixels

    @Test fun writesPlanesInModelChannelOrder() {
        val image = PixelImage(1, 1, intArrayOf(0xffff8000.toInt()))
        fun planes(order: String) = FloatBuffer.allocate(3).also {
            image.writeTensor(it, 0, 1, 1, 1, PixelNormalization(order, 1f / 255, listOf(0.5f, 0.5f, 0.5f), listOf(0.5f, 0.5f, 0.5f)))
        }.array()
        assertArrayEquals(floatArrayOf(-1f, 0.00392f, 1f), planes("BGR"), 1e-4f)
        assertArrayEquals(floatArrayOf(1f, 0.00392f, -1f), planes("RGB"), 1e-4f)
    }

    @Test fun resizesLikeOpenCvAndLeavesPaddingAlone() {
        val image = PixelImage(2, 1, intArrayOf(black, white))
        val target = FloatBuffer.allocate(3 * 5).apply { array().fill(-9f) }
        image.writeTensor(target, 0, 4, 1, 5, PixelNormalization("BGR", 1f, listOf(0f, 0f, 0f), listOf(1f, 1f, 1f)))
        // Sample centers at -0.25, 0.25, 0.75 and 1.25, clamped to the image.
        assertArrayEquals(floatArrayOf(0f, 64f, 191f, 255f, -9f), target.array().copyOfRange(0, 5), 0f)
    }

    @Test fun turnsVerticalCropsCounterclockwise() {
        val image = PixelImage(3, 3, IntArray(9) { it })
        assertArrayEquals(intArrayOf(1, 2, 4, 5, 7, 8), image.crop(1, 0, 2, 3, rotate = false).pixels)
        val turned = image.crop(1, 0, 2, 3, rotate = true)
        assertEquals(3 to 2, turned.width to turned.height)
        // The top right pixel becomes the top left one.
        assertArrayEquals(intArrayOf(2, 5, 8, 1, 4, 7), turned.pixels)
    }

    // Detection

    @Test fun detectorInputIsAMultipleOf32WithinTheLimit() {
        assertEquals(1088 to 1536, DbTextDetector.inputSize(1448, 2048, 1536))
        assertEquals(96 to 32, DbTextDetector.inputSize(100, 10, 1536))
    }

    @Test fun findsUnclipsAndScalesTextRegions() {
        val map = map(40, 20) {
            fill(5..24, 5..8, 0.9f)
            fill(30..39, 5..8, 0.4f) // below the box threshold
            fill(0..1, 15..19, 0.9f) // too thin
        }
        val box = DbTextDetector.boxes(map, OcrParams.Detection(), imageWidth = 80, imageHeight = 60).single()
        val distance = 20 * 4 * 1.6 / 48
        assertEquals(0.9f, box.score, 1e-4f)
        assertEquals((5 - distance) * 2, box.rect.left, 1e-4)
        assertEquals((5 - distance) * 3, box.rect.top, 1e-4)
        assertEquals((25 + distance) * 2, box.rect.right, 1e-4)
        assertEquals((9 + distance) * 3, box.rect.bottom, 1e-4)
    }

    @Test fun joinsDiagonalNeighboursAndClampsToTheImage() {
        val map = map(16, 16) {
            fill(0..5, 0..5, 1f)
            fill(6..11, 6..11, 1f)
        }
        val box = DbTextDetector.boxes(map, OcrParams.Detection(boxThresh = 0.4f), 16, 16).single()
        assertEquals(OcrRect(0.0, 0.0, 16.0, 16.0), box.rect)
    }

    @Test fun limitsTheNumberOfBoxes() {
        val map = map(64, 8) { for (x in 0 until 64 step 8) fill(x..x + 3, 2..5, 1f) }
        assertEquals(8, DbTextDetector.boxes(map, OcrParams.Detection(), 64, 8).size)
        assertEquals(3, DbTextDetector.boxes(map, OcrParams.Detection(maxCandidates = 3), 64, 8).size)
    }

    // Recognition

    @Test fun picksTheBestClassPerStep() {
        val output = FloatBuffer.wrap(
            floatArrayOf(9f, 9f, 9f, 0.7f, 0.2f, 0.1f, 0.1f, 0.3f, 0.6f, 0.4f, 0.3f, 0.3f, 0.3f, 0.45f, 0.25f),
        )
        val steps = CtcTextRecognizer.argmax(output, offset = 3, steps = 4, classes = 3)
        assertArrayEquals(intArrayOf(0, 2, 0, 1), steps.indices)
        assertArrayEquals(floatArrayOf(0.7f, 0.6f, 0.4f, 0.45f), steps.probabilities, 0f)
    }

    @Test fun decodesRepeatsBlanksAndSpaces() {
        val decoded = CtcTextRecognizer.decode(steps(0, 1, 1, 0, 1, 2, 2, 2, 3), listOf("あ", "い"))
        assertEquals(
            listOf(
                DecodedCharacter("あ", 1, 2, 0.9f), DecodedCharacter("あ", 4, 4, 0.9f),
                DecodedCharacter("い", 5, 7, 0.9f), DecodedCharacter(" ", 8, 8, 0.9f),
            ),
            decoded,
        )
        assertTrue(CtcTextRecognizer.decode(steps(0, 0), listOf("あ")).isEmpty())
    }

    @Test fun batchesRespectSizeAndPaddedWidth() {
        val params = OcrParams.Recognition()
        assertEquals(listOf(0..1, 2..3, 4..4), CtcTextRecognizer.batches(List(5) { 100 }, params.copy(batchSize = 2)))
        // Four at the minimum width of 320 reach the limit of 1280.
        assertEquals(listOf(0..3, 4..6), CtcTextRecognizer.batches(List(7) { 100 }, params))
        assertEquals(listOf(0..1, 2..2), CtcTextRecognizer.batches(List(3) { 500 }, params))
        assertEquals(listOf(0..0, 1..1), CtcTextRecognizer.batches(listOf(3200, 3200), params))
        assertTrue(CtcTextRecognizer.batches(emptyList(), params).isEmpty())
        assertEquals(320, CtcTextRecognizer.paddedWidth(10, params))
        assertEquals(456, CtcTextRecognizer.paddedWidth(321, params))
        assertEquals(3200, CtcTextRecognizer.paddedWidth(3199, params))
    }

    @Test fun placesGlyphsFromPeaksWithoutInk() {
        val japanese = listOf("あ", "い", "う").mapIndexed { index, text -> DecodedCharacter(text, index * 4 + 1, index * 4 + 1, 1f) }
        // Centers at 12, 44 and 76 give a pitch of 32.
        assertEquals(listOf(Span(0.0, 92.0 / 3), Span(92.0 / 3, 184.0 / 3), Span(184.0 / 3, 92.0)).map { it.start.toInt() },
            CtcTextRecognizer.glyphSpans(japanese, 8.0, 200.0).map { it.start.toInt() })
        val latin = listOf(DecodedCharacter("a", 0, 0, 1f), DecodedCharacter("b", 2, 2, 1f))
        assertEquals(listOf(Span(0.0, 12.0), Span(12.0, 28.0)), CtcTextRecognizer.glyphSpans(latin, 8.0, 200.0))
        assertEquals(listOf(Span(0.0, 50.0)), CtcTextRecognizer.glyphSpans(latin.take(1), 8.0, 50.0))
    }

    @Test fun halfwidthKatakanaIsNotFullwidth() {
        assertTrue(CtcTextRecognizer.isFullwidth("漢"))
        assertTrue(CtcTextRecognizer.isFullwidth("。"))
        assertTrue(!CtcTextRecognizer.isFullwidth("ｱ") && !CtcTextRecognizer.isFullwidth("a"))
    }

    // Glyph placement

    @Test fun alignsGlyphCellsToTheInkAndLeavesOutFurigana() {
        for (inverted in listOf(false, true)) {
            // Peaks are up to 4 px off and the fourth character was missed.
            val centers = doubleArrayOf(39.0, 66.0, 99.0, 162.0, 188.0)
            val result = InkLayout.layout(lineStrip(inverted), centers, fullwidth = true)
            assertNotNull(result)
            val expected = listOf(20, 50, 80, 140, 170)
            result!!.spans.forEachIndexed { index, span ->
                assertTrue("$span", abs(span.start - expected[index]) <= 3 && abs(span.end - expected[index] - 30) <= 3)
            }
            assertTrue("${result.cross}", result.cross.start in 14.0..20.0 && result.cross.end in 44.0..52.0)
        }
    }

    @Test fun placesProportionalTextBetweenPeaks() {
        val result = InkLayout.layout(lineStrip(false), doubleArrayOf(35.0, 65.0, 185.0), fullwidth = false)!!
        assertEquals(listOf(Span(23.0, 50.0), Span(50.0, 125.0), Span(125.0, 197.0)), result.spans)
    }

    @Test fun blankStripsHaveNoLayout() {
        assertNull(InkLayout.layout(PixelImage(50, 20, IntArray(1000) { white }), doubleArrayOf(10.0), true))
        assertNull(InkLayout.layout(lineStrip(false), doubleArrayOf(), true))
    }

    /** Six characters of 24 px in 30 px cells from x = 20, with smaller furigana above two of them. */
    private fun lineStrip(inverted: Boolean): PixelImage {
        val width = 220
        val height = 60
        val pixels = IntArray(width * height) { if (inverted) black else white }
        fun fill(xs: IntRange, ys: IntRange) {
            for (y in ys) for (x in xs) pixels[y * width + x] = if (inverted) white else black
        }
        for (cell in 0 until 6) fill(20 + cell * 30 + 3..20 + cell * 30 + 26, 20..43)
        fill(55..62, 4..11)
        fill(67..74, 4..11)
        return PixelImage(width, height, pixels)
    }

    private fun steps(vararg indices: Int) = CtcSteps(indices, FloatArray(indices.size) { 0.9f })

    private class MapBuilder(val width: Int, val values: FloatArray) {
        fun fill(xs: IntRange, ys: IntRange, value: Float) {
            for (y in ys) for (x in xs) values[y * width + x] = value
        }
    }

    private fun map(width: Int, height: Int, build: MapBuilder.() -> Unit) =
        ProbabilityMap(width, height, MapBuilder(width, FloatArray(width * height)).apply(build).values)

    private fun asset(path: String) = File("src/main/assets/$path").readBytes()
}
