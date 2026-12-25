package moe.antimony.hoshi.features.audiobookshelf

import androidx.annotation.StringRes
import java.util.Base64
import kotlinx.serialization.json.JsonObject
import moe.antimony.hoshi.R
import moe.antimony.hoshi.ui.UiText

// Sorting and filtering as the ABS v2.38.0 web client does them
// (LibraryFilterSelect.vue, LibrarySortSelect.vue, seriesFilters.js).

internal interface AbsSort {
    val key: String
    val label: Int
    /** The direction a newly picked sort starts with. */
    val startsDescending: Boolean
}

internal enum class AbsItemSort(
    override val key: String,
    @param:StringRes override val label: Int,
    override val startsDescending: Boolean = false,
) : AbsSort {
    Title("media.metadata.title", R.string.abs_sort_title),
    AuthorFirstLast("media.metadata.authorName", R.string.abs_sort_author_first_last),
    AuthorLastFirst("media.metadata.authorNameLF", R.string.abs_sort_author_last_first),
    PublishedYear("media.metadata.publishedYear", R.string.abs_sort_published_year),
    AddedAt("addedAt", R.string.abs_sort_added, true),
    Size("size", R.string.abs_sort_size),
    Duration("media.duration", R.string.abs_sort_duration),
    FileModified("mtimeMs", R.string.abs_sort_file_modified, true),
    Progress("progress", R.string.abs_sort_progress, true),
    Random("random", R.string.abs_sort_random),
}

internal enum class AbsSeriesSort(
    override val key: String,
    @param:StringRes override val label: Int,
    override val startsDescending: Boolean = false,
) : AbsSort {
    Name("name", R.string.audio_name),
    NumBooks("numBooks", R.string.abs_sort_book_count, true),
    AddedAt("addedAt", R.string.abs_sort_added, true),
    LastBookAdded("lastBookAdded", R.string.abs_sort_last_book_added, true),
    LastBookUpdated("lastBookUpdated", R.string.abs_sort_last_book_updated, true),
    TotalDuration("totalDuration", R.string.abs_sort_total_duration),
    Random("random", R.string.abs_sort_random),
}

/** Picking the current sort again flips it. */
internal data class AbsSortState<S : AbsSort>(val sort: S, val descending: Boolean = sort.startsDescending) {
    fun picked(next: S) = if (next == sort) copy(descending = !descending) else AbsSortState(next)
}

/** The server takes one filter: `group.<base64(value)>`, or the bare group for groups without values. */
internal data class AbsFilter(val group: AbsFilterGroup, val value: String?, val label: String) {
    val queryValue: String
        get() = if (value == null) group.key else "${group.key}.${Base64.getEncoder().encodeToString(value.toByteArray())}"

    val title: UiText
        get() = if (value == null) {
            UiText.Resource(group.label)
        } else {
            UiText.Joined(listOf(UiText.Resource(group.label), UiText.Literal(label)), ": ")
        }

    companion object {
        /** What "EPUB only" sends while no other filter is on; the format is checked again in the app. */
        val HasEbook = AbsFilter(AbsFilterGroup.Ebooks, "ebook", "")
    }
}

internal data class AbsFilterOption(val value: String, val label: UiText)

internal enum class AbsFilterGroup(val key: String, @param:StringRes val label: Int, val hasValues: Boolean = true) {
    Genres("genres", R.string.abs_filter_genre),
    Tags("tags", R.string.abs_filter_tag),
    Series("series", R.string.bookshelf_section_series),
    Authors("authors", R.string.abs_filter_author),
    Narrators("narrators", R.string.abs_filter_narrator),
    Publishers("publishers", R.string.abs_filter_publisher),
    PublishedDecades("publishedDecades", R.string.abs_filter_decade),
    Languages("languages", R.string.settings_language),
    Progress("progress", R.string.reader_appearance_progress),
    Tracks("tracks", R.string.abs_filter_tracks),
    Ebooks("ebooks", R.string.abs_filter_ebooks),
    Missing("missing", R.string.abs_filter_missing),
    Abridged("abridged", R.string.abs_filter_abridged, false),
    Explicit("explicit", R.string.abs_filter_explicit, false),
    Issues("issues", R.string.abs_filter_issues, false),
    ;

