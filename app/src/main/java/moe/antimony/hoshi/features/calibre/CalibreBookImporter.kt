package moe.antimony.hoshi.features.calibre

import dagger.MapKey
import java.io.File
import java.io.IOException
import java.util.zip.ZipException
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import moe.antimony.hoshi.R
import moe.antimony.hoshi.features.bookshelf.EpubFileImporter
import moe.antimony.hoshi.ui.UiText

internal data class CalibreImportRequest(
    /** Moved into the book when it is imported, and back in its place otherwise. */
    val file: File,
    val format: CalibreFormat,
    /** Calibre's title and author win over the file's own. */
    val title: String,
    val author: String?,
    /** A valid folder name that no other book uses. */
    val folderName: String,
    /** An existing shelf. */
    val shelf: String?,
)

internal sealed interface CalibreImportOutcome {
    val folder: String

    data class Imported(override val folder: String) : CalibreImportOutcome
    /** The folder got a book in the meantime, and the file was left alone. */
    data class Existing(override val folder: String) : CalibreImportOutcome
}

/** Turns a downloaded file into a book. One implementation per [CalibreFormat], bound with [CalibreFormatKey]. */
internal interface CalibreBookImporter {
    /** Why this format can't be imported at all. Asked before anything is downloaded. */
    fun unavailable(): UiText? = null

    /** Throws [CalibreException.UnusableFile] when trying again with the same file is pointless. */
    suspend fun import(request: CalibreImportRequest): CalibreImportOutcome
}

@MapKey
internal annotation class CalibreFormatKey(val value: CalibreFormat)

internal class CalibreEpubImporter @Inject constructor(private val importer: EpubFileImporter) : CalibreBookImporter {
    override suspend fun import(request: CalibreImportRequest): CalibreImportOutcome {
        val book = try {
            importer.importEpubFile(request.file, request.folderName, request.title, request.author, request.shelf)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            // Storage problems pass; a book that can't be parsed has to be fetched again.
            if (error is IOException && error !is ZipException) throw error
            throw CalibreException.UnusableFile(UiText.Resource(R.string.calibre_error_unreadable), error)
        } ?: return CalibreImportOutcome.Existing(request.folderName)
        return CalibreImportOutcome.Imported(book.root.name)
    }
}

/**
 * Stands in until the PDF reader is part of the app; replace its binding in [CalibreModule] with an
 * adapter for the PDF importer. PDF books are local only: putting one on a shelf, here or through
 * [CalibreBooks.moveToShelf], must not create Drive sync records.
 */
internal class CalibrePdfImporterPlaceholder @Inject constructor() : CalibreBookImporter {
    override fun unavailable(): UiText = UiText.Resource(R.string.calibre_error_pdf_unavailable)
    override suspend fun import(request: CalibreImportRequest) = throw CalibreException.Rule(unavailable())
}
