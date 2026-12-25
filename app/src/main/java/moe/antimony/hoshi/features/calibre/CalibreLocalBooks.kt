package moe.antimony.hoshi.features.calibre

import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import moe.antimony.hoshi.R
import moe.antimony.hoshi.epub.toImportedBookStorageName
import moe.antimony.hoshi.features.downloads.moveAtomicallyTo
import moe.antimony.hoshi.features.sync.syncKey

/**
 * `calibre.json` in a book folder: which server book it came from. The fields and their format are the
 * iOS app's. It stays on this device; Drive sync transfers only its own file types.
 */
@Serializable
internal data class CalibreLink(
    val serverURL: String,
    val libraryId: String,
    val bookId: Int,
    val uuid: String,
    /** `pdf` or `epub` */
    val format: String,
    val lastModified: String? = null,
    /** Seconds since 2001-01-01, as Swift encodes a Date. */
    val downloadedAt: Double,
) {
    fun save(root: File) {
        val temporary = File(root, ".$FileName-${UUID.randomUUID()}")
        try {
            temporary.writeText(json.encodeToString(serializer(), this))
            temporary.moveAtomicallyTo(File(root, FileName))
        } finally {
            temporary.delete()
        }
    }

    companion object {
        const val FileName = "calibre.json"
        private const val SwiftReferenceSeconds = 978_307_200.0
        private val json = Json { ignoreUnknownKeys = true; prettyPrint = true; explicitNulls = false }

        fun load(root: File): CalibreLink? = try {
            json.decodeFromString(serializer(), File(root, FileName).readText())
        } catch (_: IOException) {
            null
        } catch (_: SerializationException) {
            null
        }

        fun swiftDate(epochMillis: Long): Double = epochMillis / 1000.0 - SwiftReferenceSeconds
    }
}

/** A folder in the library. */
internal data class CalibreLocalBook(
    val folder: String,
    /** Null for a folder without a book, such as one left by an interrupted import. */
    val bookId: String?,
    /** The files that are really here. A book that only exists on Drive has none. */
    val formats: Set<CalibreFormat>,
    val link: CalibreLink? = null,
    /** Its metadata can't be read, so it is left alone. */
    val damaged: Boolean = false,
) {
    fun isCopy(uuid: String, format: CalibreFormat) =
        link?.uuid == uuid && CalibreFormat.of(link.format) == format && format in formats
}

/** Finds the local copies of server books: by their link, else by the title and format of an unlinked one. */
internal data class CalibreLocalIndex(val books: List<CalibreLocalBook> = emptyList()) {
    private val linked = books.filter { it.link != null }.groupBy { it.link!!.uuid }
    private val folders = books.associateBy { it.folder.syncKey() }

    fun find(uuid: String?, title: String, format: CalibreFormat): CalibreLocalBook? =
        linked[uuid]?.firstOrNull { it.isCopy(checkNotNull(uuid), format) }
            ?: CalibreFolders.imported(title, format)
                .firstNotNullOfOrNull { name -> folder(name)?.takeIf { it.link == null && format in it.formats } }

    /** The copy in the best format. */
    fun find(book: CalibreBook): CalibreLocalBook? = book.supported.firstNotNullOfOrNull { find(book.uuid, book.title, it) }

    fun folder(name: String): CalibreLocalBook? = folders[name.syncKey()]
}

/** Where a book from the server belongs. */
internal sealed interface CalibrePlacement {
    /** It is here already and only needs its link. */
    data class Existing(val folder: String) : CalibrePlacement
    data class New(val folder: String) : CalibrePlacement
}

internal object CalibreFolders {
    /** The names under which the app's own import may have stored a book with this [title]. */
    fun imported(title: String, format: CalibreFormat): List<String> =
        listOf(title, "$title (${format.label})").map(::name)

    /** [previous] is the folder an interrupted attempt had chosen. */
    fun place(
        index: CalibreLocalIndex,
        uuid: String,
        bookId: Int,
        title: String,
        format: CalibreFormat,
        previous: String? = null,
    ): CalibrePlacement {
        index.find(uuid, title, format)?.let { return CalibrePlacement.Existing(it.folder) }
        previous?.let(index::folder)?.takeIf { it.link == null && format in it.formats }?.let { return CalibrePlacement.Existing(it.folder) }

        // A PDF gets its own name from the start: an EPUB with the same title must be able to sync.
        val base = if (format == CalibreFormat.Pdf) "$title (${format.label})" else title
        val names = sequenceOf(base, "$base ($bookId)") + (2..9).asSequence().map { "$base ($bookId) $it" }
        // The book is back in its old folder after its file was removed to save space.
        val former = index.books.filter { it.link?.uuid == uuid && it.link.format == format.key }.map { it.folder }
        val free = (former.asSequence() + names.map(::name)).firstOrNull { index.folder(it).accepts(uuid, format) }
            ?: throw CalibreException.Rule(R.string.calibre_error_no_folder)
        return CalibrePlacement.New(free)
    }

    /** Free, or a book without its EPUB, which the EPUB importer completes. */
    private fun CalibreLocalBook?.accepts(uuid: String, format: CalibreFormat): Boolean = when {
        this == null -> true
        damaged -> false
        bookId == null -> true
        else -> format == CalibreFormat.Epub && formats.isEmpty() && (link == null || link.uuid == uuid && link.format == format.key)
    }

    /** The library skips folders that start with a dot. */
    private fun name(title: String): String {
        val name = title.toImportedBookStorageName()
        return if (name.startsWith('.')) "_" + name.drop(1) else name
    }
}
