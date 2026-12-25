package moe.antimony.hoshi.features.pdf.text

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** A page's characters as PDFium reports them, in user space and drawing order. */
class PdfRawText(
    /** 0 where PDFium inserted a break that isn't in the file. */
    val codePoints: IntArray,
    /** Origin x and y, em square x axis, em square y axis, then the ink box as left, bottom, right, top. */
    val geometry: FloatArray,
) {
    init {
        require(geometry.size == codePoints.size * VALUES) { "${geometry.size} values for ${codePoints.size} characters" }
    }

    companion object {
        const val VALUES = 10
    }
}

/** Builds a text layer from the text a PDF already contains. */
internal object EmbeddedTextExtractor {
    const val ENGINE = "pdfium"

    // Where the em square of a CJK font sits around the baseline
    private const val DESCENT = -0.12f
    private const val ASCENT = 0.88f

    fun extract(raw: PdfRawText, geometry: PdfPageGeometry, pageIndex: Int): PdfTextLayer? {
        val glyphs = mutableListOf<PdfGlyph>()
        val seen = HashSet<String>()
        val builder = LineBuilder()
        var i = 0
        while (i < raw.codePoints.size) {
            val start = i
            val codePoint = raw.codePointAt(i)
            i += if (raw.isSurrogatePair(i)) 2 else 1
            if (codePoint == 0 || Character.isWhitespace(codePoint) || Character.isISOControl(codePoint)) {
                builder.flush()
                continue
            }
            val text = String(Character.toChars(codePoint))
            if (isCombining(codePoint) && glyphs.isNotEmpty()) {
                val previous = glyphs.removeAt(glyphs.lastIndex)
                val combined = previous.copy(character = previous.character + text)
                glyphs += combined
                builder.replaceLast(combined)
                continue
            }
            val rect = cell(raw, start, codePoint, next = i, geometry) ?: continue
            // Bold is often faked by drawing the text twice
            if (!seen.add("$text ${rect.left.roundToInt()} ${rect.bottom.roundToInt()}")) continue
            val glyph = PdfGlyph(text, rect)
            glyphs += glyph
            builder.append(glyph)
        }
        builder.flush()

        // Drawing order isn't reliable for vertical text, so it's only used when positions can't tell
        val lines = LayoutAnalyzer.analyze(GeometricLines.build(glyphs) ?: builder.lines)
        if (lines.isEmpty()) return null
        return PdfTextLayer(pageIndex = pageIndex, source = PdfTextSource.Embedded, engine = ENGINE, lines = lines)
    }

    private fun PdfRawText.isSurrogatePair(index: Int): Boolean =
        index + 1 < codePoints.size && codePoints[index] in 0xd800..0xdbff && codePoints[index + 1] in 0xdc00..0xdfff

    private fun PdfRawText.codePointAt(index: Int): Int =
        if (isSurrogatePair(index)) Character.toCodePoint(codePoints[index].toChar(), codePoints[index + 1].toChar()) else codePoints[index]

    private fun isCombining(codePoint: Int): Boolean =
        codePoint in 0x3099..0x309a || codePoint in 0xfe00..0xfe0f || codePoint in 0xe0100..0xe01ef ||
            Character.getType(codePoint) == Character.NON_SPACING_MARK.toInt()

    /**
     * The character's cell in page space. The ink box PDFium reports is no use for hit testing: 。 covers a
     * corner of its cell and 一 a thin strip. The origin and matrix give the exact em square, in either direction.
     */
    private fun cell(raw: PdfRawText, index: Int, codePoint: Int, next: Int, geometry: PdfPageGeometry): PdfRect? {
        val at = index * PdfRawText.VALUES
        val values = raw.geometry
        val (originX, originY) = values[at] to values[at + 1]
        val (xx, xy) = values[at + 2] to values[at + 3]
        val (yx, yy) = values[at + 4] to values[at + 5]
        val ink = PdfRect(values[at + 6], values[at + 7], values[at + 8], values[at + 9])
        val hasInk = ink.width > 0 && ink.height > 0
        val em = hypot(xx, xy)
        val lineHeight = hypot(yx, yy)

        var rect: PdfRect? = null
        if (em > 0 && lineHeight > 0) {
            val advance = advance(raw, index, next, originX, originY, xx / em, xy / em, em)
            val fullWidth = JapaneseText.isFullWidth(codePoint)
            val width = when {
                // Tightly set text advances by less than the em square
                fullWidth -> advance?.takeIf { it > 0.3f * em && it < em } ?: em
                advance != null -> advance
                hasInk -> along(ink, originX, originY, xx / em, xy / em).coerceIn(0.1f * em, 1.5f * em)
                else -> 0.5f * em
            } / em
            rect = bounds(
                originX + yx * DESCENT, originY + yy * DESCENT,
                xx * width, xy * width, yx * (ASCENT - DESCENT), yy * (ASCENT - DESCENT),
            )
            // Some fonts use a font size that has nothing to do with the size drawn
            if (hasInk && !matches(rect, ink, fullWidth)) rect = null
        }
        val cell = rect ?: ink.takeIf { hasInk } ?: return null
        val (x0, y0) = geometry.toPage(cell.left, cell.bottom)
        val (x1, y1) = geometry.toPage(cell.right, cell.top)
        return PdfRect(min(x0, x1), min(y0, y1), max(x0, x1), max(y0, y1))
            .takeIf { it.left.isFinite() && it.right.isFinite() && it.top.isFinite() && it.bottom.isFinite() && it.width > 0 && it.height > 0 }
    }

