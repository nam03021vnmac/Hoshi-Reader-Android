package moe.antimony.hoshi.features.audiobookshelf

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.UUID
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import moe.antimony.hoshi.epub.SasayakiPlaybackData
import moe.antimony.hoshi.features.downloads.moveAtomicallyTo
import moe.antimony.hoshi.features.sasayaki.SasayakiAudioRepository

/**
 * `abs.json` in a book folder: which server item the book came from. The fields and their format are
 * the iOS app's. It stays on this device; Drive sync transfers only its own file types.
 */
@Serializable
internal data class AbsLink(
    val serverURL: String,
    val libraryId: String,
    val folderId: String,
    val libraryItemId: String,
    val relPath: String,
    val ebookIno: String? = null,
    val audioIno: String? = null,
    /** The server's name of the audio, for display. The local file is [audioFile]. */
    val audioFileName: String? = null,
    val srtIno: String? = null,
    /** Seconds since 2001-01-01, as Swift encodes a Date. */
    val srtUploadedAt: Double? = null,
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
        const val FileName = "abs.json"
        /** Downloaded audio is named after this, which tells it from audio the user copied in. */
        const val AudioPrefix = "abs_audio"
        private const val SwiftReferenceSeconds = 978_307_200.0
        private val json = Json { ignoreUnknownKeys = true; prettyPrint = true; explicitNulls = false }

        fun load(root: File): AbsLink? = try {
            json.decodeFromString(serializer(), File(root, FileName).readText())
        } catch (_: IOException) {
            null
        } catch (_: SerializationException) {
            null
        }

        /** `libraryItemId` to book folder for every linked book; the first folder by name wins. */
        fun index(books: File): Map<String, File> = buildMap {
            books.listFiles { file -> file.isDirectory && !file.name.startsWith(".") }.orEmpty()
                .sortedBy(File::getName)
                .forEach { root -> load(root)?.let { putIfAbsent(it.libraryItemId, root) } }
        }

        fun swiftDate(epochMillis: Long): Double = epochMillis / 1000.0 - SwiftReferenceSeconds

        fun audioName(extension: String) = "$AudioPrefix.$extension"

        /** Backups leave downloaded audio out; "Get Missing Files" fetches it again after a restore. */
        fun isDownloadedAudio(booksRelativePath: String): Boolean {
            val parts = booksRelativePath.split('/')
            return parts.size == 3 && parts[1] == "Sasayaki" && parts[2].startsWith("$AudioPrefix.")
        }
    }
}

/** What a linked book already has on this device. */
internal data class AbsLocalBook(
    val root: File,
    val bookId: String?,
    val title: String?,
    val hasEbook: Boolean,
    val hasAudio: Boolean,
    val hasMatch: Boolean,
)

/** True when Sasayaki has audio to play. A name left behind by a restored backup doesn't count. */
internal fun hasPlayableAudio(root: File, playback: SasayakiPlaybackData?, canOpen: (String) -> Boolean): Boolean {
    if (playback == null) return false
    playback.audioUri?.let { return canOpen(it) }
    return SasayakiAudioRepository(root).audioFile(playback)?.let { Files.size(it.toPath()) > 0 } == true
}
