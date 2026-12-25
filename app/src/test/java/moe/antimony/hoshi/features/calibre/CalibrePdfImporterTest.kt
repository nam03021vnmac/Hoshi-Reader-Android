package moe.antimony.hoshi.features.calibre

import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import moe.antimony.hoshi.epub.BookEntry
import moe.antimony.hoshi.epub.BookRepository
import moe.antimony.hoshi.epub.BookShelf
import moe.antimony.hoshi.features.pdf.engine.PdfOpenException
import moe.antimony.hoshi.features.pdf.importing.PdfFacts
import moe.antimony.hoshi.features.pdf.importing.PdfImporter
import moe.antimony.hoshi.features.sync.SyncStorage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CalibrePdfImporterTest {
    @get:Rule val temporary = TemporaryFolder()
    private val files by lazy { temporary.newFolder("files") }
    private val books by lazy { BookRepository(files) }
    private var failure: Exception? = null
    private val importer by lazy {
        CalibrePdfImporter(PdfImporter(files, books, Dispatchers.IO) { _, _ ->
            failure?.let { throw it }
            PdfFacts(pageCount = 3, title = "From the file", author = "Someone")
        })
    }

    private fun request(shelf: String? = null) = CalibreImportRequest(
        file = temporary.root.resolve("staged").apply { writeText("%PDF-content") },
        format = CalibreFormat.Pdf,
        title = "Title: 1",
        author = "Author",
        folderName = "Title 1 (PDF)",
        shelf = shelf,
    )

    @Test fun usesCalibresNamesAndCreatesNoSyncRecordOnAShelf(): Unit = runBlocking {
        val sync = SyncStorage(files, books, Dispatchers.IO)
        books.saveShelves(listOf(BookShelf("Saga", emptyList()), BookShelf("Other", emptyList())))
        val request = request("Saga")
        assertEquals(CalibreImportOutcome.Imported("Title 1 (PDF)"), importer.import(request))
        assertFalse(request.file.exists())

        val root = files.resolve("Books/Title 1 (PDF)")
        val metadata = books.loadMetadata(root)!!
        assertEquals("Title: 1", metadata.title)
        assertEquals("Author", metadata.author)
        assertEquals("Title 1 (PDF).pdf", metadata.pdf)
        assertEquals(true, metadata.shelves?.get("Saga")?.value)

        books.moveBooksToShelf(listOf(BookEntry(root, metadata)), "Other")
        assertEquals(true, books.loadMetadata(root)?.shelves?.get("Other")?.value)
        assertTrue(sync.transaction { sync.state.books.isEmpty() })
    }

    @Test fun aTakenFolderKeepsItsBookAndTheFile(): Unit = runBlocking {
        importer.import(request())
        val again = request()
        assertEquals(CalibreImportOutcome.Existing("Title 1 (PDF)"), importer.import(again))
        assertTrue(again.file.isFile)
    }

    @Test fun onlyAFileThatCannotBeOpenedIsUnusable(): Unit = runBlocking {
        failure = PdfOpenException.Unreadable()
        assertTrue(runCatching { importer.import(request()) }.exceptionOrNull() is CalibreException.UnusableFile)
        failure = IOException("disk full")
        assertEquals("disk full", runCatching { importer.import(request()) }.exceptionOrNull()?.message)
    }
}
