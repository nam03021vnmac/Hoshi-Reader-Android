package moe.antimony.hoshi.features.audiobookshelf

import java.math.BigDecimal
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

// Shapes follow LibraryItem.toOldJSONMinified / toOldJSONExpanded and Book.toOldJSON* in ABS v2.38.0.
// Everything is read leniently: a missing key, an odd type or one bad entry never fails a page.

internal val AbsJson = Json { ignoreUnknownKeys = true }

/** The response's JSON object, or [AbsException.InvalidResponse]. */
internal fun String.absObject(): JsonObject = try {
    AbsJson.parseToJsonElement(this) as? JsonObject
} catch (_: SerializationException) {
    null
} ?: throw AbsException.InvalidResponse()

private fun JsonObject.primitive(key: String): JsonPrimitive? = get(key) as? JsonPrimitive
internal fun JsonObject.obj(key: String): JsonObject? = get(key) as? JsonObject
/** Strings only; a number where text belongs is dropped. */
internal fun JsonObject.text(key: String): String? = primitive(key)?.takeIf { it.isString }?.content
/** Inodes and ids are strings in ABS, but numbers are accepted too. */
internal fun JsonObject.id(key: String): String? = primitive(key)?.contentOrNull?.takeIf { it.isNotEmpty() }
internal fun JsonObject.flag(key: String): Boolean? = primitive(key)?.takeIf { !it.isString }?.booleanOrNull
/** `limit` and `page` come back as strings. */
internal fun JsonObject.long(key: String): Long? =
    primitive(key)?.contentOrNull?.toBigDecimalOrNull()?.let(BigDecimal::toLong)
internal fun <T : Any> JsonObject.list(key: String, parse: (JsonElement) -> T?): List<T> =
    (get(key) as? JsonArray).orEmpty().mapNotNull(parse)
internal fun <T : Any> JsonObject.objects(key: String, parse: (JsonObject) -> T?): List<T> =
    list(key) { (it as? JsonObject)?.let(parse) }
