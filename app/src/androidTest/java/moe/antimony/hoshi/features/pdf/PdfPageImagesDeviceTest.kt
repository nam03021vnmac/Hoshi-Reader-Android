package moe.antimony.hoshi.features.pdf

import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.runBlocking
import moe.antimony.hoshi.features.pdf.engine.PdfDocumentFile
import moe.antimony.hoshi.features.pdf.reader.PdfDocumentUpscaleSource
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the upscaler learns about pages, from a PDF written here. */
class PdfPageImagesDeviceTest {
    private val file = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "pdf-images-test.pdf")

    @After fun clean() {
        file.delete()
    }

    /** Pages of 200 by 300 points. /Gray and /Bits are images of 100 by 150 pixels, /Form draws /Gray at twice its size. */
    private fun write(vararg pages: Pair<String, String>) {
        val objects = mutableListOf<String>()
        fun stream(dictionary: String, data: String) = "<< $dictionary /Length ${data.length} >>\nstream\n$data\nendstream"
        val resources = "<< /XObject << /Gray 3 0 R /Bits 4 0 R /Form 5 0 R >> >>"
        objects += "<< /Type /Catalog /Pages 2 0 R >>"
        objects += "<< /Type /Pages /Count ${pages.size} /Kids [${pages.indices.joinToString(" ") { "${6 + it * 2} 0 R" }}] >>"
        val image = "/Type /XObject /Subtype /Image /Width 100 /Height 150"
        objects += stream("$image /ColorSpace /DeviceGray /BitsPerComponent 8", "a".repeat(100 * 150))
        objects += stream("$image /ImageMask true /BitsPerComponent 1", "a".repeat(13 * 150))
        objects += stream("/Type /XObject /Subtype /Form /BBox [0 0 200 300] /Matrix [2 0 0 2 0 0] /Resources $resources", "q 100 0 0 150 0 0 cm /Gray Do Q")
        pages.forEachIndexed { index, (keys, content) ->
            objects += "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 200 300] /Resources $resources /Contents ${7 + index * 2} 0 R $keys >>"
            objects += stream("", content)
        }
        val offsets = mutableListOf<Int>()
        val text = StringBuilder("%PDF-1.4\n")
        objects.forEachIndexed { index, body ->
            offsets += text.length
            text.append("${index + 1} 0 obj\n$body\nendobj\n")
        }
        val table = text.length
        text.append("xref\n0 ${objects.size + 1}\n0000000000 65535 f \n")
        offsets.forEach { text.append("%010d 00000 n \n".format(java.util.Locale.ROOT, it)) }
        text.append("trailer\n<< /Size ${objects.size + 1} /Root 1 0 R >>\nstartxref\n$table\n%%EOF\n")
        file.writeText(text.toString(), Charsets.ISO_8859_1)
    }

    @Test fun imagesAreFoundWhereTheyAreDrawn() {
        write(
            "" to "q 200 0 0 300 0 0 cm /Gray Do Q",
            // Half size, in a form that doubles it again, on a turned and cropped page
            "/Rotate 90 /CropBox [0 0 200 150]" to "q 0.5 0 0 0.5 0 0 cm /Form Do Q q 1 0 0 1 100 0 cm /Form Do Q",
            "" to "q 200 0 0 300 0 0 cm /Gray Do Q q 200 0 0 300 0 0 cm /Bits Do Q",
            "" to "10 10 100 100 re f",
        )
        PdfDocumentFile.open(file).use { document ->
            val scan = checkNotNull(document.pageImages(0)).single()
            assertEquals(listOf(100, 150, false), listOf(scan.width, scan.height, scan.isBitonal))
            assertArrayEquals(floatArrayOf(200f, 0f, 0f, 300f, 0f, 0f), scan.matrix, 0.01f)
            val (small, large) = checkNotNull(document.pageImages(1))
            assertArrayEquals(floatArrayOf(100f, 0f, 0f, 150f, 0f, 0f), small.matrix, 0.01f)
            assertArrayEquals(floatArrayOf(200f, 0f, 0f, 300f, 100f, 0f), large.matrix, 0.01f)
            assertEquals(listOf(false, true), checkNotNull(document.pageImages(2)).map { it.isBitonal })
            assertTrue(checkNotNull(document.pageImages(3)).isEmpty())
            assertNull(document.pageImages(4))

            val source = PdfDocumentUpscaleSource(document)
            val whole = runBlocking { checkNotNull(source.raster(0)) }
            assertEquals(300.0, whole.longSidePoints, 0.01)
            assertEquals(1.0, whole.info.coverage, 0.001)
            assertEquals(0.5, whole.info.pixelsPerPoint, 0.001)
            val cropped = runBlocking { checkNotNull(source.raster(1)) }
            assertEquals("Turning the page doesn't change its size", 200.0, cropped.longSidePoints, 0.01)
            assertEquals(1.0, cropped.info.coverage, 0.001)
            assertEquals(1.0, runBlocking { checkNotNull(source.raster(2)) }.info.bitonalCoverage, 0.001)
            assertEquals(0.0, runBlocking { checkNotNull(source.raster(3)) }.info.coverage, 0.0)
        }
    }
}
