package moe.antimony.hoshi.features.audiobookshelf

import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import moe.antimony.hoshi.R
import moe.antimony.hoshi.features.audiobookshelf.AbsDownloadManager.Companion.localName
import moe.antimony.hoshi.features.downloads.FileTransfer
import moe.antimony.hoshi.features.downloads.moveAtomicallyTo
import moe.antimony.hoshi.ui.UiText
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TemporaryFolder

class AbsDownloadManagerTest {
    private val folder = TemporaryFolder()
    private val server = AbsTestServer()
    @get:Rule val rules: RuleChain = RuleChain.outerRule(folder).around(server)

    private val library by lazy { FakeBooks(folder.root.resolve("Books").apply { mkdirs() }) }
    private val work by lazy { folder.root.resolve("work") }
    private val epub = byteArrayOf('P'.code.toByte(), 'K'.code.toByte(), 3, 4) + ByteArray(200_000) { 1 }

    @Test
    fun downloadsImportsLinksAndMatches(): Unit = runBlocking {
        serveFiles()
        val manager = manager()
        manager.start(AbsItemAction.Download, item())

        manager.awaitState(AbsJobState.Done)

        val root = library.root.resolve("Title")
        val link = AbsLink.load(root)!!
        assertEquals("item", link.libraryItemId)
        assertEquals(server.url, link.serverURL)
        assertEquals(listOf("1", "2", "3"), listOf(link.ebookIno, link.audioIno, link.srtIno))
        assertEquals("Title.m4b", link.audioFileName)
        assertEquals("audio", root.resolve("Sasayaki/abs_audio.m4b").readText())
        assertEquals("srt", root.resolve("match").readText())
        assertEquals(listOf("jobs.json"), work.list()!!.toList())
    }

    @Test
    fun aBookThatAlreadyHasAudioAndAMatchKeepsBothUnlessTheUserAgrees(): Unit = runBlocking {
        serveFiles()
        library.addBook("Title", audio = true, match = true)
        val manager = manager()
        manager.start(AbsItemAction.Download, item())
        manager.awaitState(AbsJobState.ConfirmReplace)
        val root = library.root.resolve("Title")
        assertEquals("own", root.resolve("Sasayaki/audio.m4b").readText())
        assertEquals("own", root.resolve("match").readText())
        assertEquals(0, server.count("/api/items/item/file/2/download"))

        withContext(server.main) { manager.resolveReplace("item", true) }
        manager.awaitState(AbsJobState.Done)
        assertEquals("srt", root.resolve("match").readText())
        assertEquals("3", AbsLink.load(root)!!.srtIno)
    }

    @Test
    fun keepingTheMatchEndsTheJob(): Unit = runBlocking {
        serveFiles()
        library.addBook("Title", audio = true, match = true)
        val manager = manager()
        manager.start(AbsItemAction.Download, item())
        manager.awaitState(AbsJobState.ConfirmReplace)
        withContext(server.main) { manager.resolveReplace("item", false) }
        manager.awaitState(AbsJobState.Done)
        assertEquals("own", library.root.resolve("Title/match").readText())
        assertNull(AbsLink.load(library.root.resolve("Title"))!!.srtIno)
    }

    @Test
    fun getMissingFetchesOnlyWhatTheBookLacks(): Unit = runBlocking {
        serveFiles()
        val root = library.addBook("Kept", audio = false, match = true)
        AbsLink(server.url, "books", "f", "item", "A/T", ebookIno = "1").save(root)
        val manager = manager()

        manager.start(AbsItemAction.GetMissing, item())
        manager.awaitState(AbsJobState.Done)

        assertEquals("audio", root.resolve("Sasayaki/abs_audio.m4b").readText())
        assertEquals("own", root.resolve("match").readText())
        assertEquals(1, server.requests.count { it.path!!.endsWith("/download") })

        manager.start(AbsItemAction.GetMissing, item())
        val notice = withTimeout(5_000) { manager.notices.first { it.isNotEmpty() } }
        assertEquals(UiText.Resource(R.string.abs_nothing_missing), notice["item"])
    }

    @Test
    fun cancellingStopsTheTransferAndPublishesNothing(): Unit = runBlocking {
        serveFiles()
        server.routes["/api/items/item/file/2/download"] =
            { MockResponse().setBody("a".repeat(100_000)).throttleBody(1_000, 100, TimeUnit.MILLISECONDS) }
        val manager = manager()
        manager.start(AbsItemAction.Download, item())
        withTimeout(10_000) { manager.jobs.first { it["item"]?.step == AbsStep.Audio && it.getValue("item").received > 0 } }

        withContext(server.main) { manager.cancel("item") }
        withTimeout(5_000) { while (work.listFiles()!!.any(File::isDirectory)) kotlinx.coroutines.delay(10) }

        assertTrue(manager.jobs.value.isEmpty())
        assertEquals(listOf("jobs.json"), work.list()!!.toList())
        // The book that already arrived stays, without the audio.
        assertTrue(library.root.resolve("Title/abs.json").exists())
        assertFalse(library.root.resolve("Title/Sasayaki/abs_audio.m4b").exists())
    }

