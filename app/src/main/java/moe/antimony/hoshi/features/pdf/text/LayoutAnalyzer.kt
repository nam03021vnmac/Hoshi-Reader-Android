package moe.antimony.hoshi.features.pdf.text

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Turns loose lines of glyphs into ordered text: joins fragments, finds furigana and groups blocks. */
internal object LayoutAnalyzer {
    // Pairwise merging is quadratic, garbage layers can have thousands of fragments
    private const val MAX_MERGED_LINES = 400
    private const val MAX_UPRIGHT_RUN = 4

    /** Lines that have to stop and go on at the same height before the space between them separates two tiers. */
    private const val MIN_GUTTER_LINES = 3

    fun analyze(input: List<PdfTextLine>): List<PdfTextLine> {
        var lines = input.filter { it.glyphs.isNotEmpty() }
        if (lines.isEmpty()) return emptyList()

        val pageVertical = isPageVertical(lines)
        lines = lines.map { if (it.glyphs.size == 1) PdfTextLine(isVertical = pageVertical, glyphs = it.glyphs) else it }
        if (lines.size <= MAX_MERGED_LINES) lines = absorbUprightRuns(mergeCollinear(lines))

        val rubyBase = detectRuby(lines)
        val rubyByBase = rubyBase.entries.groupBy({ it.value }, { it.key })
        val blocks = segments(lines, lines.indices.filter { it !in rubyBase }, pageVertical)
            .flatMap { groupBlocks(lines, it, pageVertical) }
        return blocks.flatMapIndexed { blockIndex, block ->
            block.flatMap { index ->
                val main = lines[index].copy(isRuby = false, blockIndex = blockIndex)
                val ruby = rubyByBase[index].orEmpty().map { lines[it].copy(isRuby = true, blockIndex = blockIndex) }
                listOf(main) + ruby.sortedByDescending { if (it.isVertical) it.bounds.centerX else it.bounds.centerY }
            }
        }
    }

    private fun isPageVertical(lines: List<PdfTextLine>): Boolean {
        val counted = lines.filter { it.glyphs.size >= 2 }.ifEmpty { lines }
        return counted.sumOf { if (it.isVertical) it.glyphs.size else -it.glyphs.size } > 0
    }

    private fun mergeCollinear(input: List<PdfTextLine>): List<PdfTextLine> {
        val lines = input.toMutableList()
        val gutters = gutters(input)
        var i = 0
        while (i < lines.size) {
            val j = lines.indices.firstOrNull { it != i && merge(lines[i], lines[it], gutters) != null }
            if (j == null) {
                i++
                continue
            }
            val merged = checkNotNull(merge(lines[i], lines[j], gutters))
            lines[min(i, j)] = merged
            lines.removeAt(max(i, j))
            i = min(i, j)
        }
        return lines
    }

    /** The space between two fragments of a line, from the end of one to the start of the next. */
    private class Gap(val vertical: Boolean, val end: Float, val start: Float, val size: Float) {
        fun isSame(other: Gap) = vertical == other.vertical &&
            abs(end - other.end) < 0.3f * size && abs(start - other.start) < 0.3f * size
    }

    private fun gapBetween(first: PdfTextLine, second: PdfTextLine): Gap {
        val size = first.glyphs.last().rect.let { max(it.width, it.height) }
        return if (first.isVertical) {
            Gap(true, first.bounds.bottom, second.bounds.top, size)
        } else {
            Gap(false, first.bounds.right, second.bounds.left, size)
        }
    }

    /** Tiers and columns can be closer than the spaces inside a line, but then many lines break at the same place. */
    private fun gutters(lines: List<PdfTextLine>): List<Gap> {
        val gaps = lines.flatMapIndexed { index, a ->
            lines.drop(index + 1).mapNotNull { b ->
                collinear(a, b)?.let { (first, second) -> gapBetween(first, second) }
                    ?.takeIf { abs(it.end - it.start) in 0.8f * it.size..1.5f * it.size }
            }
        }
        return gaps.filter { gap -> gaps.count(gap::isSame) >= MIN_GUTTER_LINES }
    }

