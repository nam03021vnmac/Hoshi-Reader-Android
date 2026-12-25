package moe.antimony.hoshi.features.audiobookshelf

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import moe.antimony.hoshi.R
import moe.antimony.hoshi.features.audiobookshelf.AbsClient.Companion.expiresSoon
import moe.antimony.hoshi.ui.UiText
import okhttp3.mockwebserver.MockResponse
import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class AbsClientTest {
    @get:Rule internal val server = AbsTestServer()

    @Test
    fun itemListsSendSortFilterAndPageAndReadLeniently(): Unit = runBlocking {
        server.routes["/api/libraries/books/items"] = {
            server.json(
                """{"total":"120","limit":"50","page":"1","results":[
                    {"id":"a","updatedAt":5,"media":{"coverPath":"/c.jpg","ebookFormat":"epub","numAudioFiles":1,
                     "metadata":{"title":"One","authorName":"Who","series":{"id":"s","sequence":"2.5"}}}},
                    {"id":12,"relPath":"folder","media":null}, "broken", {"media":{}}]}""",
            )
        }
        val page = client().items("books", 1, AbsItemSort.AddedAt, true, AbsFilter(AbsFilterGroup.Genres, "日本/文学?", ""))

        assertEquals(120L, page.total)
        assertEquals(4, page.fetched)
        val (one, two) = page.results
        assertEquals(AbsItem("a", "One", "Who", 5, true, false, "epub", 1, "2.5"), one)
        assertEquals(AbsItem("12", "folder", null, 0, false, false, null, 0, null), two)
        val url = server.requests.last().requestUrl!!
        assertEquals("addedAt", url.queryParameter("sort"))
        assertEquals("1", url.queryParameter("desc"))
        assertEquals("1", url.queryParameter("page"))
        assertEquals("50", url.queryParameter("limit"))
        assertEquals("genres.5pel5pysL+aWh+Wtpj8=", url.queryParameter("filter"))
        assertTrue("a + must not read as a space", url.encodedQuery!!.contains("%2B"))
    }

    @Test
    fun filterValuesAndSeriesAreDecoded(): Unit = runBlocking {
        server.routes["/api/libraries/books/filterdata"] = {
            server.json("""{"authors":[{"id":"1","name":"A"},{"name":"no id"}],"genres":["g",3],"publishedDecades":["1990"]}""")
        }
        server.routes["/api/libraries/books/series"] = {
            server.json("""{"total":1,"results":[{"id":"s","name":"Series","books":[{"id":"a","media":{}}]}]}""")
        }
        val client = client()
        val data = client.filterData("books")
        assertEquals(listOf(AbsFilterOption("1", UiText.Literal("A"))), AbsFilterGroup.Authors.options(data))
        assertEquals(listOf("g"), data.genres)
        assertEquals(
            listOf(AbsFilterOption("1990", UiText.Resource(R.string.abs_filter_decade_format, "1990"))),
            AbsFilterGroup.PublishedDecades.options(data),
        )
        assertNull(AbsFilterGroup.Tags.options(null))
        assertEquals("a", client.series("books", 0, AbsSeriesSort.Name, false, null).results.single().books.single().id)
        assertEquals("issues", AbsFilter(AbsFilterGroup.Issues, null, "").queryValue)
        assertEquals("ebooks.ZWJvb2s=", AbsFilter.HasEbook.queryValue)
    }

    @Test
    fun itemDetailsKeepWhatDownloadsNeed(): Unit = runBlocking {
        server.routes["/api/items/a"] = {
            server.json(
                """{"id":"a","libraryId":"books","folderId":"f","relPath":"A/T","mediaType":"book","media":{
                    "metadata":{"title":"T","narratorName":""},"duration":3600.7,
                    "ebookFile":{"ino":"9","ebookFormat":"EPUB","metadata":{"filename":"t.epub","ext":".epub","size":5}},
                    "audioFiles":[{"ino":1,"metadata":{"filename":"T.M4B","ext":".M4B","size":7}},
                                  {"ino":"2","exclude":true,"metadata":{"filename":"x.mp3"}}]},
                    "libraryFiles":[{"ino":"3","fileType":"text","metadata":{"filename":"T.srt","ext":".srt","mtimeMs":4}}]}""",
            )
        }
        val item = client().item("a")
        assertEquals("epub", item.ebookFormat)
        assertEquals(3600L, item.durationSeconds)
        assertNull(item.narrator)
        assertEquals(listOf(AbsFile("1", "T.M4B", "m4b", 7, 0, null, false)), item.audioFiles)
        assertEquals("3", item.srtNamed("T.srt")?.ino)
        assertEquals("1", server.requests.last().requestUrl!!.queryParameter("expanded"))
    }

    @Test
    fun errorsCarryTheServersReasonAndForeignAnswersAreRefused(): Unit = runBlocking {
        val client = client()
        val answers = ArrayDeque(
            listOf(
                MockResponse().setResponseCode(400).setBody("Invalid something"),
                MockResponse().setResponseCode(500).setBody("""{"error":"Broken"}"""),
                MockResponse().setResponseCode(500).setBody("<html>proxy</html>"),
                MockResponse().setBody("not json"),
            ),
        )
        server.routes["/api/items/a"] = { answers.removeFirst() }
        fun failure() = assertThrows(AbsException::class.java) { runBlocking { client.item("a") } }.absMessage()
        assertEquals(UiText.Literal("Invalid something"), failure())
        assertEquals(UiText.Literal("Broken"), failure())
        assertEquals(UiText.Resource(R.string.abs_error_http_format, 500), failure())
        assertEquals(UiText.Resource(R.string.abs_error_invalid_response), failure())
    }

    @Test
    fun aMissingCoverIsNoError(): Unit = runBlocking {
        val client = client()
        assertNull(client.cover("a", 300))
        server.routes["/api/items/a/cover"] = { MockResponse().setBody("jpeg") }
        assertArrayEquals("jpeg".toByteArray(), client.cover("a", 300))
        assertEquals("300", server.requests.last().requestUrl!!.queryParameter("width"))
    }

    @Test
    fun uploadsWriteRawUtf8NamesAndRetryAfterA401(): Unit = runBlocking {
        val client = client()
        server.expireAccess()
        server.routes["/api/upload"] = { server.json("", 200) }

        client.upload(listOf("title" to "題\"名", "author" to "A"), "題\"名.srt", "application/x-subrip", "1\n".toByteArray())

        val (refused, sent) = server.requests.filter { it.path == "/abs/api/upload" }
        assertEquals("Bearer access1", refused.getHeader("Authorization"))
        val type = sent.getHeader("Content-Type")!!
        val boundary = type.removePrefix("multipart/form-data; boundary=")
        assertEquals(
            "--$boundary\r\nContent-Disposition: form-data; name=\"title\"\r\n\r\n題\"名\r\n" +
                "--$boundary\r\nContent-Disposition: form-data; name=\"author\"\r\n\r\nA\r\n" +
                "--$boundary\r\nContent-Disposition: form-data; name=\"0\"; filename=\"題\\\"名.srt\"\r\n" +
                "Content-Type: application/x-subrip\r\n\r\n1\n\r\n--$boundary--\r\n",
            sent.body.readUtf8(),
        )
    }

    @Test
    fun aJwtIsReplacedBeforeItRunsOut() {
        fun jwt(exp: Long) = "h." + Buffer().writeUtf8("""{"exp":$exp}""").readByteString().base64Url().trimEnd('=') + ".s"
        assertTrue(jwt(1_000).expiresSoon(nowMillis = 950_000))
        assertFalse(jwt(1_000).expiresSoon(nowMillis = 900_000))
        assertFalse("opaque".expiresSoon())
        assertFalse("a.%%%.c".expiresSoon())
    }

    @Test
    fun filteredPagesAreFetchedUntilEnoughShowsAndTheServersTotalEndsTheList(): Unit = runBlocking {
        val pages = mutableListOf<Int>()
        val list = AbsPagedList<Int>(server.scope, Int::toString)
        withContext(server.main) {
            list.load(clear = true, keep = { it % 10 == 0 }) { page ->
                pages += page
                AbsPage((page * 50 until minOf(page * 50 + 50, 320)).toList(), 320)
            }
        }
        val first = list.settled()
        assertEquals(listOf(0, 1, 2, 3), pages)
        assertEquals(20, first.items.size)
        withContext(server.main) { list.loadMore() }
        val all = list.settled()
        assertEquals((0 until 320 step 10).toList(), all.items)
        assertFalse(all.hasMore)
    }

    @Test
    fun aFailedPageKeepsTheListAndRetryContinuesThere(): Unit = runBlocking {
        var fail = true
        val list = AbsPagedList<Int>(server.scope, Int::toString)
        withContext(server.main) {
            list.load(clear = true) { page ->
                if (page == 1 && fail) throw AbsException.NotSignedIn()
                AbsPage(List(2) { page * 2 + it }, 4)
            }
        }
        list.settled()
        withContext(server.main) { list.loadMore() }
        assertEquals(listOf(0, 1), list.settled().items)
        assertTrue(list.state.value.error != null)
        fail = false
        withContext(server.main) { list.retry() }
        assertEquals(listOf(0, 1, 2, 3), list.settled().items)
    }

    @Test
    fun aReplacedListIgnoresItsOldAnswer(): Unit = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val list = AbsPagedList<Int>(server.scope, Int::toString)
        withContext(server.main) {
            list.load(clear = true) { gate.await(); AbsPage(listOf(1), 1) }
            list.load(clear = true) { AbsPage(listOf(2), 1) }
        }
        list.settled()
        gate.complete(Unit)
        delay(50)
        assertEquals(listOf(2), list.state.value.items)
    }

    private suspend fun client(): AbsClient = server.auth().also { it.connect(server.url, "tester", "right") }.client()

    private suspend fun <T : Any> AbsPagedList<T>.settled() = withTimeout(5_000) { state.first { !it.loading } }
}
