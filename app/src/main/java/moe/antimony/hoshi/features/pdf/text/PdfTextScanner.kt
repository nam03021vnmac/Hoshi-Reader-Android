package moe.antimony.hoshi.features.pdf.text

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max

data class PdfGlyphRef(val line: Int, val glyph: Int)

data class PdfScanResult(
    val text: String,
    /** The glyph behind each character of [text], null for a space between words. */
    val characters: List<Pair<String, PdfGlyphRef?>>,
    val sentence: String,
    /** Start of [text] in [sentence], in UTF-16 units. */
    val clozeOffset: Int,
    val firstGlyphRect: PdfRect,
    val isVertical: Boolean,
) {
    /** The glyphs covered by the first [length] UTF-16 units of [text]. */
    fun glyphs(length: Int): List<PdfGlyphRef> {
        var covered = 0
        return characters.takeWhile { (character, _) -> (covered < length).also { covered += character.length } }
            .mapNotNull { it.second }
    }
}

/** Finds what a tap on a page looks up, like `selectText` in `selection.js` does for EPUB pages. */
internal object PdfTextScanner {
    private const val SENTENCE_WINDOW = 500

    // Relative to the line's thickness, a word space is about a quarter of it
    private const val WORD_GAP = 0.12f

    /** The glyph a lookup starts from: the tapped one, its base text for furigana, or the start of its word. */
    fun hitTest(layer: PdfTextLayer, x: Float, y: Float): PdfGlyphRef? {
        // Boxes of recognized lines usually include the furigana beside them, so a direct hit on it wins
        val ruby = nearestGlyph(layer, x, y, ruby = true)
        ruby.inside?.let { baseGlyph(it, layer) }?.let { return it }
        val main = nearestGlyph(layer, x, y, ruby = false)
        (main.inside ?: main.nearest)?.let { return wordStart(it, layer) }
        return ruby.nearest?.let { baseGlyph(it, layer) }
    }

    private fun wordStart(hit: PdfGlyphRef, layer: PdfTextLayer): PdfGlyphRef {
        val line = layer.lines[hit.line]
        val tapped = line.glyphs[hit.glyph].character
        val inWord = JapaneseText.isWordCharacter(tapped) || JapaneseText.isApostrophe(tapped) && hit.glyph > 0 &&
            JapaneseText.isWordCharacter(line.glyphs[hit.glyph - 1].character) && !hasWordGap(line, hit.glyph - 1) &&
            line.glyphs.getOrNull(hit.glyph + 1)?.let { JapaneseText.isWordCharacter(it.character) } == true
        if (!inWord) return hit
        var start = hit.glyph
        var index = hit.glyph
        while (index > 0 && !hasWordGap(line, index - 1)) {
            val character = line.glyphs[index - 1].character
            // An apostrophe is part of the word between letters (don't), not when it opens a quote
            val apostrophe = JapaneseText.isApostrophe(character) && index > 1 &&
                JapaneseText.isWordCharacter(line.glyphs[index - 2].character)
            if (!apostrophe && !JapaneseText.isWordCharacter(character)) break
            index--
            if (!apostrophe) start = index
        }
        return hit.copy(glyph = start)
    }

    /** Whether there's a space after the glyph at [index]. Layers only hold characters that are drawn. */
    private fun hasWordGap(line: PdfTextLine, index: Int): Boolean {
        val glyph = line.glyphs[index]
        val next = line.glyphs.getOrNull(index + 1) ?: return false
        return isSpaced(glyph.character) && isSpaced(next.character) &&
            gap(glyph.rect, next.rect, line.isVertical) > WORD_GAP * line.thickness
    }

    private fun isSpaced(character: String): Boolean =
        character.codePointAt(0).let { !JapaneseText.isFullWidth(it) && !JapaneseText.isJapanese(it) }

    fun scan(
        layer: PdfTextLayer, hit: PdfGlyphRef, maxLength: Int, scanNonJapaneseText: Boolean, language: String = "ja",
    ): PdfScanResult? {
        val hitLine = layer.lines.getOrNull(hit.line) ?: return null
        val hitGlyph = hitLine.glyphs.getOrNull(hit.glyph) ?: return null

        val characters = blockCharacters(layer, hitLine.blockIndex)
        val position = characters.indexOfFirst { it.second == hit }
        val parts = characters.map { it.first }
        if (position < 0 || JapaneseText.isScanBoundary(parts, position, language, scanNonJapaneseText)) return null

        var end = position
        while (end < parts.size && end - position < maxLength && !JapaneseText.isScanBoundary(parts, end, language, scanNonJapaneseText)) end++
        while (JapaneseText.isWhitespace(parts[end - 1])) end--
        val scanned = characters.subList(position, end).toList()

        val lower = max(0, position - SENTENCE_WINDOW)
        val sentence = JapaneseText.sentence(
            parts.subList(lower, (position + SENTENCE_WINDOW).coerceAtMost(parts.size)), position - lower,
        )
        return PdfScanResult(
            text = scanned.joinToString("") { it.first },
            characters = scanned,
            sentence = sentence.text,
            clozeOffset = sentence.offset,
            firstGlyphRect = hitGlyph.rect,
            isVertical = hitLine.isVertical,
        )
    }

