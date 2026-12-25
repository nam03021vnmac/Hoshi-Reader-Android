package moe.antimony.hoshi.features.pdf.importing

import android.content.ContentResolver
import android.net.Uri
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import moe.antimony.hoshi.di.FilesDir
import moe.antimony.hoshi.di.IoDispatcher
import moe.antimony.hoshi.epub.BookEntry
import moe.antimony.hoshi.epub.BookInfo
import moe.antimony.hoshi.epub.BookMetadata
import moe.antimony.hoshi.epub.BookRepository
import moe.antimony.hoshi.epub.fitBookStorageName
import moe.antimony.hoshi.epub.fitUtf8PathComponent
import moe.antimony.hoshi.epub.toImportedBookStorageName
import moe.antimony.hoshi.features.pdf.engine.PdfDocumentFile
import moe.antimony.hoshi.features.pdf.engine.PdfRegion
import moe.antimony.hoshi.features.pdf.text.PdfInfo
import moe.antimony.hoshi.features.pdf.text.PdfTextLayerStore
import moe.antimony.hoshi.importing.importDisplayName

/**
 * @property originalName file name with extension, names the stored file and the book without a usable title
 * @property title replaces the title found in the document, as does [author]
 * @property folderName folder below `Books`, made from the title by default
 * @property moveSource takes the file instead of copying it. It stays when the import fails or the book exists.
 * @property targetShelf shelf the imported book is put on
 */
data class PdfImportRequest(
    val source: File,
    val originalName: String = source.name,
    val title: String? = null,
    val author: String? = null,
    val folderName: String? = null,
    val moveSource: Boolean = false,
    val targetShelf: String? = null,
)

sealed interface PdfImportOutcome {
    val entry: BookEntry

    /** Folder below `Books`. */
    val folder: String get() = entry.root.name

    /** [shelfFound] is false when the requested shelf is gone. The book is in the library regardless. */
    data class Imported(override val entry: BookEntry, val shelfFound: Boolean = true) : PdfImportOutcome

    /** The folder already held a book, which was left as it is. */
    data class Existing(override val entry: BookEntry) : PdfImportOutcome
}

internal data class PdfFacts(val pageCount: Int, val title: String?, val author: String?)

/** What an import needs from a PDF. Tests replace it, PDFium only runs on a device. */
internal fun interface PdfInspector {
    /** Writes the cover to [cover] when page 1 can be drawn. Throws a PdfOpenException for a file that can't be read. */
    fun inspect(source: File, cover: File): PdfFacts
}