    @Test
    fun aStoppedRunContinuesInANewProcessFromTheSamePlace(): Unit = runBlocking {
        serveFiles()
        val audio = Buffer().writeUtf8("0123456789".repeat(20_000))
        server.routes["/api/items/item/file/2/download"] = { request ->
            val offset = request.getHeader("Range")?.removePrefix("bytes=")?.removeSuffix("-")?.toLong() ?: 0
            val body = audio.clone().apply { skip(offset) }
            MockResponse().setHeader("ETag", "\"v\"").setBody(body).apply {
                if (offset > 0) {
                    setResponseCode(206).setHeader("Content-Range", "bytes $offset-${audio.size - 1}/${audio.size}")
                } else {
                    throttleBody(20_000, 100, TimeUnit.MILLISECONDS)
                }
            }
        }
        val host = Host()
        val first = manager(host)
        first.start(AbsItemAction.Download, item(audioSize = audio.size))
        withTimeout(10_000) { first.jobs.first { it["item"]?.step == AbsStep.Audio && it.getValue("item").received > 0 } }
        host.stop()

        val second = manager(Host(scheduled = true))
        withTimeout(5_000) { second.jobs.first { it.isNotEmpty() } }
        assertTrue(second.jobs.value.getValue("item").runnable)
        val runner = server.scope.launch { second.run {} }
        second.awaitState(AbsJobState.Done)
        runner.join()

        assertEquals(audio.size, library.root.resolve("Title/Sasayaki/abs_audio.m4b").length())
        assertEquals(1, server.count("/api/items/item/file/1/download"))
        assertTrue(server.requests.any { it.getHeader("Range") != null && it.getHeader("If-Range") == "\"v\"" })
    }

    @Test
    fun aJobNobodyWillRunAnyMoreAsksForARetry(): Unit = runBlocking {
        serveFiles()
        val never = Host(runs = false)
        val first = manager(never)
        first.start(AbsItemAction.Download, item())
        withTimeout(5_000) { while (!never.started) kotlinx.coroutines.delay(10) }

        val second = manager()
        val job = withTimeout(5_000) { second.jobs.first { it.isNotEmpty() } }.getValue("item")
        assertEquals(AbsJobState.Failed, job.state)
        assertEquals(UiText.Resource(R.string.abs_error_interrupted), job.error)
        withContext(server.main) { second.retry("item") }
        second.awaitState(AbsJobState.Done)
    }

    @Test
    fun aTokenThatExpiresBeforeTheAudioIsRefreshed(): Unit = runBlocking {
        serveFiles()
        val epubRoute = server.routes.getValue("/api/items/item/file/1/download")
        server.routes["/api/items/item/file/1/download"] = { request -> epubRoute(request).also { server.expireAccess() } }
        val manager = manager()
        manager.start(AbsItemAction.Download, item())
        manager.awaitState(AbsJobState.Done)
        assertEquals(1, server.count("/auth/refresh"))
    }

    @Test
    fun aFileThatIsNoEpubFailsAndIsFetchedAgain(): Unit = runBlocking {
        serveFiles()
        val epubRoute = server.routes.getValue("/api/items/item/file/1/download")
        server.routes["/api/items/item/file/1/download"] = { MockResponse().setBody("<html>") }
        val manager = manager()
        manager.start(AbsItemAction.Download, item())
        assertEquals(UiText.Resource(R.string.abs_error_not_epub), manager.awaitState(AbsJobState.Failed).error)
        assertTrue(library.root.list()!!.isEmpty())

        server.routes["/api/items/item/file/1/download"] = epubRoute
        withContext(server.main) { manager.retry("item") }
        manager.awaitState(AbsJobState.Done)
    }

    @Test
    fun aBookOfAnotherItemIsNotRelinked(): Unit = runBlocking {
        serveFiles()
        val root = library.addBook("Title", audio = false, match = false)
        AbsLink(server.url, "books", "f", "other", "A/T").save(root)
        val manager = manager()
        manager.start(AbsItemAction.Download, item())
        assertEquals(UiText.Resource(R.string.abs_error_linked_elsewhere), manager.awaitState(AbsJobState.Failed).error)
        assertEquals("other", AbsLink.load(root)!!.libraryItemId)
    }

