package moe.antimony.hoshi.features.calibre

import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import moe.antimony.hoshi.R
import moe.antimony.hoshi.features.calibre.CalibreFormat.Epub
import moe.antimony.hoshi.features.calibre.CalibreFormat.Pdf
import moe.antimony.hoshi.features.downloads.FileTransfer
import moe.antimony.hoshi.features.downloads.TransferFreeSpaceMargin
import moe.antimony.hoshi.features.downloads.TransferNotice
import moe.antimony.hoshi.features.downloads.moveAtomicallyTo
import moe.antimony.hoshi.ui.UiText
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TemporaryFolder

class CalibreDownloadManagerTest {
    private val folder = TemporaryFolder()
    private val server = CalibreTestServer()
    @get:Rule val rules: RuleChain = RuleChain.outerRule(folder).around(server)

    private val library = FakeLibrary()
    private val work by lazy { folder.root.resolve("work") }
    private val epub = byteArrayOf('P'.code.toByte(), 'K'.code.toByte(), 3, 4) + ByteArray(50_000) { (it % 251).toByte() }

    @Test
    fun downloadsImportsAndLinks(): Unit = runBlocking {
        val book = server.addBook(1)
        serve(1)
        val manager = manager()
        manager.enqueue(listOf(CalibreRequest(book, Epub)))
        manager.await("uuid-1", CalibreJobState.Done)

        val request = library.imports.single()
        assertEquals(listOf("Book 1", "Writer 1", "Book 1", null), listOf(request.title, request.author, request.folderName, request.shelf))
        val local = library.current().folder("Book 1")!!
        val link = local.link!!
        assertEquals(listOf(server.url, "Lib", 1, "uuid-1", "epub"), listOf(link.serverURL, link.libraryId, link.bookId, link.uuid, link.format))
        assertArrayEquals(epub, library.files.getValue("Book 1"))
        waitUntil { work.list()!!.toList() == listOf("jobs.json") }
    }

    @Test
    fun twoDownloadAtATimeInOrder(): Unit = runBlocking {
        val books = (1..5).map { server.addBook(it) }
        val gates = (1..5).associateWith { CompletableDeferred<Unit>() }
        val started = CopyOnWriteArrayList<Int>()
        books.forEach { book ->
            server.routes["/get/epub/${book.id}/Lib"] = {
                started += book.id
                runBlocking { gates.getValue(book.id).await() }
                file()
            }
        }
        val manager = manager()
        manager.enqueue(books.map { CalibreRequest(it, Epub) })
        waitUntil { started.size == 2 }
        delay(200)
        assertEquals(setOf(1, 2), started.toSet())
        assertEquals(2, manager.jobs.value.values.count { it.state == CalibreJobState.Downloading })

        gates.getValue(2).complete(Unit)
        manager.await("uuid-2", CalibreJobState.Done)
        waitUntil { started.size == 3 }
        delay(200)
        assertEquals(3, started.last())
        assertEquals(3, started.size)
        gates.values.forEach { it.complete(Unit) }
        books.forEach { manager.await(it.uuid!!, CalibreJobState.Done) }
        assertEquals(listOf(4, 5), started.takeLast(2).sorted())
    }

    @Test
    fun anImportDoesNotHoldUpTheNextDownloadAndImportsTakeTurns(): Unit = runBlocking {
        val books = (1..4).map { server.addBook(it).also { book -> serve(book.id) } }
        val gate = CompletableDeferred<Unit>()
        library.beforeImport = { gate.await() }
        val manager = manager()
        manager.enqueue(books.map { CalibreRequest(it, Epub) })
        withTimeout(10_000) { manager.jobs.first { all -> all.size == 4 && all.values.all { it.state == CalibreJobState.Importing } } }
        waitUntil { library.importing == 1 }
        gate.complete(Unit)
        books.forEach { manager.await(it.uuid!!, CalibreJobState.Done) }
        assertEquals(1, library.mostAtOnce)
    }