    /** Null while the library's own values are still loading. */
    fun options(data: AbsFilterData?): List<AbsFilterOption>? = when (this) {
        Progress -> fixed(
            "finished" to R.string.abs_filter_finished,
            "in-progress" to R.string.abs_filter_in_progress,
            "not-started" to R.string.abs_filter_not_started,
            "not-finished" to R.string.abs_filter_not_finished,
        )
        Tracks -> fixed(
            "none" to R.string.abs_filter_no_tracks,
            "single" to R.string.abs_filter_single_track,
            "multi" to R.string.abs_filter_multiple_tracks,
        )
        Ebooks -> fixed(
            "ebook" to R.string.abs_filter_has_ebook,
            "no-ebook" to R.string.abs_filter_no_ebook,
            "supplementary" to R.string.abs_filter_has_supplementary,
            "no-supplementary" to R.string.abs_filter_no_supplementary,
        )
        Missing -> listOf(
            AbsFilterOption("asin", UiText.Literal("ASIN")),
            AbsFilterOption("isbn", UiText.Literal("ISBN")),
        ) + fixed(
            "authors" to R.string.abs_filter_author,
            "chapters" to R.string.abs_filter_chapters,
            "cover" to R.string.abs_filter_cover,
            "description" to R.string.abs_filter_description,
            "genres" to R.string.abs_filter_genre,
            "language" to R.string.settings_language,
            "narrators" to R.string.abs_filter_narrator,
            "publishedYear" to R.string.abs_sort_published_year,
            "publisher" to R.string.abs_filter_publisher,
            "series" to R.string.bookshelf_section_series,
            "subtitle" to R.string.abs_filter_subtitle,
        )
        Abridged, Explicit, Issues -> emptyList()
        Genres -> data?.genres?.plain()
        Tags -> data?.tags?.plain()
        Narrators -> data?.narrators?.plain()
        Publishers -> data?.publishers?.plain()
        Languages -> data?.languages?.plain()
        PublishedDecades -> data?.publishedDecades?.map { AbsFilterOption(it, UiText.Resource(R.string.abs_filter_decade_format, it)) }
        Authors -> data?.authors?.named()
        Series -> data?.series?.named()?.let { fixed("no-series" to R.string.bookshelf_series_none) + it }
    }

    companion object {
        /** The groups the series list understands. */
        val ForSeries = listOf(Genres, Tags, Authors, Narrators, Publishers, Languages, Progress)

        private fun fixed(vararg options: Pair<String, Int>) =
            options.map { (value, label) -> AbsFilterOption(value, UiText.Resource(label)) }
        private fun List<String>.plain() = map { AbsFilterOption(it, UiText.Literal(it)) }
        private fun List<Pair<String, String>>.named() = map { (id, name) -> AbsFilterOption(id, UiText.Literal(name)) }
    }
}

/** `GET /api/libraries/:id/filterdata`. Authors and series are id to name. */
internal data class AbsFilterData(
    val authors: List<Pair<String, String>>,
    val series: List<Pair<String, String>>,
    val genres: List<String>,
    val tags: List<String>,
    val narrators: List<String>,
    val languages: List<String>,
    val publishers: List<String>,
    val publishedDecades: List<String>,
) {
    companion object {
        fun parse(json: JsonObject): AbsFilterData {
            fun refs(key: String) = json.objects(key) { ref -> ref.id("id")?.let { it to ref.text("name").orEmpty() } }
            return AbsFilterData(
                authors = refs("authors"),
                series = refs("series"),
                genres = json.texts("genres"),
                tags = json.texts("tags"),
                narrators = json.texts("narrators"),
                languages = json.texts("languages"),
                publishers = json.texts("publishers"),
                publishedDecades = json.texts("publishedDecades"),
            )
        }
    }
}