    /** [a] and [b] in reading order when they can be parts of one line. */
    private fun collinear(a: PdfTextLine, b: PdfTextLine): Pair<PdfTextLine, PdfTextLine>? {
        if (a.isVertical != b.isVertical) return null
        val vertical = a.isVertical
        val overlap = if (vertical) {
            overlap(a.bounds.left, a.bounds.right, b.bounds.left, b.bounds.right)
        } else {
            overlap(a.bounds.bottom, a.bounds.top, b.bounds.bottom, b.bounds.top)
        }
        if (overlap <= 0.5f * min(a.thickness, b.thickness) || !GeometricLines.isSimilarSize(a.thickness, b.thickness)) return null
        val aFirst = if (vertical) a.bounds.centerY > b.bounds.centerY else a.bounds.centerX < b.bounds.centerX
        return if (aFirst) a to b else b to a
    }

    private fun merge(a: PdfTextLine, b: PdfTextLine, gutters: List<Gap>): PdfTextLine? {
        val (first, second) = collinear(a, b) ?: return null
        val gap = gapBetween(first, second)
        val length = if (gap.vertical) gap.end - gap.start else gap.start - gap.end
        if (length >= 1.5f * gap.size || length <= -0.6f * gap.size || gutters.any(gap::isSame)) return null
        return PdfTextLine(isVertical = a.isVertical, glyphs = first.glyphs + second.glyphs)
    }

    /** Puts short horizontal runs such as the 12 of 12月 back into the vertical line they're set in. */
    private fun absorbUprightRuns(input: List<PdfTextLine>): List<PdfTextLine> {
        val lines = input.toMutableList()
        input.forEach { run ->
            if (run.glyphs.size > MAX_UPRIGHT_RUN || (run.isVertical && run.glyphs.size > 1)) return@forEach
            val index = lines.indices.firstOrNull { index ->
                val line = lines[index]
                line !== run && line.isVertical && line.glyphs.size > 1 &&
                    run.bounds.height <= 1.2f * line.thickness && run.bounds.width <= 1.3f * line.thickness &&
                    abs(run.bounds.centerX - line.bounds.centerX) < 0.3f * line.thickness &&
                    run.bounds.centerY in line.bounds.expanded(line.thickness).let { it.bottom..it.top }
            } ?: return@forEach
            val line = lines[index]
            val position = line.glyphs.count { it.rect.centerY > run.bounds.centerY }
            lines[index] = line.copy(glyphs = line.glyphs.take(position) + run.glyphs + line.glyphs.drop(position))
            lines.removeAll { it === run }
        }
        return lines
    }

    private fun overlap(a0: Float, a1: Float, b0: Float, b1: Float): Float = max(0f, min(a1, b1) - max(a0, b0))

    /** Index of each furigana line to the index of the line it annotates. */
    private fun detectRuby(lines: List<PdfTextLine>): Map<Int, Int> {
        // Weighted by area, so a page full of furigana or footnotes still finds the size of its body text
        val sizes = lines.filter { it.glyphs.size >= 3 }.map { it.thickness to it.glyphs.size * it.thickness }.sortedBy { it.first }
        var remaining = sizes.sumOf { it.second.toDouble() } / 2
        var median = 0f
        for ((thickness, weight) in sizes) {
            median = thickness
            remaining -= weight
            if (remaining <= 0) break
        }
        if (median <= 0f) return emptyMap()

        val (small, main) = lines.indices.partition { lines[it].thickness < 0.6f * median }
        return buildMap {
            small.forEach { i ->
                val ruby = lines[i]
                main.mapNotNull { j ->
                    val base = lines[j]
                    if (base.isVertical != ruby.isVertical) return@mapNotNull null
                    val alongOverlap = if (ruby.isVertical) {
                        overlap(ruby.bounds.bottom, ruby.bounds.top, base.bounds.bottom, base.bounds.top)
                    } else {
                        overlap(ruby.bounds.left, ruby.bounds.right, base.bounds.left, base.bounds.right)
                    }
                    // Furigana is right of vertical lines and above horizontal ones
                    val distance = if (ruby.isVertical) ruby.bounds.left - base.bounds.right else ruby.bounds.bottom - base.bounds.top
                    if (alongOverlap > 0 && distance > -0.5f * median && distance < median) j to distance else null
                }.minByOrNull { it.second }?.let { put(i, it.first) }
            }
        }
    }