    @Test
    fun cancellingFreesTheSlotAndForgetsTheFile(): Unit = runBlocking {
        val books = (1..3).map { server.addBook(it) }
        serve(1, slow = true)
        serve(2, slow = true)
        serve(3)
        val manager = manager()
        manager.enqueue(books.map { CalibreRequest(it, Epub) })
        withTimeout(10_000) { manager.jobs.first { all -> (all["uuid-1"]?.received ?: 0) > 0 } }
        onMain { manager.cancel("uuid-1") }
        manager.await("uuid-3", CalibreJobState.Done)
        assertFalse("uuid-1" in manager.jobs.value)

        onMain { manager.cancelAll() }
        waitUntil { work.listFiles()!!.none(File::isDirectory) }
        assertEquals(setOf("uuid-3"), manager.jobs.value.keys)
        onMain { manager.clearFinished() }
        assertTrue(manager.jobs.value.isEmpty())
        assertEquals(listOf("Book 3"), library.current().books.map { it.folder })
    }

    @Test
    fun aRunningImportCannotBeCancelled(): Unit = runBlocking {
        val book = server.addBook(1).also { serve(1) }
        val gate = CompletableDeferred<Unit>()
        library.beforeImport = { gate.await() }
        val manager = manager()
        manager.enqueue(listOf(CalibreRequest(book, Epub)))
        manager.await("uuid-1", CalibreJobState.Importing)
        onMain {
            manager.cancel("uuid-1")
            manager.cancelAll()
        }
        gate.complete(Unit)
        manager.await("uuid-1", CalibreJobState.Done)
    }

