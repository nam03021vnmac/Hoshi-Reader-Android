package moe.antimony.hoshi.features.calibre

import java.io.IOException
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.DateTimeException
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import moe.antimony.hoshi.R
import moe.antimony.hoshi.features.downloads.TransferException
import moe.antimony.hoshi.ui.UiText
import moe.antimony.hoshi.ui.withErrorDetails

/** What can be added to the library, preferred format first. The keys are Calibre's and `calibre.json`'s. */
@Serializable
internal enum class CalibreFormat(val key: String) {
    Pdf("pdf"),
    Epub("epub"),
    ;

    val label: String get() = key.uppercase()

    companion object {
        fun of(name: String): CalibreFormat? = entries.firstOrNull { it.key.equals(name, ignoreCase = true) }
    }
}

@Serializable
internal data class CalibreLibrary(val id: String, val name: String)

/** `GET /ajax/library-info` */
internal data class CalibreLibraryInfo(val libraries: List<CalibreLibrary>, val defaultLibrary: String?) {
    companion object {
        fun parse(json: JsonObject): CalibreLibraryInfo? {
            val map = json["library_map"] as? JsonObject ?: return null
            return CalibreLibraryInfo(
                libraries = map.keys.map { CalibreLibrary(it, map.text(it) ?: it) }.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name }),
                defaultLibrary = json.text("default_library"),
            )
        }
    }
}

/** A page of book ids, from a search or from one category item. */
internal data class CalibreIdPage(val ids: List<Int>, val total: Int) {
    companion object {
        fun parse(json: JsonObject): CalibreIdPage {
            val ids = json.list("book_ids").mapNotNull { (it as? JsonPrimitive)?.longOrNull?.toInt() }
            return CalibreIdPage(ids, json.long("total_num")?.toInt() ?: ids.size)
        }
    }
}

/** A series, tag or language with its number of books. */
internal data class CalibreCategoryItem(
    val name: String,
    val count: Int,
    /** `/ajax/books_in/…`, used as the server wrote it. */
    val url: String?,
)

internal data class CalibreCategoryPage(val items: List<CalibreCategoryItem>, val total: Int) {
    companion object {
        fun parse(json: JsonObject): CalibreCategoryPage {
            val items = json.list("items").mapNotNull { item ->
                if (item !is JsonObject) return@mapNotNull null
                item.text("name")?.let { CalibreCategoryItem(it, item.long("count")?.toInt() ?: 0, item.text("url")) }
            }
            return CalibreCategoryPage(items, json.long("total_num")?.toInt() ?: items.size)
        }
    }
}

