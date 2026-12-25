package moe.antimony.hoshi.features.pdf.importing

import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import moe.antimony.hoshi.epub.BookMetadata
import moe.antimony.hoshi.epub.BookRepository
import moe.antimony.hoshi.epub.BookShelf
import moe.antimony.hoshi.epub.EpubBookParser
import moe.antimony.hoshi.epub.ReadingSession
import moe.antimony.hoshi.features.pdf.engine.PdfOpenException
import moe.antimony.hoshi.features.pdf.text.PdfTextLayerStore
import moe.antimony.hoshi.features.sync.SyncStorage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PdfImporterTest {
    @get:Rule val temporary = TemporaryFolder()
    private val files by lazy { temporary.newFolder("files") }
    private val books by lazy { BookRepository(files) }
    private var facts = PdfFacts(pageCount = 12, title = null, author = null)
    private var failure: Exception? = null
    private val importer by lazy {
        PdfImporter(files, books, Dispatchers.IO) { _, cover ->
            failure?.let { throw it }
            cover.writeText("cover")
            facts
        }
    }

    private fun source(name: String = "吾輩は猫である.pdf", content: String = "%PDF-content") =
        temporary.root.resolve(name).apply { writeText(content) }

    @Test fun storesACompleteBookAndKeepsTheSource() = runBlocking {
        val source = source()
        facts = PdfFacts(12, "Microsoft Word - draft", " 夏目漱石 ")
        val outcome = importer.import(PdfImportRequest(source)) as PdfImportOutcome.Imported
        val (root, metadata) = outcome.entry
        assertEquals("吾輩は猫である (PDF)", outcome.folder)
        assertEquals("吾輩は猫である", metadata.title)
        assertEquals("夏目漱石", metadata.author)
        assertEquals("吾輩は猫である.pdf", metadata.pdf)
        assertNull(metadata.epub)
        assertFalse(metadata.isCloudPlaceholder)
        assertEquals("%PDF-content", books.pdfFile(outcome.entry)?.readText())
        assertEquals("cover", books.coverFile(outcome.entry)?.readText())
        assertEquals(12, books.loadBookInfo(root)?.characterCount)
        assertEquals(12, PdfTextLayerStore(root).loadInfo()?.pageCount)
        assertTrue(source.isFile)
        assertEquals(outcome.entry, books.loadBookEntry(metadata.id))
        assertEquals(emptyList<String>(), files.resolve("ImportTemp").list()?.toList())
    }

    @Test fun takesTheCallersTitleAuthorFolderAndFile() = runBlocking {
        val source = source("download.tmp")
        val outcome = importer.import(PdfImportRequest(source, "book.pdf", "Title: 1", "Author", "Calibre 12", moveSource = true))
        assertTrue(outcome is PdfImportOutcome.Imported)
        assertEquals("Calibre 12", outcome.folder)
        assertEquals("Title: 1", outcome.entry.metadata.title)
        assertEquals("Author", outcome.entry.metadata.author)
        assertEquals("book.pdf", outcome.entry.metadata.pdf)
        assertFalse(source.exists())
        assertTrue(books.pdfFile(outcome.entry)!!.isFile)
    }

    @Test fun anExistingBookIsReturnedUntouched() = runBlocking {
        val first = importer.import(PdfImportRequest(source()))
        val again = source(content = "%PDF-other")
        val second = importer.import(PdfImportRequest(again, moveSource = true))
        assertTrue(second is PdfImportOutcome.Existing)
        assertEquals(first.entry, second.entry)
        assertEquals("%PDF-content", books.pdfFile(second.entry)?.readText())
        assertTrue(again.isFile)
    }

    @Test fun anEpubAndAPdfOfTheSameTitleAreSeparateBooks() = runBlocking {
        val epub = books.createBookDirectoryForImportedTitle("Book")
        books.saveMetadata(epub, BookMetadata("E", "Book", folder = "Book", epub = "Book.epub", lastAccess = 0.0))
        val pdf = importer.import(PdfImportRequest(source("Book.pdf")))
        assertTrue(pdf is PdfImportOutcome.Imported)
        assertEquals("E", books.loadMetadata(epub)?.id)
    }

    @Test fun aPdfRestoredFromIosIsFoundAndNeverOverwrittenByAnEpub() = runBlocking {
        val root = books.createBookDirectory("Book")
        books.saveMetadata(root, BookMetadata("P", "Book", folder = "Book", pdf = "Book.pdf", lastAccess = 0.0))
        assertEquals("P", importer.import(PdfImportRequest(source("Book.pdf"))).entry.metadata.id)
        assertEquals("Book (EPUB)", books.createBookDirectoryForImportedTitle("Book").name)
    }

    @Test fun aFailedImportLeavesNothingBehind() = runBlocking {
        for (error in listOf(PdfOpenException.PasswordProtected(), PdfOpenException.Empty(), PdfOpenException.Unreadable(IOException("bad")))) {
            failure = error
            val source = source()
            val thrown = runCatching { importer.import(PdfImportRequest(source, moveSource = true)) }.exceptionOrNull()
            assertEquals(error.javaClass, thrown?.javaClass)
            assertTrue(source.isFile)
            assertEquals(emptyList<File>(), books.loadAllBooks())
            assertEquals(emptyList<String>(), files.resolve("ImportTemp").list()?.toList())
        }
    }

    @Test fun putsTheBookOnTheShelfAndReportsAMissingOne() = runBlocking {
        books.saveShelves(listOf(BookShelf("Shelf", emptyList())))
        val found = importer.import(PdfImportRequest(source("a.pdf"), targetShelf = "Shelf")) as PdfImportOutcome.Imported
        assertTrue(found.shelfFound)
        assertEquals(listOf(found.entry.metadata.id), books.loadShelves().single().bookIds)
        val missing = importer.import(PdfImportRequest(source("b.pdf"), targetShelf = "Gone")) as PdfImportOutcome.Imported
        assertFalse(missing.shelfFound)
        assertEquals(2, books.loadBookEntries().size)
    }

    @Test fun reimportingADeletedBookBringsItsStatisticsBack() = runBlocking {
        val store = SyncStorage(files, books, Dispatchers.IO, EpubBookParser())
        val first = importer.import(PdfImportRequest(source()))
        books.statisticsStore.saveTrackedSession(first.entry.root, "s", ReadingSession(1_700_000_000_000, 1_700_000_060_000, 400, 60.0))
        store.deleteBook(first.entry)
        assertFalse(first.entry.root.exists())
        val second = importer.import(PdfImportRequest(source()))
        assertEquals(setOf("s"), books.loadSessions(second.entry.root).keys)
        assertTrue(store.state.books.isEmpty())
    }

    @Test fun replacingTheCoverDeletesThePreviousOne() = runBlocking {
        val entry = importer.import(PdfImportRequest(source())).entry
        val cover = entry.root.resolve("cover-12345678.jpg").apply { writeText("cropped") }
        val updated = importer.replaceCover(entry, cover)!!
        assertEquals("cropped", books.coverFile(updated)?.readText())
        assertFalse(entry.root.resolve("cover.jpg").exists())
        val stale = entry.root.resolve("cover-2.jpg").apply { writeText("x") }
        assertNull(importer.replaceCover(entry.copy(metadata = entry.metadata.copy(id = "other")), stale))
        assertFalse(stale.exists())
    }

    @Test fun titlesFromTheProgramThatMadeTheFileAreIgnored() {
        assertEquals("file", importedPdfTitle("  ", "file"))
        assertEquals("file", importedPdfTitle("Untitled", "file"))
        assertEquals("file", importedPdfTitle("Microsoft PowerPoint - deck", "file"))
        assertEquals("猫", importedPdfTitle("Print Layout 1", "猫"))
        assertEquals("猫", importedPdfTitle("猫", "scan"))
        assertEquals("A Book", importedPdfTitle(" A Book ", "scan"))
    }

    @Test fun contentDecidesWhatAFileIs() {
        assertTrue(isPdf("\u0000junk\n%PDF-1.7".toByteArray(), "book.epub"))
        assertFalse(isPdf(byteArrayOf(0x50, 0x4b, 3, 4), "book.pdf"))
        assertTrue(isPdf("damaged".toByteArray(), "book.PDF"))
        assertFalse(isPdf("damaged".toByteArray(), "book"))
        assertEquals(1024, ByteArray(5000).inputStream().readPdfHead().size)
    }
}
