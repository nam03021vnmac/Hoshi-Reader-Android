package moe.antimony.hoshi.features.calibre

import androidx.annotation.StringRes
import moe.antimony.hoshi.R

/** Queries in Calibre's search language. */
internal object CalibreQuery {
    private val Supported = CalibreFormat.entries.joinToString(" or ") { exact("formats", it.label) }

    fun exact(field: String, value: String): String =
        "$field:\"=${value.replace("\\", "\\\\").replace("\"", "\\\"")}\""

    /** [user] is Calibre search syntax and stays as typed. Empty when nothing restricts the list. */
    fun combine(user: String, supportedOnly: Boolean, tag: String? = null, language: String? = null): String =
        listOfNotNull(
            user.trim().takeIf { it.isNotEmpty() }?.let { "($it)" },
            "($Supported)".takeIf { supportedOnly },
            tag?.let { exact("tags", it) },
            language?.let { exact("languages", it) },
        ).joinToString(" and ")
}

internal enum class CalibreSort(
    val key: String,
    @param:StringRes val label: Int,
    /** The direction a newly picked sort starts with. */
    val startsDescending: Boolean = false,
) {
    Added("timestamp", R.string.abs_sort_added, true),
    Title("title", R.string.abs_sort_title),
    Author("authors", R.string.abs_filter_author),
    Series("series", R.string.bookshelf_section_series),
    Published("pubdate", R.string.calibre_sort_published, true),
    Modified("last_modified", R.string.calibre_sort_modified, true),
    Size("size", R.string.abs_sort_size, true),
}

/** Categories are addressed by their name in hex. */
internal enum class CalibreCategory(name: String) {
    Series("series"),
    Tags("tags"),
    Languages("languages"),
    ;

    val key: String = name.toByteArray().joinToString("") { "%02x".format(it) }
}