/** Metadata of one book. Calibre leaves fields out or sends null, so only the title is needed. */
internal data class CalibreBook(
    val id: Int,
    val title: String,
    val authors: List<String> = emptyList(),
    val uuid: String? = null,
    val series: String? = null,
    val seriesIndex: Double? = null,
    val tags: List<String> = emptyList(),
    /** ISO 639-2 codes. */
    val languages: List<String> = emptyList(),
    val publisher: String? = null,
    val published: LocalDate? = null,
    val lastModified: String? = null,
    /** Lowercase, supported or not. */
    val formats: List<String> = emptyList(),
    /** Bytes by lowercase format. */
    val sizes: Map<String, Long> = emptyMap(),
    /** HTML */
    val comments: String? = null,
) {
    val author: String? get() = authors.joinToString(", ").ifEmpty { null }
    val supported: List<CalibreFormat> get() = CalibreFormat.entries.filter { it.key in formats }
    val preferred: CalibreFormat? get() = supported.firstOrNull()

    fun size(format: CalibreFormat): Long? = sizes[format.key]

    /** `1` or `2.5` */
    val seriesNumber: String?
        get() = seriesIndex?.takeIf { series != null && it.isFinite() }
            ?.let { BigDecimal(it).setScale(2, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString() }

    companion object {
        fun parse(id: Int, json: JsonObject): CalibreBook? {
            val sizes = json["format_metadata"] as? JsonObject
            return CalibreBook(
                id = id,
                title = json.text("title") ?: return null,
                authors = json.texts("authors"),
                uuid = json.text("uuid"),
                series = json.text("series"),
                seriesIndex = json.number("series_index"),
                tags = json.texts("tags"),
                languages = json.texts("languages"),
                publisher = json.text("publisher"),
                published = calibreDate(json.text("pubdate")),
                lastModified = json.text("last_modified"),
                formats = json.texts("formats").map(String::lowercase),
                sizes = sizes?.entries.orEmpty().mapNotNull { (format, value) ->
                    (value as? JsonObject)?.long("size")?.takeIf { it > 0 }?.let { format.lowercase() to it }
                }.toMap(),
                comments = json.text("comments"),
            )
        }

        /** `GET /ajax/books/{library}?ids=` maps ids to books, or to null when the server has no such book. */
        fun parseBatch(json: JsonObject, ids: List<Int>): List<CalibreBook> =
            ids.mapNotNull { id -> (json[id.toString()] as? JsonObject)?.let { parse(id, it) } }
    }
}

/** Calibre writes "None" for a missing date and the year 101 for an undefined one. */
internal fun calibreDate(text: String?, zone: ZoneId = ZoneId.systemDefault()): LocalDate? = try {
    text?.let { OffsetDateTime.parse(it).atZoneSameInstant(zone).toLocalDate() }?.takeIf { it.year > 101 }
} catch (_: DateTimeException) {
    null
}

internal fun String.calibreObject(): JsonObject = try {
    Json.parseToJsonElement(this) as? JsonObject
} catch (_: SerializationException) {
    null
} ?: throw CalibreException.InvalidResponse()

private fun JsonObject.primitive(key: String): JsonPrimitive? = (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }
private fun JsonObject.text(key: String): String? = primitive(key)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
private fun JsonObject.number(key: String): Double? = primitive(key)?.doubleOrNull
private fun JsonObject.long(key: String): Long? = primitive(key)?.let { it.longOrNull ?: it.doubleOrNull?.toLong() }
private fun JsonObject.list(key: String): List<JsonElement> = this[key] as? JsonArray ?: emptyList()
private fun JsonObject.texts(key: String): List<String> =
    list(key).mapNotNull { (it as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content }

/** Failures with a message of their own. None carries a password or an Authorization header. */
internal sealed class CalibreException(val text: UiText, message: String, cause: Throwable? = null) : IOException(message, cause) {
    private constructor(resource: Int, message: String) : this(UiText.Resource(resource), message)

    class InvalidServerUrl : CalibreException(R.string.abs_error_invalid_url, "Invalid server URL")
    class InsecureConnection : CalibreException(R.string.abs_error_insecure, "Plain HTTP to a public host")
    class NotConnected : CalibreException(R.string.calibre_error_not_connected, "Not connected")
    class NotCalibre : CalibreException(R.string.calibre_error_not_calibre, "Not a Calibre content server")
    class LoginRequired : CalibreException(R.string.calibre_error_login_required, "Login required")
    class InvalidCredentials : CalibreException(R.string.abs_error_credentials, "Invalid credentials")
    class UnsupportedLogin : CalibreException(R.string.calibre_error_login_unsupported, "Unsupported or insecure login method")
    class SearchFailed : CalibreException(R.string.calibre_error_search, "The server can't read the search")
    class NotFound : CalibreException(R.string.calibre_error_gone, "Not on the server")
    class InvalidResponse : CalibreException(R.string.calibre_error_invalid_response, "Invalid response")
    class Redirected : CalibreException(R.string.abs_error_redirected, "The server redirected the request")
    class Http(val code: Int) : CalibreException(UiText.Resource(R.string.abs_error_http_format, code), "HTTP $code")
    class Unreachable(cause: Throwable) :
        CalibreException(UiText.Resource(R.string.abs_error_unreachable), "Server unreachable", cause)

    /** A rule of the app rather than of the connection. */
    class Rule(val reason: UiText, cause: Throwable? = null) : CalibreException(reason, "Not possible", cause) {
        constructor(resource: Int, vararg args: Any) : this(UiText.Resource(resource, *args))
    }

    /** The downloaded file can't become a book, so trying it again is pointless. */
    class UnusableFile(reason: UiText, cause: Throwable? = null) : CalibreException(reason, "Unusable file", cause)
}

/** What the user reads. Connection failures and unexpected errors keep their technical detail. */
internal fun Throwable.calibreMessage(): UiText = when (this) {
    is CalibreException -> cause?.let { text.withErrorDetails(it) } ?: text
    is TransferException.Network -> UiText.Resource(R.string.abs_error_unreachable).withErrorDetails(cause ?: this)
    is TransferException.NotEnoughSpace ->
        UiText.Resource(R.string.abs_error_no_space_format, (neededBytes / (1024 * 1024)).coerceAtLeast(1))
    is TransferException.Http -> when (code) {
        in 300..399 -> UiText.Resource(R.string.abs_error_redirected)
        401 -> UiText.Resource(R.string.calibre_error_login_required)
        404 -> UiText.Resource(R.string.calibre_error_gone)
        else -> UiText.Resource(R.string.abs_error_http_format, code)
    }
    else -> UiText.Resource(R.string.abs_error_failed).withErrorDetails(this)
}