    @Test
    fun retryResumesAFailedDownloadInItsPlace(): Unit = runBlocking {
        val book = server.addBook(1)
        server.routes["/get/epub/1/Lib"] = { file().setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY) }
        val manager = manager()
        manager.enqueue(listOf(CalibreRequest(book, Epub)))
        val failed = manager.await("uuid-1", CalibreJobState.Failed)
        assertFalse(failed.staged)
        serve(1)
        server.requests.clear()
        onMain { manager.retryFailed() }
        val done = manager.await("uuid-1", CalibreJobState.Done)
        assertEquals(failed.sequence, done.sequence)
        val range = server.requests.single { it.path!!.contains("/get/epub/") }.getHeader("Range")
        assertTrue("$range", range!!.startsWith("bytes="))
        assertArrayEquals(epub, library.files.getValue("Book 1"))
    }

    @Test
    fun retryImportsAStagedFileWithoutDownloading(): Unit = runBlocking {
        val book = server.addBook(1).also { serve(1) }
        library.failure = IOException("disk full")
        val manager = manager()
        manager.enqueue(listOf(CalibreRequest(book, Epub)))
        assertTrue(manager.await("uuid-1", CalibreJobState.Failed).staged)
        library.failure = null
        onMain { manager.retry("uuid-1") }
        manager.await("uuid-1", CalibreJobState.Done)
        assertEquals(1, server.count("/get/epub/1/Lib"))
        assertEquals(2, library.imports.size)
    }

    @Test
    fun anUnusableFileIsFetchedAgain(): Unit = runBlocking {
        val book = server.addBook(1)
        server.routes["/get/epub/1/Lib"] = { server.json("<html>a login page</html>") }
        val manager = manager()
        manager.enqueue(listOf(CalibreRequest(book, Epub)))
        val failed = manager.await("uuid-1", CalibreJobState.Failed)
        assertEquals(UiText.Resource(R.string.calibre_error_wrong_type_format, "EPUB"), failed.error)
        assertFalse(failed.staged)
        serve(1)
        onMain { manager.retry("uuid-1") }
        manager.await("uuid-1", CalibreJobState.Done)
        assertEquals(2, server.count("/get/epub/1/Lib"))
    }

    @Test
    fun aBookThatIsHereIsLinkedWithoutDownloading(): Unit = runBlocking {
        library.add(CalibreLocalBook("Book 1", "id", setOf(Epub)))
        val manager = manager()
        manager.enqueue(listOf(CalibreRequest(server.addBook(1), Epub)), shelf = "Saga")
        manager.await("uuid-1", CalibreJobState.Done)
        assertEquals(0, server.count("/get/epub/1/Lib"))
        assertEquals("uuid-1", library.current().folder("Book 1")!!.link!!.uuid)
        assertEquals(listOf("Book 1" to "Saga"), library.moved)
    }

    @Test
    fun aFolderTakenDuringTheImportSendsItElsewhere(): Unit = runBlocking {
        val book = server.addBook(1).also { serve(1) }
        library.takenDuringImport = CalibreLocalBook("Book 1", "id", setOf(Pdf))
        val manager = manager()
        manager.enqueue(listOf(CalibreRequest(book, Epub)))
        assertEquals("Book 1 (1)", manager.await("uuid-1", CalibreJobState.Done).folder)
        assertNull(library.current().folder("Book 1")!!.link)
        assertEquals(1, server.count("/get/epub/1/Lib"))
    }

    @Test
    fun seriesVolumesGoOnTheirShelf(): Unit = runBlocking {
        val books = (1..3).map { server.addBook(it, series = "Saga").also { book -> serve(book.id) } }
        val manager = manager()
        manager.enqueue(books.map { CalibreRequest(it, Epub) }, shelf = "Saga")
        books.forEach { manager.await(it.uuid!!, CalibreJobState.Done) }
        assertEquals(listOf("Saga", "Saga", "Saga"), library.imports.map { it.shelf })
        assertEquals(setOf("Saga"), library.shelves)
    }

    @Test
    fun aPdfFailsVisiblyBeforeItIsDownloadedWithoutAPdfImporter(): Unit = runBlocking {
        val manager = manager(pdf = CalibrePdfImporterPlaceholder())
        manager.enqueue(listOf(CalibreRequest(server.addBook(1, "pdf"), Pdf)))
        assertEquals(UiText.Resource(R.string.calibre_error_pdf_unavailable), manager.await("uuid-1", CalibreJobState.Failed).error)
        assertEquals(0, server.count("/get/pdf/1/Lib"))
    }

    @Test
    fun aPdfIsImportedByItsOwnImporter(): Unit = runBlocking {
        server.routes["/get/pdf/1/Lib"] = { MockResponse().setBody("%PDF-1.7 test") }
        val manager = manager()
        manager.enqueue(listOf(CalibreRequest(server.addBook(1, "pdf"), Pdf)))
        assertEquals("Book 1 (PDF)", manager.await("uuid-1", CalibreJobState.Done).folder)
        assertEquals("pdf", library.current().folder("Book 1 (PDF)")!!.link!!.format)
    }

    @Test
    fun spaceIsCheckedAgainstTheOtherDownloadsToo(): Unit = runBlocking {
        val first = server.addBook(1, size = 60_000)
        val second = server.addBook(2, size = 60_000)
        serve(1, slow = true)
        serve(2)
        library.free = TransferFreeSpaceMargin + 100_000
        val manager = manager()
        manager.enqueue(listOf(CalibreRequest(first, Epub)))
        withTimeout(10_000) { manager.jobs.first { (it["uuid-1"]?.received ?: 0) > 0 } }
        assertTrue(onMain { manager.spaceShortfall(60_000) }!! > 100_000)
        assertNull(onMain { manager.spaceShortfall(10_000) })
        manager.enqueue(listOf(CalibreRequest(second, Epub)))
        val failed = manager.await("uuid-2", CalibreJobState.Failed)
        assertEquals(UiText.Resource(R.string.abs_error_no_space_format, 1L), failed.error)
        assertEquals(0, server.count("/get/epub/2/Lib"))
        onMain { manager.cancelAll() }
        waitUntil { manager.jobs.value.keys == setOf("uuid-2") }
    }

    @Test
    fun aStoppedQueueContinuesInANewProcess(): Unit = runBlocking {
        val books = (1..4).map { server.addBook(it) }
        serve(1, slow = true)
        serve(2, slow = true)
        serve(3)
        serve(4)
        val settings = connected()
        val host = Host()
        val first = manager(host = host, settings = settings)
        first.enqueue(books.map { CalibreRequest(it, Epub) }, shelf = "Saga")
        withTimeout(10_000) { first.jobs.first { all -> listOf("uuid-1", "uuid-2").all { (all[it]?.received ?: 0) > 10_000 } } }
        host.stop()
        assertEquals(4, first.jobs.value.values.count { it.active })

        serve(1)
        serve(2)
        server.requests.clear()
        val revived = manager(host = Host(scheduled = true), settings = settings, start = true)
        books.forEach { revived.await(it.uuid!!, CalibreJobState.Done) }
        assertEquals(setOf("Saga"), library.imports.map { it.shelf }.toSet())
        for (id in 1..2) {
            val range = server.requests.single { it.path!!.contains("/get/epub/$id/") }.getHeader("Range")!!
            assertTrue(range, range.removePrefix("bytes=").removeSuffix("-").toInt() >= 10_000)
            assertArrayEquals(epub, library.files.getValue("Book $id"))
        }
    }

    @Test
    fun aQueueTheSystemDroppedWaitsForRetry(): Unit = runBlocking {
        val books = (1..2).map { server.addBook(it) }
        serve(1, slow = true)
        serve(2, slow = true)
        val settings = connected()
        val host = Host()
        val first = manager(host = host, settings = settings)
        first.enqueue(books.map { CalibreRequest(it, Epub) })
        withTimeout(10_000) { first.jobs.first { all -> (all["uuid-1"]?.received ?: 0) > 0 } }
        host.stop()

        val revived = manager(settings = settings)
        assertEquals(UiText.Resource(R.string.abs_error_interrupted), revived.await("uuid-1", CalibreJobState.Failed).error)
        serve(1)
        serve(2)
        onMain { revived.retryFailed() }
        books.forEach { revived.await(it.uuid!!, CalibreJobState.Done) }
    }

    @Test
    fun anImportCutOffBeforeItsLinkIsFoundAgain(): Unit = runBlocking {
        val book = server.addBook(1).also { serve(1) }
        // The title belongs to another server book, so this one goes to a folder that no title leads to.
        library.add(CalibreLocalBook("Book 1", "id", setOf(Epub), CalibreLink("http://h", "L", 9, "other", "epub", null, 0.0)))
        library.linkFailure = IOException("killed")
        val settings = connected()
        val host = Host()
        val first = manager(host = host, settings = settings)
        first.enqueue(listOf(CalibreRequest(book, Epub)))
        first.await("uuid-1", CalibreJobState.Failed)
        host.finish()
        library.linkFailure = null

        val revived = manager(settings = settings)
        revived.await("uuid-1", CalibreJobState.Failed)
        onMain { revived.retry("uuid-1") }
        assertEquals("Book 1 (1)", revived.await("uuid-1", CalibreJobState.Done).folder)
        assertEquals(1, library.imports.size)
        assertEquals(1, server.count("/get/epub/1/Lib"))
    }

    @Test
    fun aDownloadLogsInAgainWhenItsNonceExpired(): Unit = runBlocking {
        val login = DigestLogin("me", "right").also { server.login = it }
        val book = server.addBook(1).also { serve(1) }
        val settings = server.server()
        val probe = settings.probe(server.url, "me", "right")
        settings.connect(probe, probe.info.libraries.single())
        settings.client().libraryInfo()
        login.nonce = "nonce2"
        val manager = manager(settings = settings)
        manager.enqueue(listOf(CalibreRequest(book, Epub)))
        manager.await("uuid-1", CalibreJobState.Done)
        assertEquals(2, server.count("/get/epub/1/Lib"))
    }

    @Test
    fun serverErrorsAreNotRetriedAndExplained(): Unit = runBlocking {
        val manager = manager()
        manager.enqueue(listOf(CalibreRequest(server.addBook(1), Epub)))
        assertEquals(UiText.Resource(R.string.calibre_error_gone), manager.await("uuid-1", CalibreJobState.Failed).error)
        assertEquals(1, server.count("/get/epub/1/Lib"))
        manager.enqueue(listOf(CalibreRequest(CalibreBook(5, "No id", formats = listOf("epub")), Epub)))
        assertEquals(UiText.Resource(R.string.calibre_error_no_identifier), manager.await("calibre-5", CalibreJobState.Failed).error)
    }

    // Helpers

    private fun file(bytes: ByteArray = epub) = MockResponse().setHeader("ETag", "\"v1\"").setBody(Buffer().write(bytes))

    private fun serve(id: Int, slow: Boolean = false) {
        server.routes["/get/epub/$id/Lib"] = { request: RecordedRequest ->
            val offset = request.getHeader("Range")?.removePrefix("bytes=")?.removeSuffix("-")?.toInt()
            val response = if (offset == null) {
                file()
            } else {
                file(epub.copyOfRange(offset, epub.size)).setResponseCode(206)
                    .setHeader("Content-Range", "bytes $offset-${epub.size - 1}/${epub.size}")
            }
            if (slow) response.throttleBody(4_000, 300, TimeUnit.MILLISECONDS) else response
        }
    }

    private suspend fun connected() = server.server().apply {
        val probe = probe(server.url, "", "")
        connect(probe, probe.info.libraries.single())
    }

    private suspend fun manager(
        host: Host = Host(),
        settings: CalibreServer? = null,
        pdf: CalibreBookImporter = library,
        start: Boolean = false,
    ): CalibreDownloadManager {
        val manager = CalibreDownloadManager(
            server = settings ?: connected(),
            transfer = FileTransfer(OkHttpClient(), Dispatchers.IO, { Long.MAX_VALUE }, emptyList()),
            background = host,
            books = library,
            importers = mapOf(Epub to library, Pdf to pdf),
            directory = work,
            scope = server.scope,
            io = Dispatchers.IO,
        )
        host.attach(server.scope, manager)
        if (start) onMain { host.start(null) }
        return manager
    }

    private suspend fun CalibreDownloadManager.await(uuid: String, state: CalibreJobState): CalibreJob = withTimeout(20_000) {
        jobs.map { it[uuid] }.first { it?.state == state }!!
    }

    private suspend fun waitUntil(condition: () -> Boolean) = withTimeout(10_000) { while (!condition()) delay(10) }

    private suspend fun <T> onMain(action: () -> T): T = withContext(server.main) { action() }

    /** Runs the queue as the system's job would. */
    private class Host(private val scheduled: Boolean = false) : CalibreTransferHost {
        private var manager: CalibreDownloadManager? = null
        private var scope: CoroutineScope? = null
        private var job: Job? = null
        private var again = false

        fun attach(scope: CoroutineScope, manager: CalibreDownloadManager) {
            this.scope = scope
            this.manager = manager
        }

        override fun start(estimatedBytes: Long?) {
            again = true
            if (job?.isActive == true) return
            job = scope!!.launch {
                while (again) {
                    again = false
                    manager!!.run { _: TransferNotice -> }
                }
            }
        }

        override suspend fun isScheduled() = scheduled

        suspend fun finish() = job!!.join()

        suspend fun stop() = withContext(scope!!.coroutineContext.minusKey(Job)) { job!!.cancelAndJoin() }
    }

    /** The library in memory, and the importer of both formats. */
    private class FakeLibrary : CalibreBooks, CalibreBookImporter {
        private val state = MutableStateFlow(CalibreLocalIndex())
        val files = mutableMapOf<String, ByteArray>()
        val imports = CopyOnWriteArrayList<CalibreImportRequest>()
        val shelves = mutableSetOf<String>()
        val moved = CopyOnWriteArrayList<Pair<String, String>>()
        @Volatile var free = Long.MAX_VALUE
        @Volatile var failure: Exception? = null
        @Volatile var linkFailure: IOException? = null
        @Volatile var takenDuringImport: CalibreLocalBook? = null
        @Volatile var beforeImport: suspend () -> Unit = {}
        @Volatile var importing = 0
        @Volatile var mostAtOnce = 0

        fun current() = state.value

        fun add(book: CalibreLocalBook) {
            state.value = CalibreLocalIndex(state.value.books.filter { it.folder != book.folder } + book)
        }

        override val changes = state
        override suspend fun index() = state.value
        override fun freeSpace() = free

        override suspend fun saveLink(folder: String, link: CalibreLink) {
            linkFailure?.let { throw it }
            add(state.value.folder(folder)!!.copy(link = link))
        }

        override suspend fun shelf(name: String) = name.also { shelves += it }

        override suspend fun moveToShelf(folders: List<String>, shelf: String) {
            folders.forEach { moved += it to shelf }
        }

        override suspend fun import(request: CalibreImportRequest): CalibreImportOutcome {
            imports += request
            importing += 1
            mostAtOnce = maxOf(mostAtOnce, importing)
            try {
                beforeImport()
                failure?.let { throw it }
                takenDuringImport?.let {
                    takenDuringImport = null
                    add(it)
                    return CalibreImportOutcome.Existing(request.folderName)
                }
                files[request.folderName] = request.file.readBytes()
                request.file.moveAtomicallyTo(File(request.file.parentFile, "imported"))
                add(CalibreLocalBook(request.folderName, "id-${request.folderName}", setOf(request.format)))
                return CalibreImportOutcome.Imported(request.folderName)
            } finally {
                importing -= 1
            }
        }
    }
}
