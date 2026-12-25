package moe.antimony.hoshi.features.calibre

import dagger.MapKey
import java.io.File
import java.io.IOException
import java.util.zip.ZipException
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import moe.antimony.hoshi.R
import moe.antimony.hoshi.features.bookshelf.EpubFileImporter
import moe.antimony.hoshi.features.pdf.engine.PdfOpenException
import moe.antimony.hoshi.features.pdf.importing.PdfImportOutcome
import moe.antimony.hoshi.features.pdf.importing.PdfImportRequest
import moe.antimony.hoshi.features.pdf.importing.PdfImporter
import moe.antimony.hoshi.features.pdf.text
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

/** PDF books stay on this device; the importer and the shelves create no Drive sync records for them. */
internal class CalibrePdfImporter @Inject constructor(private val importer: PdfImporter) : CalibreBookImporter {
    override suspend fun import(request: CalibreImportRequest): CalibreImportOutcome {
        val outcome = try {
            importer.import(
                PdfImportRequest(
                    source = request.file,
                    originalName = "${request.folderName}.pdf",
                    title = request.title,
                    author = request.author,
                    folderName = request.folderName,
                    moveSource = true,
                    targetShelf = request.shelf,
                ),
            )
        } catch (error: PdfOpenException) {
            throw CalibreException.UnusableFile(error.text, error.cause)
        }
        return when (outcome) {
            is PdfImportOutcome.Imported -> CalibreImportOutcome.Imported(outcome.folder)
            is PdfImportOutcome.Existing -> CalibreImportOutcome.Existing(outcome.folder)
        }
    }
}