    /** The text of a block without furigana, with the spaces its words are set apart by. */
    private fun blockCharacters(layer: PdfTextLayer, blockIndex: Int): List<Pair<String, PdfGlyphRef?>> = buildList {
        layer.lines.forEachIndexed { lineIndex, line ->
            if (line.isRuby || line.blockIndex != blockIndex || line.glyphs.isEmpty()) return@forEachIndexed
            val previous = lastOrNull()?.first
            if (previous != null && isSpaced(previous) && isSpaced(line.glyphs.first().character) && previous !in "-‐") {
                add(" " to null)
            }
            line.glyphs.forEachIndexed { glyphIndex, glyph ->
                add(glyph.character to PdfGlyphRef(lineIndex, glyphIndex))
                if (hasWordGap(line, glyphIndex)) add(" " to null)
            }
        }
    }

    private class Hit(val inside: PdfGlyphRef?, val nearest: PdfGlyphRef?)

    private fun nearestGlyph(layer: PdfTextLayer, x: Float, y: Float, ruby: Boolean): Hit {
        var inside: PdfGlyphRef? = null
        var insideDistance = Float.POSITIVE_INFINITY
        var nearest: PdfGlyphRef? = null
        var nearestDistance = Float.POSITIVE_INFINITY
        layer.lines.forEachIndexed { lineIndex, line ->
            val reach = 0.5f * line.thickness
            if (line.isRuby != ruby || !line.bounds.expanded(reach).contains(x, y)) return@forEachIndexed
            line.glyphs.forEachIndexed { glyphIndex, glyph ->
                val rect = glyph.rect
                if (rect.expanded(0.1f * line.thickness).contains(x, y)) {
                    val distance = hypot(rect.centerX - x, rect.centerY - y)
                    if (distance < insideDistance) {
                        insideDistance = distance
                        inside = PdfGlyphRef(lineIndex, glyphIndex)
                    }
                } else {
                    val distance = hypot(maxOf(rect.left - x, 0f, x - rect.right), maxOf(rect.bottom - y, 0f, y - rect.top))
                    if (distance <= reach && distance < nearestDistance) {
                        nearestDistance = distance
                        nearest = PdfGlyphRef(lineIndex, glyphIndex)
                    }
                }
            }
        }
        return Hit(inside, nearest)
    }

    /** First glyph of the text under a run of furigana, so a tap on the reading looks up the whole word. */
    private fun baseGlyph(rubyRef: PdfGlyphRef, layer: PdfTextLayer): PdfGlyphRef? {
        val ruby = layer.lines[rubyRef.line]
        val vertical = ruby.isVertical
        // One recognized line can hold the readings of several words
        val maxGap = ruby.thickness
        var first = rubyRef.glyph
        var last = rubyRef.glyph
        while (first > 0 && gap(ruby.glyphs[first - 1].rect, ruby.glyphs[first].rect, vertical) < maxGap) first--
        while (last < ruby.glyphs.lastIndex && gap(ruby.glyphs[last].rect, ruby.glyphs[last + 1].rect, vertical) < maxGap) last++
        val run = ruby.glyphs.subList(first, last + 1).map(PdfGlyph::rect).reduce(PdfRect::union)
        fun along(rect: PdfRect) = if (vertical) rect.bottom..rect.top else rect.left..rect.right
        val runRange = along(run)

        // Furigana is right of vertical lines and above horizontal ones
        val baseIndex = layer.lines.indices.filter { index ->
            val line = layer.lines[index]
            !line.isRuby && line.blockIndex == ruby.blockIndex && along(line.bounds).overlaps(runRange)
        }.mapNotNull { index ->
            val bounds = layer.lines[index].bounds
            val distance = if (vertical) run.centerX - bounds.centerX else run.centerY - bounds.centerY
            if (distance > 0) index to distance else null
        }.minByOrNull { it.second }?.first ?: return null

        // Start at the glyph nearest the center of the reading and extend back over the kanji it covers.
        // Recognized furigana drifts along the line, embedded furigana is exactly where it was set
        val glyphs = layer.lines[baseIndex].glyphs
        val center = if (vertical) run.centerY else run.centerX
        val anchor = glyphs.indices.minByOrNull { abs((if (vertical) glyphs[it].rect.centerY else glyphs[it].rect.centerX) - center) }
            ?: return null
        if (!JapaneseText.isIdeograph(glyphs[anchor].character)) {
            val parts = glyphs.map(PdfGlyph::character)
            val start = glyphs.indices.firstOrNull {
                runRange.overlaps(along(glyphs[it].rect)) && !JapaneseText.isScanBoundary(parts, it, "ja", scanNonJapaneseText = true)
            }
            return PdfGlyphRef(baseIndex, start ?: anchor)
        }
        var start = anchor
        while (start > 0 && JapaneseText.isIdeograph(glyphs[start - 1].character)) {
            val previous = along(glyphs[start - 1].rect)
            val margin = (previous.endInclusive - previous.start) * if (layer.source == PdfTextSource.Ocr) 0.5f else -0.2f
            if (!((runRange.start - margin)..(runRange.endInclusive + margin)).overlaps(previous)) break
            start--
        }
        return PdfGlyphRef(baseIndex, start)
    }

    private fun ClosedFloatingPointRange<Float>.overlaps(other: ClosedFloatingPointRange<Float>): Boolean =
        start <= other.endInclusive && other.start <= endInclusive

    /** Between consecutive glyphs along the reading direction. */
    private fun gap(a: PdfRect, b: PdfRect, vertical: Boolean): Float =
        if (vertical) max(a.bottom - b.top, b.bottom - a.top) else max(b.left - a.right, a.left - b.right)
}
