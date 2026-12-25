package moe.antimony.hoshi.features.pdf

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.os.Bundle
import android.os.Debug
import android.os.SystemClock
import androidx.core.graphics.createBitmap
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.random.Random
import moe.antimony.hoshi.features.pdf.engine.PdfDocumentFile
import moe.antimony.hoshi.features.pdf.engine.PdfOpenException
import moe.antimony.hoshi.features.pdf.text.EmbeddedTextQuality
import moe.antimony.hoshi.features.pdf.text.PdfRect
import moe.antimony.hoshi.features.pdf.text.PdfTextLayer
import moe.antimony.hoshi.features.pdf.text.PdfTextScanner
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Generated PDFs only (public-domain text in a subset of Noto Serif JP). Works in its own cache folder.
 *
 * `vertical.pdf`: plain, size in the text matrix, two tiers, columns drawn in random order, drawn sideways and turned
 * upright by 90 and 270 degrees, cropped, cropped and turned by 180 degrees. `horizontal.pdf`: one column, two columns, rotated, cropped.
 */
class PdfDocumentDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val folder = File(instrumentation.targetContext.cacheDir, "pdf-device-test")
    private val text = listOf(
        "吾輩は猫である。名前はまだ無い。どこで生れたかとんと見当がつかぬ。",
        "何でも薄暗いじめじめした所で「ニャーニャー」泣いていた事だけは記憶している。",
        "吾輩はここで始めて人間というものを見た。",
        "しかもあとで聞くとそれは書生という人間中で一番獰悪な種族であったそうだ。",
        "この書生というのは時々我々を捕えて煮て食うという話である。",
        "𠮟られても、𩸽を食べる。",
    ).joinToString("").repeat(3)

    @Before fun prepare() { folder.mkdirs() }

    @After fun clean() { folder.deleteRecursively() }

    private fun fixture(name: String): File = folder.resolve(name).also { file ->
        instrumentation.context.assets.open("pdf/$name").use { input -> file.outputStream().use(input::copyTo) }
    }

    private fun PdfTextLayer.body() = lines.filter { !it.isRuby && it.glyphs.size > 3 && "Don" !in it.text }

    @Test fun textIsReadInOrderOnEveryPage() {
        PdfDocumentFile.open(fixture("vertical.pdf")).use { document ->
            assertEquals(8, document.pageCount)
            assertEquals("Hoshi PDF fixture vertical", document.title)
            repeat(document.pageCount) { page ->
                val layer = checkNotNull(document.embeddedText(page))
                val body = layer.body()
                assertTrue("page $page is vertical", body.all { it.isVertical })
                val read = body.joinToString("") { it.text }
                if (page < 6) assertEquals("page $page", text.take(read.length), read)
                assertTrue("page $page has ${read.length} characters", read.length > 150)
                assertTrue("page $page has furigana", layer.lines.any { it.isRuby && it.text == "わがはい" })
                val size = checkNotNull(document.pageSize(page))
                assertTrue(EmbeddedTextQuality.isUsable(layer, PdfRect(0f, 0f, size.width, size.height)))
            }
        }
        PdfDocumentFile.open(fixture("horizontal.pdf")).use { document ->
            repeat(document.pageCount) { page ->
                val layer = checkNotNull(document.embeddedText(page))
                val read = layer.body().joinToString("") { it.text }
                if (page < 3) assertEquals("page $page", text.take(read.length), read)
                assertTrue(layer.lines.any { "quick" in it.text })
            }
        }
    }

    /** Every glyph box holds the ink of its character, and nearly no ink is outside of the boxes. */
    @Test fun boxesAreWhereTheCharactersAreDrawn() {
        for (name in listOf("vertical.pdf", "horizontal.pdf")) PdfDocumentFile.open(fixture(name)).use { document ->
            repeat(document.pageCount) { page ->
                val size = checkNotNull(document.pageSize(page))
                val bitmap = createBitmap((size.width * SCALE).roundToInt(), (size.height * SCALE).roundToInt())
                assertTrue(document.render(page, bitmap, Rect(0, 0, bitmap.width, bitmap.height), bitmap.width, bitmap.height))
                val pixels = IntArray(bitmap.width * bitmap.height)
                bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                val ink = BooleanArray(pixels.size) { Color.red(pixels[it]) < 128 }
                val covered = BooleanArray(pixels.size)
                var empty = 0
                var glyphs = 0
                checkNotNull(document.embeddedText(page)).lines.forEach { line ->
                    line.glyphs.forEach { glyph ->
                        val left = (glyph.rect.left * SCALE).toInt().coerceIn(0, bitmap.width)
                        val right = (glyph.rect.right * SCALE).roundToInt().coerceIn(0, bitmap.width)
                        val top = ((size.height - glyph.rect.top) * SCALE).toInt().coerceIn(0, bitmap.height)
                        val bottom = ((size.height - glyph.rect.bottom) * SCALE).roundToInt().coerceIn(0, bitmap.height)
                        var found = false
                        for (y in top until bottom) for (x in left until right) {
                            covered[y * bitmap.width + x] = true
                            found = found || ink[y * bitmap.width + x]
                        }
                        glyphs++
                        // A crop box can cut through a character and leave only its blank edge
                        val isCut = (right - left) * (bottom - top) < 0.9f * glyph.rect.width * glyph.rect.height * SCALE * SCALE
                        if (!found && !isCut) empty++
                    }
                }
                val outside = ink.indices.count { ink[it] && !covered[it] }
                val share = outside.toDouble() / ink.count { it }
                report("$name page $page: $glyphs glyphs, $empty without ink, ${"%.3f".format(share * 100)}% of ink outside")
                assertEquals("$name page $page", 0, empty)
                assertTrue("$name page $page has ${share * 100}% of its ink outside of the boxes", share < 0.02)
                bitmap.recycle()
            }
        }
    }

    @Test fun lookupsStartAtTheTappedWord() {
        PdfDocumentFile.open(fixture("vertical.pdf")).use { document ->
            for (page in 0 until document.pageCount) {
                val layer = checkNotNull(document.embeddedText(page))
                val line = layer.lines.indexOfFirst { "𩸽" in it.text }
                val glyph = layer.lines[line].glyphs.first { it.character == "𩸽" }.rect
                val hit = checkNotNull(PdfTextScanner.hitTest(layer, glyph.centerX, glyph.centerY))
                val scan = checkNotNull(PdfTextScanner.scan(layer, hit, 16, scanNonJapaneseText = true))
                assertTrue(scan.text, "𩸽を食べる".startsWith(scan.text) || scan.text.startsWith("𩸽を食べる"))
                assertEquals("𩸽", scan.sentence.substring(scan.clozeOffset, scan.clozeOffset + 2))
                val ruby = layer.lines.first { it.isRuby && it.text == "わがはい" }.glyphs[2].rect
                val base = checkNotNull(PdfTextScanner.hitTest(layer, ruby.centerX, ruby.centerY))
                assertTrue(checkNotNull(PdfTextScanner.scan(layer, base, 16, true)).text.startsWith("吾輩は"))
            }
        }
        PdfDocumentFile.open(fixture("horizontal.pdf")).use { document ->
            val layer = checkNotNull(document.embeddedText(0))
            val line = layer.lines.first { "quick" in it.text }
            val inside = line.glyphs[line.text.indexOf("quick") + 2].rect
            val hit = checkNotNull(PdfTextScanner.hitTest(layer, inside.centerX, inside.centerY))
            assertTrue(checkNotNull(PdfTextScanner.scan(layer, hit, 16, true)).text.startsWith("quick"))
        }
    }

    @Test fun documentsAreUsedFromSeveralThreads() {
        val vertical = PdfDocumentFile.open(fixture("vertical.pdf"))
        val horizontal = PdfDocumentFile.open(fixture("horizontal.pdf"))
        val expected = List(8) { vertical.embeddedText(it) }
        val threads = Executors.newFixedThreadPool(6)
        val started = SystemClock.elapsedRealtime()
        try {
            val work = List(180) { index ->
                threads.submit {
                    val document = if (index % 3 == 0) horizontal else vertical
                    val page = index % document.pageCount
                    if (index % 2 == 0) {
                        val layer = document.embeddedText(page)
                        if (document === vertical) assertEquals(expected[page], layer)
                    } else {
                        checkNotNull(document.renderImage(page, 800)).recycle()
                    }
                }
            }
            work.forEach { it.get(60, TimeUnit.SECONDS) }
            report("180 extractions and renderings on 6 threads took ${SystemClock.elapsedRealtime() - started} ms")
            // Closing waits for running work, later calls find nothing
            val racing = List(12) { threads.submit { vertical.renderImage(it % 8, 1600)?.recycle() } }
            vertical.close()
            racing.forEach { it.get(60, TimeUnit.SECONDS) }
            assertEquals(null, vertical.embeddedText(0))
        } finally {
            threads.shutdownNow()
            vertical.close()
            horizontal.close()
        }
    }

    @Test fun aRegionIsTheSamePartOfTheWholePage() {
        PdfDocumentFile.open(fixture("vertical.pdf")).use { document ->
            for (page in listOf(0, 4, 7)) {
                val size = checkNotNull(document.pageSize(page))
                val width = (size.width * 3).roundToInt()
                val height = (size.height * 3).roundToInt()
                val whole = createBitmap(width, height)
                document.render(page, whole, Rect(0, 0, width, height), width, height)
                val region = Rect(300, 420, 812, 932)
                val part = createBitmap(512, 512)
                document.render(page, part, region, width, height)
                val expected = Bitmap.createBitmap(whole, 300, 420, 512, 512)
                // Characters can land a pixel apart when only a part of the page is drawn
                val differing = (0 until 512).sumOf { y -> (0 until 512).count { part.getPixel(it, y) != expected.getPixel(it, y) } }
                val worst = (0 until 512).maxOf { y -> (0 until 512).maxOf { abs(Color.red(part.getPixel(it, y)) - Color.red(expected.getPixel(it, y))) } }
                report("Region of page $page: $differing pixels differ, by up to $worst of 255")
                assertTrue("page $page: $differing pixels differ by up to $worst", differing < 512 * 512 / 50)
            }
        }
    }

    @Test fun readingAWholeBookOfScansKeepsMemoryBounded() {
        val file = folder.resolve("scans.pdf")
        val random = Random(1)
        android.graphics.pdf.PdfDocument().run {
            repeat(40) { index ->
                val noise = Bitmap.createBitmap(IntArray(1000 * 1000) { random.nextInt() or (0xff shl 24) }, 1000, 1000, Bitmap.Config.ARGB_8888)
                val page = startPage(android.graphics.pdf.PdfDocument.PageInfo.Builder(1000, 1000, index).create())
                page.canvas.drawBitmap(noise, 0f, 0f, null)
                finishPage(page)
                noise.recycle()
            }
            file.outputStream().use(::writeTo)
            close()
        }
        PdfDocumentFile.open(file).use { document ->
            val before = Debug.getNativeHeapAllocatedSize()
            var most = 0L
            repeat(document.pageCount) { page ->
                checkNotNull(document.renderImage(page, 200)).recycle()
                most = maxOf(most, Debug.getNativeHeapAllocatedSize() - before)
            }
            report("${file.length() shr 20} MB in 40 pages took up to ${most shr 20} MB")
            assertTrue("${most shr 20} MB", most < file.length() * 2 / 3 + (24L shl 20))
        }
    }

    @Test fun filesThatCannotBeReadSayWhy() {
        val broken = folder.resolve("broken.pdf").apply { writeText("%PDF-1.7\nnothing here") }
        assertThrows(PdfOpenException.Unreadable::class.java) { PdfDocumentFile.open(broken) }
        val empty = folder.resolve("empty.pdf").apply { writeText("") }
        assertThrows(PdfOpenException.Unreadable::class.java) { PdfDocumentFile.open(empty) }
        assertThrows(PdfOpenException.PasswordProtected::class.java) { PdfDocumentFile.open(fixture("locked.pdf")) }
    }

    @Test fun measureExtraction() {
        PdfDocumentFile.open(fixture("vertical.pdf")).use { document ->
            document.embeddedText(0)
            val times = List(8) { page ->
                val started = SystemClock.elapsedRealtimeNanos()
                document.embeddedText(page)
                (SystemClock.elapsedRealtimeNanos() - started) / 1e6
            }
            report("Extraction per page in ms: ${times.map { "%.1f".format(it) }}")
        }
    }

    private companion object {
        const val SCALE = 3f
    }
}

/** Shown by `am instrument -r`, also on phones that turn the system log off. */
internal fun report(message: String) =
    InstrumentationRegistry.getInstrumentation().sendStatus(0, Bundle().apply { putString("measured", message) })