    private fun matches(cell: PdfRect, ink: PdfRect, fullWidth: Boolean): Boolean {
        val overlap = max(0f, min(cell.right, ink.right) - max(cell.left, ink.left)) *
            max(0f, min(cell.top, ink.top) - max(cell.bottom, ink.bottom))
        if (overlap < 0.5f * ink.width * ink.height) return false
        return !fullWidth || max(ink.width, ink.height) > 0.1f * max(cell.width, cell.height)
    }

    /** Distance to the next character when it follows on the same baseline. */
    private fun advance(
        raw: PdfRawText, index: Int, next: Int, originX: Float, originY: Float, ux: Float, uy: Float, em: Float,
    ): Float? {
        if (next >= raw.codePoints.size || raw.codePoints[next] == 0 || next == index) return null
        val at = next * PdfRawText.VALUES
        val dx = raw.geometry[at] - originX
        val dy = raw.geometry[at + 1] - originY
        val along = dx * ux + dy * uy
        val across = abs(dy * ux - dx * uy)
        return along.takeIf { across < 0.1f * em && it > 0.05f * em && it < 1.2f * em }
    }

    private fun along(ink: PdfRect, originX: Float, originY: Float, ux: Float, uy: Float): Float = max(
        max((ink.left - originX) * ux, (ink.right - originX) * ux) + max((ink.bottom - originY) * uy, (ink.top - originY) * uy),
        0f,
    )

    private fun bounds(x: Float, y: Float, ax: Float, ay: Float, bx: Float, by: Float): PdfRect {
        val xs = floatArrayOf(x, x + ax, x + bx, x + ax + bx)
        val ys = floatArrayOf(y, y + ay, y + by, y + ay + by)
        return PdfRect(xs.min(), ys.min(), xs.max(), ys.max())
    }

    /** Lines in drawing order. */
    private class LineBuilder {
        val lines = mutableListOf<PdfTextLine>()
        private var glyphs = mutableListOf<PdfGlyph>()
        private var vertical: Boolean? = null

        fun append(glyph: PdfGlyph) {
            val last = glyphs.lastOrNull()
            if (last != null) {
                val dx = abs(glyph.rect.centerX - last.rect.centerX)
                val dy = abs(glyph.rect.centerY - last.rect.centerY)
                val directions = vertical?.let(::listOf) ?: if (dx >= dy) listOf(false, true) else listOf(true, false)
                val direction = directions.firstOrNull { isAdjacent(last.rect, glyph.rect, it) }
                if (direction == null) flush() else vertical = direction
            }
            glyphs += glyph
        }

        fun replaceLast(glyph: PdfGlyph) {
            if (glyphs.isNotEmpty()) glyphs[glyphs.lastIndex] = glyph
        }

        fun flush() {
            if (glyphs.isNotEmpty()) lines += PdfTextLine(isVertical = vertical == true, glyphs = glyphs)
            glyphs = mutableListOf()
            vertical = null
        }

        private fun isAdjacent(last: PdfRect, next: PdfRect, vertical: Boolean): Boolean {
            if (if (vertical) next.centerY >= last.centerY else next.centerX <= last.centerX) return false
            val size = max(last.width, last.height)
            val gap = if (vertical) last.bottom - next.top else next.left - last.right
            val overlap = if (vertical) {
                min(last.right, next.right) - max(last.left, next.left)
            } else {
                min(last.top, next.top) - max(last.bottom, next.bottom)
            }
            val (a, b) = if (vertical) last.width to next.width else last.height to next.height
            return GeometricLines.isSimilarSize(a, b) && gap < 1.5f * size && gap > -0.6f * size && overlap > 0.5f * min(a, b)
        }
    }
}

/** Whether a page's own text can be trusted, many scans carry a broken or partial layer. */
internal object EmbeddedTextQuality {
    const val MIN_GLYPHS = 8
    const val MIN_KNOWN_FRACTION = 0.85
    const val MAX_BROKEN_FRACTION = 0.02
    const val MIN_INSIDE_FRACTION = 0.9
    const val MIN_COVERAGE = 0.01

    /** [acceptSparse] also takes a page with only a few characters, for when nothing better can be made of it. */
    fun isUsable(layer: PdfTextLayer, pageBounds: PdfRect, acceptSparse: Boolean = false): Boolean {
        val glyphs = layer.lines.flatMap(PdfTextLine::glyphs)
        if (glyphs.size < (if (acceptSparse) 1 else MIN_GLYPHS) || pageBounds.width <= 0 || pageBounds.height <= 0) return false
        val total = glyphs.size.toDouble()
        val codePoints = glyphs.map { it.character.codePointAt(0) }
        return codePoints.count(::isKnown) / total >= MIN_KNOWN_FRACTION &&
            codePoints.count { it == 0xfffd || it in 0xe000..0xf8ff } / total <= MAX_BROKEN_FRACTION &&
            glyphs.count { pageBounds.contains(it.rect.centerX, it.rect.centerY) } / total >= MIN_INSIDE_FRACTION &&
            (acceptSparse || glyphs.sumOf { (it.rect.width * it.rect.height).toDouble() } / (pageBounds.width * pageBounds.height) >= MIN_COVERAGE)
    }

    private fun isKnown(codePoint: Int): Boolean =
        // Accented letters and other alphabets are as readable as ASCII, unlike on iOS they count too
        JapaneseText.isJapanese(codePoint) || codePoint in 0x21..0x7e || codePoint in 0x2000..0x206f || codePoint == 0xb7 ||
            codePoint in 0xa1..0x52f || codePoint in 0xac00..0xd7af || codePoint in 0x3100..0x312f || codePoint in 0x2500..0x26ff
}