    /**
     * Cuts the page where lines run across the space between its columns or tiers, such as a heading over two
     * columns. Grouped together with them, that line would tie the columns into one block.
     */
    private fun segments(lines: List<PdfTextLine>, indices: List<Int>, vertical: Boolean): List<List<Int>> {
        // Along the line in reading direction, and across it from the first line to the last
        fun start(i: Int) = lines[i].bounds.let { if (vertical) -it.top else it.left }
        fun end(i: Int) = lines[i].bounds.let { if (vertical) -it.bottom else it.right }
        fun across(i: Int) = lines[i].bounds.let { if (vertical) -it.centerX else -it.centerY }
        if (indices.size > MAX_MERGED_LINES) return listOf(indices)

        // Lines side by side, each with the nearest one after it
        val pairs = indices.mapNotNull { i ->
            indices.filter { start(it) >= end(i) && abs(across(it) - across(i)) < 0.5f * min(lines[it].thickness, lines[i].thickness) }
                .minByOrNull(::start)?.let { i to it }
        }
        fun spans(i: Int) = pairs.count { (first, second) ->
            start(i) < end(first) - lines[first].thickness && end(i) > start(second) + lines[second].thickness
        } >= MIN_GUTTER_LINES

        val paired = pairs.flatMapTo(HashSet()) { listOf(it.first, it.second) }
        val segments = mutableListOf<Pair<Boolean, MutableList<Int>>>()
        for (i in indices.sortedBy(::across)) {
            val spans = spans(i)
            // The short last line of a paragraph across the page stays with the paragraph
            if (segments.isEmpty() || segments.last().first != spans && (spans || i in paired)) segments += spans to mutableListOf()
            segments.last().second += i
        }
        return segments.map { it.second }
    }

    /** Tiers of a vertical page or columns of a horizontal one, each in reading order. */
    private fun groupBlocks(lines: List<PdfTextLine>, indices: List<Int>, vertical: Boolean): List<List<Int>> {
        val parent = indices.associateWithTo(HashMap()) { it }
        fun find(x: Int): Int {
            var root = x
            while (parent.getValue(root) != root) root = parent.getValue(root)
            return root
        }
        indices.forEachIndexed { offset, i ->
            for (j in indices.subList(offset + 1, indices.size)) {
                val a = lines[i].bounds
                val b = lines[j].bounds
                val overlap = if (vertical) overlap(a.bottom, a.top, b.bottom, b.top) else overlap(a.left, a.right, b.left, b.right)
                val shorter = if (vertical) min(a.height, b.height) else min(a.width, b.width)
                if (overlap > 0.5f * shorter) parent[find(i)] = find(j)
            }
        }
        return indices.groupBy(::find).values
            .sortedBy { group ->
                val bounds = group.map { lines[it].bounds }.reduce(PdfRect::union)
                if (vertical) -bounds.centerY else bounds.centerX
            }
            .map { group -> group.sortedByDescending { if (vertical) lines[it].bounds.centerX else lines[it].bounds.centerY } }
    }
}

/** Finds lines from glyph positions alone, for text whose drawing order isn't its reading order. */
internal object GeometricLines {
    private const val MAX_GLYPHS = 4000

