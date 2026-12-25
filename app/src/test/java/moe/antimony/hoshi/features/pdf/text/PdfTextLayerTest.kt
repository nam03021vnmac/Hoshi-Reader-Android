package moe.antimony.hoshi.features.pdf.text

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PdfTextLayerTest {
    private val columns = listOf("吾輩は猫である。名前", "はまだ無い。どこで生", "れたかとんと見当がつ", "かぬ。何でも薄暗い所")

    private fun verticalPage() = PdfTestPage().apply {
        columns.forEachIndexed { index, text -> vertical(text, right = 380f - index * 34f, top = 560f) }
    }

    @Test fun verticalColumnsReadRightToLeftInAnyDrawingOrder() {
        for (page in listOf(verticalPage(), verticalPage().shuffled(3))) {
            val layer = page.layer()
            assertEquals(columns, layer.mainText())
            assertTrue(layer.lines.all { it.isVertical })
            assertEquals(1, layer.lines.map { it.blockIndex }.distinct().size)
            assertEquals(40, layer.characterCount)
            val rect = layer.lines.first().glyphs.first().rect
            assertEquals(360f, rect.left, 0.01f)
            assertEquals(560f, rect.top, 0.01f)
            assertEquals(20f, rect.width, 0.01f)
            assertEquals(20f, rect.height, 0.01f)
        }
    }

    @Test fun aLookupContinuesInTheNextColumnWithItsSentence() {
        val layer = verticalPage().layer()
        // 名, the ninth character of the first column
        val hit = PdfTextScanner.hitTest(layer, 370f, 390f)!!
        val result = PdfTextScanner.scan(layer, hit, 16, scanNonJapaneseText = true)!!
        assertEquals("名前はまだ無い", result.text)
        assertEquals("名前はまだ無い。", result.sentence)
        assertEquals(0, result.clozeOffset)
        assertTrue(result.isVertical)
        assertEquals(listOf(0, 0, 1), result.glyphs(3).map { it.line })
        assertEquals("猫である", layer.tap(370f, 490f))
        assertNull(PdfTextScanner.hitTest(layer, 100f, 100f))
    }

    @Test fun tiersAndHorizontalColumnsAreSeparateBlocks() {
        val tiers = PdfTestPage().apply {
            columns.forEachIndexed { index, text -> vertical(text, 380f - index * 34f, 570f) }
            columns.forEachIndexed { index, text -> vertical(text.reversed(), 380f - index * 34f, 270f) }
        }.layer()
        assertEquals(columns + columns.map { it.reversed() }, tiers.mainText())
        assertEquals(2, tiers.lines.map { it.blockIndex }.distinct().size)
        assertEquals("所", tiers.tap(268f, 380f))

        val rows = listOf("国境の長いトンネ", "ルを抜けると雪国", "であった。夜の底")
        val page = PdfTestPage(width = 440f).apply {
            rows.forEachIndexed { index, text -> horizontal(text, 20f, 560f - index * 32f) }
            rows.forEachIndexed { index, text -> horizontal(text.reversed(), 240f, 560f - index * 32f) }
        }.layer()
        assertEquals(rows + rows.map { it.reversed() }, page.mainText())
        assertFalse(page.lines.any { it.isVertical })
        assertEquals("底", page.tap(170f, 486f))
    }

    @Test fun tiersCloserThanASpaceStayApart() {
        fun page(columns: Int) = PdfTestPage().apply {
            repeat(columns) { vertical("上段の文字列", 380f - it * 34f, 560f) }
            repeat(columns) { vertical("下段の続き", 380f - it * 34f, 560f - 6 * 20f - 26f) }
        }.layer().mainText()
        assertEquals(List(4) { "上段の文字列" } + List(4) { "下段の続き" }, page(4))
        assertEquals("one line with a space in it", listOf("上段の文字列下段の続き"), page(1))
    }

    @Test fun aHeadingAcrossTwoColumnsLeavesThemApart() {
        val heading = "二段組みの頁にまたがる見出しの行"
        val layer = PdfTestPage().apply {
            horizontal(heading, 20f, 580f)
            repeat(4) { row ->
                horizontal("左の段の文字", 20f, 540f - row * 30)
                horizontal("右の段の文字", 200f, 540f - row * 30)
            }
            horizontal(heading, 20f, 400f)
            horizontal("終わり", 20f, 370f)
        }.layer()
        assertEquals(listOf(heading) + List(4) { "左の段の文字" } + List(4) { "右の段の文字" } + heading + "終わり", layer.mainText())
        assertEquals(listOf(0, 1, 1, 1, 1, 2, 2, 2, 2, 3, 3), layer.lines.map { it.blockIndex })
    }

    @Test fun aTapOnFuriganaLooksUpTheWordItBelongsTo() {
        val layer = PdfTestPage().apply {
            columns.forEachIndexed { index, text -> vertical(text, 380f - index * 34f, 560f) }
            vertical("わがはい", right = 390f, top = 560f, size = 10f)
            vertical("なまえ", right = 390f, top = 403f, size = 10f)
        }.layer()
        assertEquals(columns, layer.mainText())
        assertEquals(setOf("わがはい", "なまえ"), layer.lines.filter { it.isRuby }.map { it.text }.toSet())
        assertEquals(40, layer.characterCount)
        assertEquals("吾輩は猫である", layer.tap(385f, 525f))
        assertEquals("名前はまだ無い", layer.tap(385f, 380f))
    }

    @Test fun anEnglishWordIsLookedUpFromItsStart() {
        val text = "He said don't worry"
        val page = PdfTestPage().horizontal(text, 20f, 560f)
        val layer = page.layer()
        // Inside "don't"
        assertEquals("don't", layer.tap(20f + 11.5f * 10, 550f))
        assertEquals("said", layer.tap(20f + 5.5f * 10, 550f))
        val hit = PdfTextScanner.hitTest(layer, 20f + 11.5f * 10, 550f)!!
        val scan = PdfTextScanner.scan(layer, hit, 16, scanNonJapaneseText = true)!!
        assertEquals(text, scan.sentence)
        assertEquals(8, scan.clozeOffset)
        assertNull(PdfTextScanner.scan(layer, hit, 16, scanNonJapaneseText = false))
        // English content looks up phrases, so spaces don't end the scan
        assertEquals("don't worry", PdfTextScanner.scan(layer, hit, 16, scanNonJapaneseText = true, language = "en")?.text)
    }

    @Test fun offsetsCountUtf16UnitsAndCharactersOutsideTheBmpStayWhole() {
        val layer = PdfTestPage().vertical("彼は𠮟られて𩸽を食べた。", 380f, 560f).layer()
        assertEquals("𠮟", layer.lines.single().glyphs[2].character)
        val hit = PdfTextScanner.hitTest(layer, 370f, 560f - 6.5f * 20)!!
        val scan = PdfTextScanner.scan(layer, hit, 16, scanNonJapaneseText = true)!!
        assertEquals("𩸽を食べた", scan.text)
        assertEquals(7, scan.clozeOffset)
        assertEquals("𩸽", scan.sentence.substring(scan.clozeOffset, scan.clozeOffset + 2))
        assertEquals(1, scan.glyphs(2).size)
        assertEquals(2, scan.glyphs(3).size)
    }

    @Test fun rotatedAndCroppedPagesKeepTheirTextUnderTheVisibleGlyphs() {
        val box = PdfPageGeometry(left = 30f, bottom = 40f, right = 390f, top = 580f)
        val cropped = verticalPage().layer(box)
        assertEquals(columns, cropped.mainText())
        assertEquals(330f, cropped.lines.first().glyphs.first().rect.left, 0.01f)
        assertEquals(520f, cropped.lines.first().glyphs.first().rect.top, 0.01f)
        assertEquals(100f to 200f, box.toPage(130f, 240f))
        assertEquals(200f to 260f, box.copy(quarterTurns = 1).toPage(130f, 240f))
        assertEquals(260f to 340f, box.copy(quarterTurns = 2).toPage(130f, 240f))
        assertEquals(340f to 100f, box.copy(quarterTurns = 3).toPage(130f, 240f))
        assertEquals(540f, box.copy(quarterTurns = 1).width, 0f)
    }

    @Test fun textDrawnTwiceAndSpacesAreLeftOut() {
        val layer = PdfTestPage().horizontal("太字 の文章", 20f, 560f).horizontal("太字 の文章", 20.2f, 560f).layer()
        assertEquals(5, layer.characterCount)
    }

    @Test fun onlyReadableTextIsUsed() {
        val bounds = PdfRect(0f, 0f, 400f, 600f)
        assertTrue(EmbeddedTextQuality.isUsable(verticalPage().layer(), bounds))
        val sparse = PdfTestPage().vertical("第一章", 380f, 560f).layer()
        assertFalse(EmbeddedTextQuality.isUsable(sparse, bounds))
        assertTrue(EmbeddedTextQuality.isUsable(sparse, bounds, acceptSparse = true))
        val broken = PdfTestPage().horizontal("\ue001\ue002\ufffd\ue003文章です", 20f, 560f).layer()
        assertFalse(EmbeddedTextQuality.isUsable(broken, bounds, acceptSparse = true))
        val outside = PdfTestPage().horizontal("見えない文章がここにある", 900f, 560f).layer()
        assertFalse(EmbeddedTextQuality.isUsable(outside, bounds))
    }

    @Test fun storedFormatsMatchIos() {
        val layer = PdfTextLayer(pageIndex = 3, source = PdfTextSource.Ocr, engine = "e", lines = listOf(
            PdfTextLine(true, glyphs = listOf(PdfGlyph("猫", PdfRect(1.04f, 2f, 11.04f, 12f)))),
        ))
        val json = Json { encodeDefaults = true }
        val text = json.encodeToString(layer)
        assertEquals("""{"version":1,"pageIndex":3,"source":"ocr","engine":"e","lines":[{"v":true,"r":false,"b":0,"g":[{"c":"猫","r":[1.0,2.0,10.0,10.0]}]}]}""", text)
        val info = Json.decodeFromString<PdfInfo>(
            """{"pageCount":2,"pageSources":["embedded","unknown"],"pageCharacterCounts":[5,null],"forceOCR":true,"ocrPages":[1],"isManga":true,"upscaleImages":true}""",
        )
        assertEquals(listOf(5, null), info.pageCharacterCounts)
        assertTrue(info.isConsistent && info.forceOCR && info.isManga && info.upscaleImages)
        assertEquals(PdfInfo(3, forceOCR = true, isManga = true, upscaleImages = true), info.resetPages(3))
    }
}
