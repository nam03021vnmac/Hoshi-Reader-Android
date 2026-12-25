package moe.antimony.hoshi.features.pdf.upscale

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import javax.imageio.ImageIO
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class UpscalePipelineTest {
    private fun gray(value: Int) = value * 0x010101 or (0xff shl 24)

    private fun noise(width: Int, height: Int) = Random(7).let { random -> IntArray(width * height) { gray(random.nextInt(256)) } }

    /** Like the model, each output pixel depends on everything up to 18 pixels away, and tiles only see their own context. */
    private class SumEngine(private val brightnessShift: Int = 0) : UpscaleTileEngine {
        private lateinit var page: IntArray
        private lateinit var luma: ByteArray
        private var width = 0
        val tiles = mutableListOf<UpscaleTile>()
        var running = false

        override fun begin(pixels: IntArray, paddedWidth: Int, paddedHeight: Int) {
            page = pixels
            width = paddedWidth
            luma = ByteArray((paddedWidth - 36) * (paddedHeight - 36) * 4)
        }

        override fun run(tile: UpscaleTile) {
            tiles += tile
            running = true
            for (y in tile.y until tile.y + tile.height) for (x in tile.x until tile.x + tile.width) {
                val center = page[(y + 18) * width + x + 18] and 0xff
                val corners = listOf(0 to 0, 36 to 0, 0 to 36, 36 to 36).sumOf { (dx, dy) -> page[(y + dy) * width + x + dx] and 0xff }
                val value = ((center * 28 + corners) / 32 + brightnessShift).coerceIn(0, 255).toByte()
                for (row in 0..1) for (column in 0..1) luma[(y * 2 + row) * (width - 36) * 2 + x * 2 + column] = value
            }
        }

        override fun finish() {
            running = false
        }

        override fun read(output: ByteArray) {
            check(!running)
            luma.copyInto(output)
        }

        override fun close() = Unit
    }

    @Test fun tilesCoverEveryPixelOnceWithinTheEngineLimits() {
        for ((width, height) in listOf(1 to 1, 250 to 250, 251 to 499, 1000 to 1451, 37 to 900)) {
            val covered = IntArray(width * height)
            UpscaleTiler.tiles(width, height).forEach { tile ->
                assertTrue(tile.width in 1..250 && tile.height in 1..250 && tile.x % 2 == 0)
                for (y in tile.y until tile.y + tile.height) for (x in tile.x until tile.x + tile.width) covered[y * width + x]++
            }
            assertTrue("$width x $height", covered.all { it == 1 })
        }
    }

    @Test fun paddingMirrorsThePageAlsoWhenItIsSmallerThanTheContext() {
        val padded = UpscaleTiler.pad(IntArray(6) { it }, 3, 2)
        fun at(x: Int, y: Int) = padded[(y + 18) * 39 + x + 18]
        assertEquals(listOf(2, 1, 0, 1, 2, 1, 0), (-2..4).map { at(it, 0) })
        assertEquals(listOf(3, 0, 3, 0), (-1..2).map { at(0, it) })
        assertEquals(padded.size, 39 * 38)
    }

    @Test fun tiledOutputHasNoSeams() = runBlocking {
        val (width, height) = 533 to 301
        val pixels = noise(width, height)
        val engine = SumEngine()
        val output = UpscaleTiler.upscale(engine, pixels, width, height)
        assertEquals(6, engine.tiles.size)

        val whole = SumEngine()
        whole.begin(UpscaleTiler.pad(pixels, width, height), width + 36, height + 36)
        whole.run(UpscaleTile(0, 0, width, height))
        whole.finish()
        assertArrayEquals(ByteArray(output.size).also(whole::read), output)
    }

    @Test fun rejectsOutputWithTheWrongBrightness() {
        val pixels = IntArray(300 * 20) { gray(100) }
        assertThrows(UpscaleException::class.java) {
            runBlocking { UpscaleTiler.upscale(SumEngine(brightnessShift = 60), pixels, 300, 20) }
        }
        runBlocking { UpscaleTiler.upscale(SumEngine(brightnessShift = 30), pixels, 300, 20) }
    }

    @Test fun cancellationStopsBetweenTilesAndLeavesTheEngineIdle() = runBlocking {
        val engine = SumEngine()
        val job = Job()
        try {
            withContext(job) {
                UpscaleTiler.upscale(engine, noise(1000, 100), 1000, 100) { if (engine.tiles.size == 2) job.cancel() }
            }
            error("Not cancelled")
        } catch (_: CancellationException) {
        }
        // The tile after the cancellation still ran, the last one didn't.
        assertEquals(3, engine.tiles.size)
        assertFalse(engine.running)
    }

    @Test fun greyPagesTolerateNoiseButNotColour() {
        val page = noise(400, 300)
        assertTrue(MonochromeGuard.isNeutral(page, 400, 300))
        val noisy = page.copyOf().also { for (index in 0 until it.size step 5000) it[index] = 0xff808682.toInt() }
        assertTrue(MonochromeGuard.isNeutral(noisy, 400, 300))
        val accent = page.copyOf().also { for (x in 100 until 104) it[131 * 400 + x] = 0xffc03030.toInt() }
        assertFalse(MonochromeGuard.isNeutral(accent, 400, 300))
        val sepia = IntArray(400 * 300) { 0xfff4eee0.toInt() }
        assertFalse(MonochromeGuard.isNeutral(sepia, 400, 300))
        assertFalse(MonochromeGuard.isNeutral(IntArray(0), 0, 0))
    }

    @Test fun colourComesFromTheSourceAndBrightnessFromTheModel() {
        val color = 0xffb06040.toInt()
        val luma = MonochromeGuard.luma(color)
        val row = IntArray(8)
        val brighter = ByteArray(8 * 6) { (luma + 10).toByte() }
        for (y in 0 until 6) {
            MonochromeGuard.restoreColorRow(brighter, y, IntArray(12) { color }, 4, 3, row)
            assertTrue(row.all { it == 0xffba6a4a.toInt() })
        }
        // Left half grey, right half blue: the colour fades between the two middle source pixels only.
        val halves = IntArray(4) { if (it < 2) gray(100) else 0xff6464c8.toInt() }
        MonochromeGuard.restoreColorRow(ByteArray(16) { 100 }, 0, halves, 4, 1, row)
        val blueness = row.map { (it and 0xff) - (it shr 8 and 0xff) }
        assertEquals(listOf(0, 0, 0), blueness.take(3))
        assertEquals(listOf(100, 100, 100), blueness.takeLast(3))
        assertTrue(blueness.zipWithNext().all { (left, right) -> left <= right })
    }

    @Test fun greyPngDecodesToTheSamePixels() {
        val pixels = ByteArray(301 * 57).also(Random(3)::nextBytes)
        val image = ImageIO.read(ByteArrayInputStream(ByteArrayOutputStream().also { GrayPng.write(pixels, 301, 57, it) }.toByteArray()))
        assertEquals(301, image.width)
        assertEquals(57, image.height)
        assertEquals(1, image.raster.numBands)
        for (y in 0 until 57) for (x in 0 until 301) assertEquals(pixels[y * 301 + x].toInt() and 0xff, image.raster.getSample(x, y, 0))
    }

    @Test fun shrinkingAveragesTheCoveredArea() {
        fun shrink(source: List<IntArray>, width: Int, height: Int): List<List<Int>> {
            val rows = mutableListOf<List<Int>>()
            areaDownscale(source[0].size, source.size, width, height, { y, row -> source[y].copyInto(row) }) { _, row -> rows += row.toList() }
            return rows
        }
        val checkerboard = List(30) { y -> IntArray(20) { x -> gray(if ((x + y) % 2 == 0) 0 else 200) } }
        assertTrue(shrink(checkerboard, 10, 15).flatten().all { it == gray(100) })
        assertEquals(listOf(listOf(gray(20), gray(100))), shrink(listOf(intArrayOf(gray(0), gray(60), gray(120))), 2, 1))
        assertEquals(checkerboard.map { it.toList() }, shrink(checkerboard, 20, 30))
    }

    @Test fun probeMeasuresTheImagesOnThePage() {
        fun scan(add: PageRasterScan.() -> Unit) = PageRasterScan(0.0, 0.0, 400.0, 600.0).apply(add).result()

        val full = scan { addImage(800, 1200, bitonal = false, 400.0, 0.0, 0.0, 600.0, 0.0, 0.0) }
        assertEquals(1.0, full.coverage, 1e-9)
        assertEquals(2.0, full.pixelsPerPoint, 1e-9)

        // Turned by 90 degrees, and flipped below the page's origin.
        val turned = scan { addImage(1200, 800, bitonal = false, 0.0, 600.0, -400.0, 0.0, 400.0, 0.0) }
        assertEquals(full, turned)

        val strips = scan { repeat(3) { addImage(800, 400, bitonal = false, 400.0, 0.0, 0.0, 200.0, 0.0, it * 200.0) } }
        assertEquals(1.0, strips.coverage, 1e-9)
        assertEquals(2.0, strips.pixelsPerPoint, 1e-9)

        val cropped = scan { addImage(800, 1200, bitonal = false, 800.0, 0.0, 0.0, 1200.0, -400.0, 0.0) }
        assertEquals(1.0, cropped.coverage, 1e-9)
        assertEquals(1.0, cropped.pixelsPerPoint, 1e-9)

        val outside = scan { addImage(800, 1200, bitonal = false, 400.0, 0.0, 0.0, 600.0, 500.0, 0.0) }
        assertEquals(PageRasterInfo(), outside)
    }

    @Test fun onlyScansBelowTheDisplayResolutionAreUpscaled() {
        fun decide(coverage: Double = 1.0, bitonal: Double = 0.0, pixelsPerPoint: Double = 2.0, display: Int = 1764) =
            UpscalePolicy.decide(PageRasterInfo(coverage, bitonal, pixelsPerPoint), pageLongSidePoints = 600.0, displayLongSide = display)

        assertEquals(UpscaleDecision.Upscale(1200), decide())
        assertEquals(UpscaleDecision.Skip(UpscaleSkipReason.SharpEnough), decide(display = 1200))
        assertEquals(UpscaleDecision.Skip(UpscaleSkipReason.NotRaster), decide(coverage = 0.6))
        assertEquals(UpscaleDecision.Skip(UpscaleSkipReason.NotRaster), decide(pixelsPerPoint = 0.0))
        assertEquals(UpscaleDecision.Skip(UpscaleSkipReason.Bitonal), decide(bitonal = 0.5))
        assertEquals(UpscaleDecision.Upscale(2048), decide(pixelsPerPoint = 4.0, display = 3000))
    }

    @Test fun bundledModelIsUnchanged() {
        val hashes = mapOf(
            "animevideov3-luma.f16" to "836260ad3abfd991ebcbb6f10b642a5a2e1699fe0144b14a9132d4208f761fff",
            "animevideov3-test.gray" to "6718ead99d5ef7c9404681073420a896667a863bd8fecef3e6af001bb0974632",
        )
        hashes.forEach { (name, expected) ->
            val bytes = File("src/main/assets/upscale/$name").readBytes()
            assertEquals(name, expected, MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) })
        }
    }
}
