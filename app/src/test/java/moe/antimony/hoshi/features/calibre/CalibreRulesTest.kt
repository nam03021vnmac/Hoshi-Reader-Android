package moe.antimony.hoshi.features.calibre

import java.io.File
import java.io.IOException
import java.util.zip.ZipException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import moe.antimony.hoshi.epub.BookEntry
import moe.antimony.hoshi.features.bookshelf.EpubFileImporter
import moe.antimony.hoshi.features.calibre.CalibreFormat.Epub
import moe.antimony.hoshi.features.calibre.CalibreFormat.Pdf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CalibreRulesTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun theLinkIsReadableByIosAndBack() {
        val link = CalibreLink("http://192.168.1.2:8080", "Lib", 7, "u", "pdf", "2024-01-01T00:00:00+00:00", CalibreLink.swiftDate(978_307_200_500))
        link.save(folder.root)
        assertEquals(listOf("calibre.json"), folder.root.list()!!.toList())
        assertEquals(link, CalibreLink.load(folder.root))
        assertEquals(0.5, link.downloadedAt, 0.0)

        folder.root.resolve("calibre.json").writeText(
            """{"bookId":3,"downloadedAt":786000000.25,"format":"epub","libraryId":"L","serverURL":"http://h","uuid":"x"}""",
        )
        assertEquals(CalibreLink("http://h", "L", 3, "x", "epub", null, 786000000.25), CalibreLink.load(folder.root))
        folder.root.resolve("calibre.json").writeText("{")
        assertNull(CalibreLink.load(folder.root))
    }

    @Test
    fun aBookIsFoundByItsLinkOrByTitleAndFormat() {
        val index = CalibreLocalIndex(
            listOf(
                book("Renamed", Epub, uuid = "u1"),
                book("Mine", Epub),
                book("Scan (PDF)", Pdf),
                book("Gone", null, uuid = "u4", linked = Epub),
            ),
        )
        assertEquals("Renamed", index.find("u1", "Other", Epub)?.folder)
        assertNull("another format of a linked book", index.find("u1", "Other", Pdf))
        assertEquals("Mine", index.find("u2", "Mine", Epub)?.folder)
        assertNull("the title alone isn't enough", index.find("u2", "Mine", Pdf))
        assertNull("a linked book belongs to its own uuid", index.find("u2", "Renamed", Epub))
        assertEquals("Scan (PDF)", index.find("u3", "Scan", Pdf)?.folder)
        assertNull("its file was removed", index.find("u4", "Gone", Epub))
        assertEquals("Mine", index.find(CalibreBook(2, "Mine", uuid = "u2", formats = listOf("pdf", "epub")))?.folder)
        assertNull(index.find(CalibreBook(2, "Mine", uuid = "u2", formats = listOf("mobi"))))
    }

    @Test
    fun aNewBookGetsAFolderOfItsOwn() {
        assertEquals(CalibrePlacement.New("Tale"), place(emptyList(), Epub))
        assertEquals(CalibrePlacement.New("Tale (PDF)"), place(emptyList(), Pdf))
        assertEquals(CalibrePlacement.New("Tale (7)"), place(listOf(book("Tale", Epub, uuid = "other")), Epub))
        assertEquals(CalibrePlacement.New("Tale (7)"), place(listOf(book("Tale", Pdf)), Epub))
        assertEquals(CalibrePlacement.New("Tale (7) 2"), place(listOf(book("Tale", Pdf), book("Tale (7)", Pdf)), Epub))
        val full = listOf("Tale", "Tale (7)") + (2..9).map { "Tale (7) $it" }
        expect<CalibreException.Rule> { place(full.map { book(it, Epub, uuid = "o-$it") }, Epub) }
    }

    @Test
    fun aBookThatIsHereIsLinkedInstead() {
        assertEquals(CalibrePlacement.Existing("Tale"), place(listOf(book("Tale", Epub)), Epub))
        assertEquals(CalibrePlacement.Existing("Old name"), place(listOf(book("Old name", Epub, uuid = "u")), Epub))
        assertEquals(CalibrePlacement.Existing("Tale"), place(listOf(book("Tale", Pdf)), Pdf))
        // An import that was cut off before the link was written.
        val interrupted = listOf(book("Tale", Epub, uuid = "other"), book("Tale (7)", Epub))
        assertEquals(CalibrePlacement.Existing("Tale (7)"), place(interrupted, Epub, previous = "Tale (7)"))
        assertEquals(CalibrePlacement.New("Tale (7) 2"), place(interrupted, Epub))
    }

    @Test
    fun foldersWithoutAFileCanBeUsed() {
        assertEquals("an empty folder", CalibrePlacement.New("Tale"), place(listOf(CalibreLocalBook("Tale", null, emptySet())), Epub))
        assertEquals("a cloud book", CalibrePlacement.New("Tale"), place(listOf(book("Tale", null)), Epub))
        assertEquals("the EPUB was removed", CalibrePlacement.New("Old"), place(listOf(book("Old", null, uuid = "u", linked = Epub)), Epub))
        assertEquals("someone else's", CalibrePlacement.New("Tale (7)"), place(listOf(book("Tale", null, uuid = "o", linked = Epub)), Epub))
        assertEquals("a cloud EPUB is no place for a PDF", CalibrePlacement.New("Tale (PDF) (7)"), place(listOf(book("Tale (PDF)", null)), Pdf))
        assertEquals(CalibrePlacement.New("Tale (7)"), place(listOf(CalibreLocalBook("Tale", null, emptySet(), damaged = true)), Epub))
    }

    @Test
    fun namesAreValidFolders() {
        fun name(title: String) = (place(emptyList(), Epub, title = title) as CalibrePlacement.New).folder
        assertEquals("a_b_c", name("a/b:c"))
        assertEquals("_hidden", name(".hidden"))
        assertEquals("_.", name(".."))
        assertTrue(name("漢".repeat(200)).toByteArray().size <= 250)
        // Decomposed and composed names are the same folder.
        assertEquals(CalibrePlacement.Existing("が"), place(listOf(book("が", Epub)), Epub, title = "\u304b\u3099"))
    }

    @Test
    fun theSeriesPlanSortsVolumes() {
        fun volume(id: Int, vararg formats: String, size: Long = 10) =
            CalibreBook(id, "V$id", uuid = "u$id", formats = formats.toList(), sizes = formats.associateWith { size })
        val volumes = listOf(
            volume(1, "epub"), volume(2, "mobi"), volume(3, "epub", "pdf"), volume(4, "epub"), volume(5, "epub"), volume(6, "epub", size = 5),
        )
        val index = CalibreLocalIndex(listOf(book("V1", Epub), book("V2", Epub)))
        fun job(id: Int, state: CalibreJobState) = "u$id" to
            CalibreJob("j$id", "u$id", id, "s", "L", "V$id", format = Epub, sequence = id, state = state)
        val plan = CalibreSeriesPlan.of(volumes, index, mapOf(job(4, CalibreJobState.Queued), job(5, CalibreJobState.Failed)))
        assertEquals(listOf(3 to Pdf, 5 to Epub, 6 to Epub), plan.requests.map { it.book.id to it.format })
        assertEquals(listOf("V1"), plan.present)
        assertEquals(1, plan.unsupported)
        assertEquals(1, plan.running)
        assertEquals(25L, plan.bytes)
    }

    @Test
    fun theNoticeShowsWhatRunsAndCountsFinishedBooks() {
        fun job(id: Int, state: CalibreJobState, received: Long = 0) =
            CalibreJob("$id", "u$id", id, "s", "L", "T$id", format = Epub, sequence = id, state = state, size = 100, received = received)
        val notice = CalibreDownloadManager.notice(
            listOf(job(3, CalibreJobState.Queued), job(1, CalibreJobState.Done), job(2, CalibreJobState.Downloading, 50), job(4, CalibreJobState.Queued)),
        )!!
        assertEquals("T2", notice.title)
        assertEquals(0.375f, notice.fraction!!, 0.001f)
        assertNull(CalibreDownloadManager.notice(listOf(job(1, CalibreJobState.Done))))
    }

    @Test
    fun pickingASortAgainTurnsItAround() {
        val start = CalibreBrowserSettings()
        assertEquals(CalibreSort.Added to true, start.sort to start.descending)
        val title = start.picked(CalibreSort.Title)
        assertFalse(title.descending)
        assertTrue(title.picked(CalibreSort.Title).descending)
        assertTrue(title.picked(CalibreSort.Size).descending)
    }

    @Test
    fun onlyABrokenEpubIsFetchedAgain(): Unit = runBlocking {
        val request = CalibreImportRequest(folder.newFile("a.epub"), Epub, "T", null, "T", null)
        fun importer(answer: () -> BookEntry?) = CalibreEpubImporter(
            object : EpubFileImporter {
                override suspend fun importEpubFile(file: File, folder: String, title: String, author: String?, targetShelf: String?) = answer()
            },
        )
        assertEquals(CalibreImportOutcome.Existing("T"), importer { null }.import(request))
        for (broken in listOf(ZipException("zip"), IllegalArgumentException("no spine"))) {
            assertEquals(broken, expect<CalibreException.UnusableFile> { importer { throw broken }.import(request) }.cause)
        }
        assertFalse(expect<IOException> { importer { throw IOException("disk full") }.import(request) } is CalibreException)
        assertEquals("stop", expect<CancellationException> { importer { throw CancellationException("stop") }.import(request) }.message)
    }

    private fun place(books: List<CalibreLocalBook>, format: CalibreFormat, title: String = "Tale", previous: String? = null) =
        CalibreFolders.place(CalibreLocalIndex(books), "u", 7, title, format, previous)

    /** [format] is the file that is here; [linked] the one named in the link. */
    private fun book(name: String, format: CalibreFormat?, uuid: String? = null, linked: CalibreFormat? = format) = CalibreLocalBook(
        folder = name,
        bookId = "id-$name",
        formats = setOfNotNull(format),
        link = uuid?.let { CalibreLink("http://h", "L", 1, it, linked!!.key, null, 0.0) },
    )
}