@Singleton
class PdfImporter internal constructor(
    private val filesDir: File,
    private val books: BookRepository,
    private val ioDispatcher: CoroutineDispatcher,
    private val inspector: PdfInspector,
) {
    @Inject
    constructor(
        @FilesDir filesDir: File,
        books: BookRepository,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
    ) : this(filesDir, books, ioDispatcher, PdfInspector { source, cover ->
        PdfDocumentFile.open(source).use { document ->
            writePdfCover(document, 0, PdfRegion.Full, cover)
            PdfFacts(document.pageCount, document.title, document.author)
        }
    })

    suspend fun import(request: PdfImportRequest): PdfImportOutcome = withContext(ioDispatcher) {
        staging { staging -> import(request, staging) }
    }

    suspend fun import(resolver: ContentResolver, uri: Uri, targetShelf: String? = null): PdfImportOutcome = withContext(ioDispatcher) {
        staging { staging ->
            val source = staging.resolve("download.pdf")
            val input = requireNotNull(resolver.openInputStream(uri)) { "Unable to open the selected PDF" }
            input.use { copy(it, source) }
            import(PdfImportRequest(source, resolver.importDisplayName(uri), moveSource = true, targetShelf = targetShelf), staging)
        }
    }

    /** Stores part of a page as the cover. Null when the page can't be drawn or the book is gone. */
    suspend fun setCover(entry: BookEntry, document: PdfDocumentFile, pageIndex: Int, region: PdfRegion): BookEntry? = withContext(ioDispatcher) {
        val file = entry.root.resolve("cover-${UUID.randomUUID().toString().take(8)}.jpg")
        if (!writePdfCover(document, pageIndex, region, file)) return@withContext null
        replaceCover(entry, file)
    }

    internal suspend fun replaceCover(entry: BookEntry, file: File): BookEntry? = books.storageLock.withLock {
        val current = books.loadMetadata(entry.root)
        if (current == null || current.id != entry.metadata.id) {
            file.delete()
            return@withLock null
        }
        val previous = books.coverFile(entry.copy(metadata = current))
        val updated = current.copy(cover = "Books/${entry.root.name}/${file.name}")
        try {
            books.saveMetadata(entry.root, updated)
        } catch (error: Exception) {
            file.delete()
            throw error
        }
        previous?.delete()
        entry.copy(metadata = updated)
    }

    private suspend fun import(request: PdfImportRequest, staging: File): PdfImportOutcome {
        val cover = staging.resolve(COVER)
        val facts = inspector.inspect(request.source, cover)
        val fallback = request.originalName.substringAfterLast('/').substringBeforeLast('.').trim().ifEmpty { "document" }
        val title = request.title?.trim()?.ifEmpty { null } ?: importedPdfTitle(facts.title, fallback)
        val author = (request.author ?: facts.author)?.trim()?.ifEmpty { null }

        existing(request, title)?.let { return it }

        val fileName = "${fallback.toImportedBookStorageName()}.pdf".fitUtf8PathComponent(MAX_FILE_NAME_BYTES).let {
            if (it.endsWith(".pdf")) it else "$it.pdf"
        }
        val book = staging.resolve("book").apply { check(mkdirs()) }
        val stored = book.resolve(fileName)
        if (!request.moveSource) request.source.inputStream().use { copy(it, stored) }
        if (cover.isFile) Files.move(cover.toPath(), book.resolve(COVER).toPath())
        PdfTextLayerStore(book).saveInfo(PdfInfo(facts.pageCount))
        books.sidecarDataSource.saveBookInfo(book, BookInfo(facts.pageCount, emptyMap(), images = emptyList()))

        return books.storageLock.withLock {
            // Another import of the same book may have finished during the copy
            existing(request, title)?.let { return@withLock it }
            val root = books.bookFolder(folderNames(request, title).last())
            val metadata = BookMetadata(
                id = UUID.randomUUID().toString().uppercase(),
                title = title,
                author = author,
                epubAuthorChecked = true,
                pdf = fileName,
                cover = if (book.resolve(COVER).isFile) "Books/${root.name}/$COVER" else null,
                folder = root.name,
                lastAccess = books.currentAppleReferenceDateSeconds(),
            )
            books.sidecarDataSource.saveMetadata(book, metadata)
            // Only a folder without metadata gets here, such as the rest of an interrupted deletion
            root.deleteRecursively()
            if (request.moveSource) Files.move(request.source.toPath(), stored.toPath())
            try {
                Files.move(book.toPath(), root.toPath(), StandardCopyOption.ATOMIC_MOVE)
            } catch (error: Exception) {
                if (request.moveSource) Files.move(stored.toPath(), request.source.toPath())
                throw error
            }
            val shelfFound = books.saveImportedMetadata(root, metadata, request.targetShelf)
            books.restoreArchivedStatistics(root.name)
            PdfImportOutcome.Imported(BookEntry(root, checkNotNull(books.loadMetadata(root))), shelfFound)
        }
    }

    private suspend fun existing(request: PdfImportRequest, title: String): PdfImportOutcome.Existing? {
        for (name in folderNames(request, title)) {
            val root = books.bookFolder(name)
            val metadata = books.loadMetadata(root) ?: continue
            // An EPUB of the same title is another book, unless the caller chose the folder
            if (metadata.isPdf || request.folderName != null) return PdfImportOutcome.Existing(BookEntry(root, metadata))
        }
        return null
    }

    /**
     * Folders the book can be in, new ones use the last. Folder names are the keys of Drive sync, so a PDF
     * doesn't take the one an EPUB of the same title needs. iOS does, and its library can be restored here.
     */
    private fun folderNames(request: PdfImportRequest, title: String): List<String> {
        request.folderName?.trim()?.ifEmpty { null }?.let { return listOf(it.toImportedBookStorageName()) }
        val name = title.toImportedBookStorageName()
        return listOf(name, "$name (PDF)".fitBookStorageName())
    }

    private suspend fun <T> staging(action: suspend (File) -> T): T {
        val directory = filesDir.resolve("ImportTemp/${UUID.randomUUID()}")
        try {
            check(directory.mkdirs()) { "Unable to create a folder for the import" }
            return action(directory)
        } finally {
            directory.deleteRecursively()
        }
    }

    private suspend fun copy(input: InputStream, target: File) {
        val context = currentCoroutineContext()
        target.outputStream().use { output ->
            val buffer = ByteArray(COPY_BUFFER)
            while (true) {
                context.ensureActive()
                val count = input.read(buffer)
                if (count < 0) break
                output.write(buffer, 0, count)
            }
            output.fd.sync()
        }
    }

    private companion object {
        const val COVER = "cover.jpg"
        const val COPY_BUFFER = 1 shl 18
        const val MAX_FILE_NAME_BYTES = 250
    }
}

/** Titles left by the program that made the file are worse than the file name. */
internal fun importedPdfTitle(title: String?, fileName: String): String {
    val candidate = title?.trim().orEmpty()
    val lowered = candidate.lowercase()
    val isJunk = candidate.isEmpty() || lowered == "untitled" ||
        lowered.startsWith("microsoft word - ") || lowered.startsWith("microsoft powerpoint - ") ||
        candidate.all { it.code < 128 } && fileName.any { it.code >= 128 }
    return if (isJunk) fileName else candidate
}
