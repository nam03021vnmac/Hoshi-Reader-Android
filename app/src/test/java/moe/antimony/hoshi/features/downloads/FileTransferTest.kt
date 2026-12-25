package moe.antimony.hoshi.features.downloads

import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FileTransferTest {
    @get:Rule val folder = TemporaryFolder()
    private val script = Script()
    private val server = MockWebServer().apply { dispatcher = script }
    private val content = ByteArray(300_000) { (it % 251).toByte() }
    private lateinit var target: File
    private val part get() = File(target.path + ".part")
    private val partInfo get() = File(target.path + ".part.json")

    @Before
    fun start() {
        server.start(java.net.InetAddress.getByName("127.0.0.1"), 0)
        target = folder.root.resolve("book.epub")
    }

    @After
    fun stop() = server.shutdown()

    @Test
    fun publishesTheWholeFileAndLeavesNothingBeside(): Unit = runBlocking {
        enqueue(whole())
        val progress = mutableListOf<TransferProgress>()

        assertEquals(target, transfer().download(spec()) { progress += it })

        assertArrayEquals(content, target.readBytes())
        assertEquals(listOf("book.epub"), folder.root.list()!!.toList())
        assertEquals(TransferProgress(content.size.toLong(), content.size.toLong()), progress.last())
        val request = server.takeRequest()
        assertEquals("identity", request.getHeader("Accept-Encoding"))
        assertNull(request.getHeader("Range"))
    }

    @Test
    fun aLostConnectionResumesWithTheStrongEtag(): Unit = runBlocking {
        enqueue(whole("\"v1\"").setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY))

        transfer(retries = 1).download(spec())

        assertArrayEquals(content, target.readBytes())
        server.takeRequest()
        val resumed = server.takeRequest()
        assertTrue(resumed.getHeader("Range")!!.matches(Regex("bytes=[1-9]\\d*-")))
        assertEquals("\"v1\"", resumed.getHeader("If-Range"))
    }

    @Test
    fun aNewProcessContinuesAnInterruptedFile(): Unit = runBlocking {
        partial(100_000, etag = "\"v1\"")
        enqueue(rest(100_000, "\"v1\""))

        transfer().download(spec())

        assertArrayEquals(content, target.readBytes())
        assertEquals("bytes=100000-", server.takeRequest().getHeader("Range"))
    }

    @Test
    fun aWeakEtagIsNotSentButStillGuardsTheAnswer(): Unit = runBlocking {
        partial(100_000, etag = "W/\"v1\"")
        enqueue(rest(100_000, "W/\"v2\""))
        enqueue(whole("W/\"v2\""))

        transfer(retries = 1).download(spec())

        assertNull(server.takeRequest().getHeader("If-Range"))
        assertNull(server.takeRequest().getHeader("Range"))
        assertArrayEquals(content, target.readBytes())
    }

    @Test
    fun anOldEnoughLastModifiedServesAsIfRange(): Unit = runBlocking {
        val modified = "Tue, 01 Dec 2026 10:00:00 GMT"
        partial(100_000, etag = "W/\"v1\"", lastModified = modified, date = "Fri, 25 Dec 2026 10:00:00 GMT")
        enqueue(rest(100_000, "W/\"v1\""))

        transfer().download(spec())

        assertEquals(modified, server.takeRequest().getHeader("If-Range"))
    }

    @Test
    fun aChangedFileStartsOver(): Unit = runBlocking {
        partial(100_000, etag = "\"old\"", bytes = ByteArray(100_000) { 7 })
        enqueue(whole("\"new\""))

        transfer().download(spec())

        assertArrayEquals(content, target.readBytes())
    }

    @Test
    fun aResumeAtAnotherOffsetIsNeverAppended(): Unit = runBlocking {
        partial(100_000, etag = "\"v1\"")
        enqueue(rest(90_000, "\"v1\""))
        enqueue(whole("\"v1\""))

        transfer(retries = 1).download(spec())

        assertArrayEquals(content, target.readBytes())
    }

    @Test
    fun aRefusedRangeStartsOver(): Unit = runBlocking {
        partial(100_000, etag = "\"v1\"")
        enqueue(MockResponse().setResponseCode(416))
        enqueue(whole())

        transfer(retries = 1).download(spec())

        assertArrayEquals(content, target.readBytes())
    }

    @Test
    fun anotherSourceNeverInheritsThePartialFile(): Unit = runBlocking {
        partial(100_000, etag = "\"v1\"", source = "another file")
        enqueue(whole())

        transfer().download(spec())

        assertNull(server.takeRequest().getHeader("Range"))
        assertArrayEquals(content, target.readBytes())
    }

    @Test
    fun aFinishedPartialFileOnlyNeedsPublishing(): Unit = runBlocking {
        partial(content.size, etag = "\"v1\"")

        transfer().download(spec())

        assertEquals(0, server.requestCount)
        assertArrayEquals(content, target.readBytes())
    }

    @Test
    fun aTokenThatExpiresBetweenTwoConnectionsIsReplacedOnce(): Unit = runBlocking {
        enqueue(whole("\"v1\"").setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY))
        enqueue(MockResponse().setResponseCode(401))
        val rejectedTokens = mutableListOf<String?>()

        transfer(retries = 1).download(
            spec { rejected ->
                rejectedTokens += rejected?.header("Authorization")
                request().newBuilder().header("Authorization", if (rejected == null) "old" else "new").build()
            },
        )

        assertEquals(listOf(null, null, "old"), rejectedTokens)
        assertArrayEquals(content, target.readBytes())
        repeat(2) { server.takeRequest() }
        val last = server.takeRequest()
        assertEquals("new", last.getHeader("Authorization"))
        assertTrue(last.getHeader("Range") != null)
    }

    @Test
    fun aSecond401IsAnError() {
        repeat(2) { enqueue(MockResponse().setResponseCode(401)) }
        val error = assertThrows(TransferException.Http::class.java) { runBlocking { transfer().download(spec()) } }
        assertEquals(401, error.code)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun aRedirectIsNeverFollowed() {
        MockWebServer().use { other ->
            other.enqueue(whole())
            enqueue(MockResponse().setResponseCode(302).setHeader("Location", other.url("/stolen")))

            val error = assertThrows(TransferException.Http::class.java) { runBlocking { transfer().download(spec()) } }

            assertEquals(302, error.code)
            assertEquals(0, other.requestCount)
            assertFalse(target.exists())
        }
    }

    @Test
    fun aFullDeviceStopsTheDownloadBeforeTheFirstByte() {
        enqueue(whole())
        val error = assertThrows(TransferException.NotEnoughSpace::class.java) {
            runBlocking { transfer(free = TransferFreeSpaceMargin + content.size - 1).download(spec()) }
        }
        assertEquals(content.size.toLong(), error.neededBytes)
        assertFalse(part.exists() && part.length() > 0)
        assertFalse(target.exists())
    }

    @Test
    fun onlyTheMissingBytesCountAgainstTheFreeSpace(): Unit = runBlocking {
        partial(200_000, etag = "\"v1\"")
        enqueue(rest(200_000, "\"v1\""))

        transfer(free = TransferFreeSpaceMargin + 100_000).download(spec(expected = content.size.toLong()))

        assertTrue(target.exists())
    }

    @Test
    fun retriesEndWithANetworkError() {
        repeat(3) { enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)) }
        assertThrows(TransferException.Network::class.java) { runBlocking { transfer(retries = 1).download(spec()) } }
        assertFalse(target.exists())
    }

    @Test
    fun aCancelledDownloadPublishesNothingAndCanContinue(): Unit = runBlocking {
        enqueue(whole("\"v1\"").throttleBody(64 * 1024, 200, TimeUnit.MILLISECONDS))
        lateinit var download: kotlinx.coroutines.Deferred<File>
        download = async(Dispatchers.Default) {
            transfer().download(spec()) { if (it.receivedBytes >= 64 * 1024) download.cancel() }
        }
        assertThrows(CancellationException::class.java) { runBlocking { download.await() } }
        download.cancelAndJoin()

        assertFalse(target.exists())
        assertTrue(part.length() in 1 until content.size)
        transfer().download(spec())
        assertArrayEquals(content, target.readBytes())
    }

    @Test
    fun cancellingUnblocksAStalledConnection(): Unit = runBlocking {
        enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val download = async(Dispatchers.Default) { transfer().download(spec()) }
        server.takeRequest()
        val started = System.nanoTime()
        download.cancelAndJoin()
        assertTrue(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - started) < 5)
    }

    private fun transfer(free: Long = Long.MAX_VALUE, retries: Int = 0) =
        FileTransfer(OkHttpClient(), Dispatchers.IO, { free }, List(retries) { 1L })

    private fun request() = Request.Builder().url(server.url("/file")).build()

    private fun spec(expected: Long? = null, request: suspend (Request?) -> Request = { request() }) =
        TransferSpec(target, "server item file", expected, request)

    private fun whole(etag: String = "\"v1\"") = MockResponse().setHeader("ETag", etag).setBody(Buffer().write(content))

    private fun rest(offset: Int, etag: String) = MockResponse()
        .setResponseCode(206)
        .setHeader("ETag", etag)
        .setHeader("Content-Range", "bytes $offset-${content.size - 1}/${content.size}")
        .setBody(Buffer().write(content, offset, content.size - offset))

    /** The queued answers first, then an honest server that honours any range. */
    private inner class Script : Dispatcher() {
        val answers = ArrayDeque<MockResponse>()

        override fun dispatch(request: RecordedRequest): MockResponse = synchronized(answers) { answers.removeFirstOrNull() }
            ?: request.getHeader("Range")?.let { rest(it.removePrefix("bytes=").removeSuffix("-").toInt(), "\"v1\"") }
            ?: whole()
    }

    private fun enqueue(response: MockResponse) {
        synchronized(script.answers) { script.answers += response }
    }

    private fun partial(
        size: Int,
        etag: String,
        source: String = "server item file",
        lastModified: String? = null,
        date: String? = null,
        bytes: ByteArray = content.copyOf(size),
    ) {
        part.writeBytes(bytes)
        val dates = listOfNotNull(lastModified?.let { "\"lastModified\":\"$it\"" }, date?.let { "\"date\":\"$it\"" })
        partInfo.writeText(
            (listOf("\"source\":\"$source\"", "\"etag\":\"${etag.replace("\"", "\\\"")}\"", "\"total\":${content.size}") + dates)
                .joinToString(",", "{", "}"),
        )
    }
}
