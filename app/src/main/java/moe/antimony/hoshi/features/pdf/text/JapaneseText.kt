package moe.antimony.hoshi.features.pdf.text

/**
 * The constants and rules of `hoshi-web/shared/selection.js` and its language files for text that
 * isn't in a WebView. Keep them in sync.
 */
internal object JapaneseText {
    private val ideographs = listOf(
        0x4e00..0x9fff, 0x3400..0x4dbf, 0x20000..0x2a6df, 0x2a700..0x2b73f, 0x2b740..0x2b81f,
        0x2b820..0x2ceaf, 0x2ceb0..0x2ebef, 0x30000..0x3134f, 0x31350..0x323af, 0x2ebf0..0x2ee5f,
        0xf900..0xfaff, 0x2f800..0x2fa1f,
    )
    private val symbols = listOf(
        0x3000..0x303f,
        0xff10..0xff19, 0xff21..0xff3a, 0xff41..0xff5a, 0xff01..0xff0f,
        0xff1a..0xff1f, 0xff3b..0xff3f, 0xff5b..0xff60, 0xffe0..0xffee,
    )
    private val japanese = ideographs + symbols + listOf(0x3040..0x309f, 0x30a0..0x30ff, 0xff61..0xff9f)
    private val chinese = ideographs + symbols + listOf(
        0x323b0..0x3347f, 0x3100..0x312f, 0x31a0..0x31bf, 0x16fe0..0x16fff, 0xfe50..0xfe6f, 0xfe10..0xfe1f,
    )
    private val korean = ideographs + symbols + listOf(
        0x323b0..0x3347f, 0x1100..0x11ff, 0x3130..0x318f, 0xac00..0xd7af, 0xa960..0xa97f, 0xd7b0..0xd7ff, 0xffa0..0xffdf,
    )

    private const val SCAN_DELIMITERS = "。、！？…‥「」『』（）()【】〈〉《》〔〕｛｝{}［］[]：；:;，,.─\n\r"
    private const val ENGLISH_DELIMITERS = "\"“”„‟'‘’‚‛«»‹›!?—–-‐‑‒/\\|@#$%^&*_+=~`<>"
    private const val ENGLISH_WORD_INTERNAL = "'’`-‐‑"
    private const val SENTENCE_DELIMITERS = "。！？.!?\n\r"
    private const val TRAILING_SENTENCE_CHARS = "。、！？」』）)】〉》〕｝}］]"
    private val brackets = mapOf(
        "「" to "」", "『" to "』", "（" to "）", "(" to ")", "【" to "】", "〈" to "〉", "《" to "》",
        "〔" to "〕", "｛" to "｝", "{" to "}", "［" to "］", "[" to "]",
    )
    private val closeBrackets = brackets.values.toSet()

    fun isJapanese(codePoint: Int): Boolean = japanese.any { codePoint in it }

    fun isJapanese(character: String): Boolean = character.isNotEmpty() && isJapanese(character.codePointAt(0))

    fun isIdeograph(character: String): Boolean =
        character.isNotEmpty() && (Character.isIdeographic(character.codePointAt(0)) || character == "々")

    /** Fills a square cell when set in a CJK font, halfwidth forms and other scripts don't. */
    fun isFullWidth(codePoint: Int): Boolean =
        (codePoint !in 0xff61..0xffdc && chinese.any { codePoint in it }) ||
            codePoint in 0x3040..0x30ff || codePoint in 0xac00..0xd7af ||
            codePoint in 0x2014..0x2015 || codePoint in 0x2025..0x2026 || codePoint in 0x2500..0x257f

    /** Letters of space-separated scripts, where a lookup starts at the beginning of the word. */
    fun isWordCharacter(character: String): Boolean {
        if (character.isEmpty()) return false
        val codePoint = character.codePointAt(0)
        return Character.isLetterOrDigit(codePoint) && !isFullWidth(codePoint) && !isJapanese(codePoint)
    }

    fun isApostrophe(character: String): Boolean = character == "'" || character == "’"

    fun isWhitespace(character: String): Boolean =
        character.isNotEmpty() && character.all { it.isWhitespace() || it == '　' }

    /** Whether a lookup stops before `parts[index]`. */
    fun isScanBoundary(parts: List<String>, index: Int, language: String, scanNonJapaneseText: Boolean): Boolean {
        val character = parts[index]
        if (character.isEmpty() || character in SCAN_DELIMITERS) return true
        if (language == "en") {
            // Phrases and compounds are looked up across spaces and inside marks like the one in don't
            if (character !in ENGLISH_DELIMITERS) return false
            return character !in ENGLISH_WORD_INTERNAL ||
                !isEnglishWordCharacter(parts.getOrNull(index - 1)) || !isEnglishWordCharacter(parts.getOrNull(index + 1))
        }
        if (isWhitespace(character)) return true
        if (scanNonJapaneseText) return false
        val codePoint = character.codePointAt(0)
        return when (language) {
            "zh" -> chinese
            "ko" -> korean
            else -> japanese
        }.none { codePoint in it }
    }

    private fun isEnglishWordCharacter(character: String?): Boolean =
        character != null && character.length == 1 && character[0].let { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' }

    data class Sentence(val text: String, /** In UTF-16 units. */ val offset: Int)

    /**
     * The sentence around `parts[index]`, without the brackets that open or close outside it.
     * `parts` are the characters of one continuous text.
     */
    fun sentence(parts: List<String>, index: Int): Sentence {
        if (index !in parts.indices) return Sentence("", 0)
        val start = (index - 1 downTo 0).firstOrNull { parts[it] in SENTENCE_DELIMITERS }?.plus(1) ?: 0
        var end = (index until parts.size).firstOrNull { parts[it] in SENTENCE_DELIMITERS }?.plus(1) ?: parts.size
        while (end < parts.size && parts[end] in TRAILING_SENTENCE_CHARS) end++

        var first = start
        while (first < end && isWhitespace(parts[first])) first++
        var last = end
        while (last > first && isWhitespace(parts[last - 1])) last--
        if (first >= last) return Sentence("", 0)

        val open = ArrayDeque<String>()
        val unmatchedClose = ArrayDeque<String>()
        for (i in first until last) {
            val part = parts[i]
            when {
                part in brackets -> open.addLast(part)
                part in closeBrackets ->
                    if (open.isNotEmpty() && brackets[open.last()] == part) open.removeLast() else unmatchedClose.addLast(part)
            }
        }
        while (open.isNotEmpty() && first < last - 1 && open.first() == parts[first]) {
            open.removeFirst()
            first++
        }
        var i = last - 1
        while (unmatchedClose.isNotEmpty() && i > first) {
            if (unmatchedClose.last() == parts[i]) {
                unmatchedClose.removeLast()
                last = i
            } else if (parts[i] !in SENTENCE_DELIMITERS) {
                break
            }
            i--
        }
        while (first < last && isWhitespace(parts[first])) first++
        while (last > first && isWhitespace(parts[last - 1])) last--
        return Sentence(
            text = parts.subList(first, last).joinToString(""),
            offset = (first until maxOf(first, index)).sumOf { parts[it].length },
        )
    }
}
