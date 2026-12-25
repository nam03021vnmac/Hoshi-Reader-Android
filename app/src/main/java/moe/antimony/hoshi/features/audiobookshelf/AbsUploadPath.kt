package moe.antimony.hoshi.features.audiobookshelf

import java.text.Normalizer
import moe.antimony.hoshi.R

/**
 * Where an upload lands. The server rebuilds the folder from sanitised author, series and title
 * fields, so an item is only safe to upload to when that gives back its own folder exactly.
 */
internal object AbsUploadPath {
    data class Components(val title: String, val author: String?, val series: String?)

    private const val MaxFileNameBytes = 255
    private const val Illegal = "/?<>\\:*|\""

    /** `sanitizeFilename` of server/utils/fileUtils.js (v2.38.0). Null where the server gets an empty name. */
    fun sanitize(name: String): String? {
        var text = Normalizer.normalize(name, Normalizer.Form.NFC).replaceFirst(":", " - ")
        text = text.filterNot { it in Illegal || it <= '\u001f' || it in '\u0080'..'\u009f' }
        if (text.all { it == '.' }) return null
        if (isWindowsReserved(text)) return null
        text = collapseWhitespace(text.trimEnd('.', ' '))

        val dot = text.lastIndexOf('.')
        val extension = if (dot > 0) text.substring(dot) else ""
        val base = text.dropLast(extension.length)
        // The server measures UTF-16 bytes and never splits a code point.
        if (text.length * 2 > MaxFileNameBytes) {
            val budget = MaxFileNameBytes - extension.length * 2
            var end = 0
            while (end < base.length) {
                val next = end + Character.charCount(base.codePointAt(end))
                if (next * 2 > budget) break
                end = next
            }
            text = base.substring(0, end).trim(::isJsWhitespace) + extension
        }
        return text.ifEmpty { null }
    }

    /** `Title`, `Author/Title` or `Author/Series/Title`; anything else throws the reason. */
    fun components(relPath: String, isFile: Boolean): Components {
        if (isFile) throw AbsException.Rule(R.string.abs_upload_single_file)
        val parts = relPath.split('/').filter { it.isNotEmpty() }
        if (parts.isEmpty()) throw AbsException.Rule(R.string.abs_upload_no_folder)
        if (parts.size > 3) throw AbsException.Rule(R.string.abs_upload_too_deep_format, parts.size)
        for (part in parts) {
            // An NFD folder differs from the NFC one the server would write.
            val sanitized = sanitize(part).orEmpty()
            if (sanitized != part) throw AbsException.Rule(R.string.abs_upload_other_folder_format, part, sanitized)
        }
        return when (parts.size) {
            1 -> Components(parts[0], null, null)
            2 -> Components(parts[1], parts[0], null)
            else -> Components(parts[2], parts[0], parts[1])
        }
    }

    fun formFields(libraryId: String, folderId: String, components: Components): List<Pair<String, String>> = buildList {
        add("title" to components.title)
        components.author?.let { add("author" to it) }
        components.series?.let { add("series" to it) }
        add("library" to libraryId)
        add("folder" to folderId)
    }

    // /^(con|prn|aux|nul|com[0-9]|lpt[0-9])(\..*)?$/i, where `.` excludes line terminators
    private fun isWindowsReserved(text: String): Boolean =
        Regex("(?i)(con|prn|aux|nul|com[0-9]|lpt[0-9])(\\.[^\\n\\r\\u2028\\u2029]*)?").matches(text)

    private fun collapseWhitespace(text: String): String = buildString {
        for (char in text) {
            if (!isJsWhitespace(char)) append(char) else if (lastOrNull() != ' ') append(' ')
        }
    }

    /** What `\s` and `trim()` match in JavaScript. */
    private fun isJsWhitespace(char: Char): Boolean = when (char) {
        in '\u0009'..'\u000d', ' ', '\u00a0', '\u1680', in '\u2000'..'\u200a',
        '\u2028', '\u2029', '\u202f', '\u205f', '\u3000', '\ufeff',
        -> true
        else -> false
    }
}
