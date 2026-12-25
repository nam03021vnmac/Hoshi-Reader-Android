package moe.antimony.hoshi.features.pdf.text

/** Characters as PDFium reports them, placed by the cell each one fills. */
internal class PdfTestPage(private val width: Float = 400f, private val height: Float = 600f) {
    private class Placed(val codeUnits: List<Int>, val left: Float, val top: Float, val size: Float, val advance: Float)

    private val placed = mutableListOf<Placed?>()

    /** A column from its top right corner downwards. */
    fun vertical(text: String, right: Float, top: Float, size: Float = 20f) = apply {
        text.codePoints().toArray().forEachIndexed { index, codePoint -> add(codePoint, right - size, top - index * size, size, size) }
        placed += null
    }

    /** A row from its top left corner. Letters take half the size. */
    fun horizontal(text: String, left: Float, top: Float, size: Float = 20f) = apply {
        var x = left
        text.codePoints().forEach { codePoint ->
            val advance = if (codePoint < 0x100) size / 2 else size
            add(codePoint, x, top, size, advance)
            x += advance
        }
        placed += null
    }

    private fun add(codePoint: Int, left: Float, top: Float, size: Float, advance: Float) {
        placed += Placed(Character.toChars(codePoint).map { it.code }, left, top, size, advance)
    }

    fun shuffled(seed: Int) = apply { placed.shuffle(java.util.Random(seed.toLong())) }

    fun raw(): PdfRawText {
        val codes = mutableListOf<Int>()
        val values = mutableListOf<Float>()
        placed.forEach { item ->
            if (item == null) {
                codes += 0
                repeat(PdfRawText.VALUES) { values += 0f }
            } else {
                val bottom = item.top - item.size
                item.codeUnits.forEach { unit ->
                    codes += unit
                    values += listOf(
                        item.left, bottom + 0.12f * item.size, item.size, 0f, 0f, item.size,
                        item.left + 0.1f * item.advance, bottom + 0.1f * item.size, item.left + 0.9f * item.advance, item.top - 0.1f * item.size,
                    )
                }
            }
        }
        return PdfRawText(codes.toIntArray(), values.toFloatArray())
    }

    fun layer(geometry: PdfPageGeometry = PdfPageGeometry(0f, 0f, width, height)): PdfTextLayer =
        checkNotNull(EmbeddedTextExtractor.extract(raw(), geometry, pageIndex = 0))
}

internal fun PdfTextLayer.mainText(): List<String> = lines.filterNot { it.isRuby }.map { it.text }

internal fun PdfTextLayer.tap(x: Float, y: Float): String? =
    PdfTextScanner.hitTest(this, x, y)?.let { PdfTextScanner.scan(this, it, 16, scanNonJapaneseText = true)?.text }