    @Test
    fun serverNamesBecomeSafeFileNames() {
        assertEquals("passwd.epub", AbsJobFile("1", "../../etc/passwd.epub", "epub").localName())
        assertEquals("a_b.epub", AbsJobFile("1", "..\\a:b.epub", "epub").localName())
        assertEquals("file.epub", AbsJobFile("1", "...", "ep/ub").localName())
        assertTrue(AbsJobFile("1", "題".repeat(200) + ".epub", "epub").localName().toByteArray().size <= 205)
    }

    @Test
    fun progressCountsAllFilesBySize() {
        val job = AbsDownloadJob(
            "id", "item", "T", AbsLink("s", "l", "f", "item", "p"),
            ebook = AbsJobFile("1", "a", "epub", 100), audio = AbsJobFile("2", "b", "m4b", 300),
            finished = setOf(AbsStep.Ebook), state = AbsJobState.Downloading, received = 150, total = 300,
        )
        assertEquals(0.625f, job.progress, 0.001f)
        assertNotEquals(AbsStep.Srt, job.step)
    }

    private fun serveFiles() {
        fun file(ino: String, bytes: ByteArray) {
            server.routes["/api/items/item/file/$ino/download"] =
                { MockResponse().setHeader("ETag", "W/\"$ino\"").setBody(Buffer().write(bytes)) }
        }
        file("1", epub)
        file("2", "audio".toByteArray())
        file("3", "srt".toByteArray())
    }

    private fun item(audioSize: Long = 5) = AbsItemDetail(
        "item", "books", "f", "A/T", false, false, "book", 0, "Title", null, null, null, null, false, null,
        ebook = AbsFile("1", "Title.epub", "epub", epub.size.toLong(), 0, "ebook", false),
        ebookFormat = "epub",
        audioFiles = listOf(AbsFile("2", "Title.m4b", "m4b", audioSize, 0, "audio", false)),
        libraryFiles = listOf(AbsFile("3", "Title.srt", "srt", 3, 0, "text", false)),
    )

    private val sessions by lazy { server.store() }

    private suspend fun manager(host: Host = Host()): AbsDownloadManager {
        val auth = server.auth(sessions)
        if (sessions.read().second == null) auth.connect(server.url, "tester", "right")
        withTimeout(5_000) { auth.session.first { it.signedIn } }
        return AbsDownloadManager(
            auth, FileTransfer(OkHttpClient(), Dispatchers.IO, { Long.MAX_VALUE }, emptyList()),
            host, library, work, server.scope, Dispatchers.IO,
        ).also { host.manager = it }
    }

    private suspend fun AbsDownloadManager.awaitState(state: AbsJobState): AbsDownloadJob = withTimeout(15_000) {
        jobs.first { all ->
            all["item"]?.let {
                check(state == AbsJobState.Failed || it.state != AbsJobState.Failed) { "Failed: ${it.error}" }
                it.state == state
            } == true
        }.getValue("item")
    }

    /** Runs the manager like BackgroundTransfers: one run at a time, asked again when work arrives. */
    private inner class Host(private val scheduled: Boolean = false, private val runs: Boolean = true) : AbsTransferHost {
        lateinit var manager: AbsDownloadManager
        @Volatile var started = false
        private var job: Job? = null
        private var again = false

        override fun start(estimatedBytes: Long?) {
            started = true
            if (!runs) return
            again = true
            if (job?.isActive == true) return
            job = server.scope.launch {
                while (again) {
                    again = false
                    manager.run {}
                }
            }
        }

        override suspend fun isScheduled() = scheduled

        suspend fun stop() = withContext(server.main) { job!!.cancelAndJoin() }
    }

    private class FakeBooks(val root: File) : AbsBooks {
        fun addBook(name: String, audio: Boolean, match: Boolean): File {
            val book = root.resolve(name)
            book.resolve("Sasayaki").mkdirs()
            if (audio) book.resolve("Sasayaki/audio.m4b").writeText("own")
            if (match) book.resolve("match").writeText("own")
            return book
        }

        override suspend fun index() = AbsLink.index(root)
        override fun root(folder: String) = root.resolve(folder)
        override suspend fun local(root: File) = AbsLocalBook(
            root, root.name, root.name,
            hasEbook = true,
            hasAudio = root.resolve("Sasayaki").list().orEmpty().isNotEmpty(),
            hasMatch = root.resolve("match").exists(),
        )
        override suspend fun importEpub(epub: File) = root.resolve(epub.nameWithoutExtension).apply { mkdirs() }
        override suspend fun saveLink(root: File, link: AbsLink) = link.save(root)
        override suspend fun installAudio(root: File, audio: File, extension: String): Boolean {
            if (local(root).hasAudio) return false
            root.resolve("Sasayaki").mkdirs()
            audio.moveAtomicallyTo(root.resolve("Sasayaki").resolve(AbsLink.audioName(extension)))
            return true
        }
        override suspend fun match(root: File, srt: File) {
            srt.copyTo(root.resolve("match"), overwrite = true)
        }
    }
}