internal fun JsonObject.texts(key: String): List<String> =
    list(key) { (it as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content }

internal data class AbsServerStatus(val serverVersion: String, val isInit: Boolean, val authMethods: List<String>?) {
    companion object {
        fun parse(json: JsonObject): AbsServerStatus? {
            return AbsServerStatus(
                serverVersion = json.text("serverVersion") ?: return null,
                isInit = json.flag("isInit") ?: return null,
                authMethods = json["authMethods"]?.let { json.texts("authMethods") },
            )
        }
    }
}

internal data class AbsUser(
    val username: String,
    val type: String,
    val canDownload: Boolean,
    val canUpload: Boolean,
) {
    companion object {
        fun parse(json: JsonObject): AbsUser? {
            val permissions = json.obj("permissions")
            return AbsUser(
                username = json.text("username") ?: return null,
                type = json.text("type") ?: return null,
                canDownload = permissions?.flag("download") ?: false,
                canUpload = permissions?.flag("upload") ?: false,
            )
        }
    }
}

/** Never log or show these. */
internal class AbsTokens(val access: String, val refresh: String) {
    override fun toString() = "AbsTokens(***)"

    companion object {
        /** `user.token`, the old token that never expires, is deliberately ignored. */
        fun parse(user: JsonObject): AbsTokens? {
            return AbsTokens(user.text("accessToken") ?: return null, user.text("refreshToken") ?: return null)
        }
    }
}

internal data class AbsLibrary(val id: String, val name: String, val mediaType: String) {
    val isBookLibrary: Boolean get() = mediaType == "book"

    companion object {
        fun parse(json: JsonObject): AbsLibrary? {
            return AbsLibrary(json.id("id") ?: return null, json.text("name").orEmpty(), json.text("mediaType").orEmpty())
        }
    }
}

/** A page of any paged list. [fetched] counts what the server sent, unreadable entries included. */
internal data class AbsPage<T>(val results: List<T>, val total: Long?, val fetched: Int = results.size) {
    companion object {
        fun <T : Any> parse(json: JsonObject, parse: (JsonObject) -> T?): AbsPage<T> = AbsPage(
            results = json.objects("results", parse),
            total = json.long("total"),
            fetched = (json["results"] as? JsonArray)?.size ?: 0,
        )
    }
}

internal data class AbsItem(
    val id: String,
    val title: String,
    val author: String?,
    val updatedAt: Long,
    val hasCover: Boolean,
    val isMissing: Boolean,
    val ebookFormat: String?,
    /** All audio files, excluded ones included. */
    val audioFileCount: Int,
    /** Only in a list filtered by one series. */
    val seriesSequence: String?,
) {
    val hasEpub: Boolean get() = ebookFormat.equals(AbsEligibility.EbookFormat, ignoreCase = true)

    companion object {
        fun parse(json: JsonObject): AbsItem? {
            val media = json.obj("media")
            val metadata = media?.obj("metadata")
            return AbsItem(
                id = json.id("id") ?: return null,
                title = metadata?.text("title") ?: json.text("relPath").orEmpty(),
                author = metadata?.author(),
                updatedAt = json.long("updatedAt") ?: 0,
                hasCover = media?.text("coverPath") != null,
                isMissing = json.flag("isMissing") ?: false,
                ebookFormat = media?.text("ebookFormat")?.takeIf { it.isNotEmpty() },
                audioFileCount = media?.long("numAudioFiles")?.toInt() ?: 0,
                seriesSequence = metadata?.obj("series")?.id("sequence"),
            )
        }
    }
}

/** Podcasts carry `author` instead of `authorName`. */
private fun JsonObject.author(): String? = listOf("authorName", "author").firstNotNullOfOrNull { key ->
    text(key)?.takeIf { it.isNotEmpty() }
}

/** `books` holds every book of the series the user may see, in sequence order. */
internal data class AbsSeries(val id: String, val name: String, val books: List<AbsItem>) {
    companion object {
        fun parse(json: JsonObject): AbsSeries? {
            return AbsSeries(json.id("id") ?: return null, json.text("name").orEmpty(), json.objects("books", AbsItem::parse))
        }
    }
}

/** `ext` is lowercase and without its dot. */
internal data class AbsFile(
    val ino: String?,
    val name: String?,
    val ext: String?,
    val size: Long?,
    val mtimeMs: Long,
    val fileType: String?,
    val isSupplementary: Boolean,
) {
    companion object {
        fun parse(json: JsonObject): AbsFile {
            val metadata = json.obj("metadata")
            val name = metadata?.text("filename")
            val ext = metadata?.text("ext")?.takeIf { it.isNotEmpty() }?.removePrefix(".")
                ?: name?.substringAfterLast('.', "")?.takeIf { it.isNotEmpty() }
            return AbsFile(
                ino = json.id("ino"),
                name = name,
                ext = ext?.lowercase(),
                size = metadata?.long("size")?.takeIf { it > 0 },
                mtimeMs = metadata?.long("mtimeMs") ?: 0,
                fileType = json.text("fileType"),
                isSupplementary = json.flag("isSupplementary") ?: false,
            )
        }
    }
}

/** `GET /api/items/:id?expanded=1` */
internal data class AbsItemDetail(
    val id: String,
    val libraryId: String,
    val folderId: String,
    val relPath: String,
    val isFile: Boolean,
    val isMissing: Boolean,
    val mediaType: String?,
    val updatedAt: Long,
    val title: String?,
    val subtitle: String?,
    val author: String?,
    val narrator: String?,
    val series: String?,
    val hasCover: Boolean,
    val durationSeconds: Long?,
    val ebook: AbsFile?,
    val ebookFormat: String?,
    /** Files the server doesn't exclude from playback. */
    val audioFiles: List<AbsFile>,
    val libraryFiles: List<AbsFile>,
) {
    val displayTitle: String get() = title ?: relPath.ifEmpty { id }

    fun srtNamed(name: String): AbsFile? = libraryFiles.firstOrNull { it.ext == "srt" && it.name == name }

    companion object {
        fun parse(json: JsonObject): AbsItemDetail? {
            val media = json.obj("media")
            val metadata = media?.obj("metadata")
            val ebook = media?.obj("ebookFile")
            fun text(key: String) = metadata?.text(key)?.takeIf { it.isNotEmpty() }
            return AbsItemDetail(
                id = json.id("id") ?: return null,
                libraryId = json.id("libraryId").orEmpty(),
                folderId = json.id("folderId").orEmpty(),
                relPath = json.text("relPath").orEmpty(),
                isFile = json.flag("isFile") ?: false,
                isMissing = json.flag("isMissing") ?: false,
                mediaType = json.text("mediaType"),
                updatedAt = json.long("updatedAt") ?: 0,
                title = text("title"),
                subtitle = text("subtitle"),
                author = metadata?.author(),
                narrator = text("narratorName"),
                series = text("seriesName"),
                hasCover = media?.text("coverPath") != null,
                durationSeconds = media?.long("duration")?.takeIf { it > 0 },
                ebook = ebook?.let(AbsFile::parse),
                ebookFormat = ebook?.let { it.text("ebookFormat")?.lowercase() ?: AbsFile.parse(it).ext },
                audioFiles = media?.objects("audioFiles") { file ->
                    AbsFile.parse(file).takeUnless { file.flag("exclude") == true }
                }.orEmpty(),
                libraryFiles = json.objects("libraryFiles", AbsFile::parse),
            )
        }
    }
}