    /** Null when the reading direction can't be told apart. */
    fun build(glyphs: List<PdfGlyph>): List<PdfTextLine>? {
        if (glyphs.size !in 2..MAX_GLYPHS) return null
        val size = glyphs.map { max(it.rect.width, it.rect.height) }.sorted()[glyphs.size / 2]
        val horizontal = medianGap(glyphs, vertical = false, size)
        val verticalGap = medianGap(glyphs, vertical = true, size)
        val vertical = when {
            horizontal == null && verticalGap == null -> return null
            horizontal == null -> true
            verticalGap == null -> false
            abs(horizontal - verticalGap) <= 0.1f * size -> return null
            else -> verticalGap < horizontal
        }
        val (singles, lines) = chains(glyphs, vertical).partition { it.size == 1 }
        val leftovers = singles.flatten()
        if (leftovers.size < 2) return (lines + singles).map { PdfTextLine(isVertical = vertical, glyphs = it) }
        // What's left, e.g. the running head of a vertical page, is tried the other way
        val (stillSingle, crossing) = chains(leftovers, !vertical).partition { it.size == 1 }
        return (lines + stillSingle).map { PdfTextLine(isVertical = vertical, glyphs = it) } +
            crossing.map { PdfTextLine(isVertical = !vertical, glyphs = it) }
    }

    /** Sizes across the line of glyphs or lines that can share one, furigana is about half its base. */
    fun isSimilarSize(a: Float, b: Float): Boolean = min(a, b) >= 0.7f * max(a, b)

    /** Gap along the reading direction, null unless [b] follows [a] in the same line. */
    private fun gap(a: PdfRect, b: PdfRect, vertical: Boolean): Float? {
        val sizeA = if (vertical) a.width else a.height
        val sizeB = if (vertical) b.width else b.height
        if (if (vertical) b.centerY >= a.centerY else b.centerX <= a.centerX) return null
        val overlap = if (vertical) min(a.right, b.right) - max(a.left, b.left) else min(a.top, b.top) - max(a.bottom, b.bottom)
        if (overlap <= 0.5f * min(sizeA, sizeB) || !isSimilarSize(sizeA, sizeB)) return null
        return if (vertical) a.bottom - b.top else b.left - a.right
    }

    private fun medianGap(glyphs: List<PdfGlyph>, vertical: Boolean, size: Float): Float? {
        val gaps = glyphs.mapNotNull { a ->
            var best = Float.POSITIVE_INFINITY
            for (b in glyphs) {
                if (a === b) continue
                val gap = gap(a.rect, b.rect, vertical) ?: continue
                if (gap < best && gap < 3 * size) best = gap
            }
            best.takeIf(Float::isFinite)
        }.sorted()
        return if (gaps.size < 2) null else gaps[gaps.size / 2]
    }

    private fun chains(glyphs: List<PdfGlyph>, vertical: Boolean): List<List<PdfGlyph>> {
        val next = IntArray(glyphs.size) { -1 }
        val nextGap = FloatArray(glyphs.size) { Float.POSITIVE_INFINITY }
        val previous = IntArray(glyphs.size) { -1 }
        for (i in glyphs.indices) {
            val a = glyphs[i].rect
            val size = max(a.width, a.height)
            var best = -1
            var bestGap = Float.POSITIVE_INFINITY
            for (j in glyphs.indices) {
                if (i == j) continue
                val gap = gap(a, glyphs[j].rect, vertical) ?: continue
                if (gap < bestGap && gap < size && gap > -0.6f * size) {
                    best = j
                    bestGap = gap
                }
            }
            if (best < 0) continue
            // One predecessor per glyph, the closer one wins
            val existing = previous[best]
            if (existing >= 0) {
                if (bestGap >= nextGap[existing]) continue
                next[existing] = -1
            }
            next[i] = best
            nextGap[i] = bestGap
            previous[best] = i
        }
        return glyphs.indices.filter { previous[it] < 0 }.map { start ->
            generateSequence(start) { next[it].takeIf { index -> index >= 0 } }.map(glyphs::get).toList()
        }
    }
}
