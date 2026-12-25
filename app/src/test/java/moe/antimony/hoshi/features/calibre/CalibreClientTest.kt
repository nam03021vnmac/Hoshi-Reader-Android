package moe.antimony.hoshi.features.calibre

import java.time.LocalDate
import java.time.ZoneOffset
import kotlinx.coroutines.runBlocking
import moe.antimony.hoshi.features.audiobookshelf.AbsTestServer
import moe.antimony.hoshi.features.downloads.TransferException
import moe.antimony.hoshi.R
import moe.antimony.hoshi.ui.UiText
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestRule

class CalibreClientTest {
    private val server = CalibreTestServer()
    @get:Rule val rule: TestRule = server

    @Test
    fun readsLibraries(): Unit = runBlocking {
        server.routes["/ajax/library-info"] = { server.json("""{"library_map":{"b":"Zoo","a":"alpha"},"default_library":"b","new":1}""") }
        val info = server.client().libraryInfo()
        assertEquals(listOf(CalibreLibrary("a", "alpha"), CalibreLibrary("b", "Zoo")), info.libraries)
        assertEquals("b", info.defaultLibrary)
    }

    @Test
    fun anotherServerIsNotCalibre(): Unit = runBlocking {
        for (answer in listOf(server.json("<html>"), server.json("""{"library_map":{}}"""), server.json("[]"), server.json("", 404))) {
            server.routes["/ajax/library-info"] = { answer }
            expect<CalibreException.NotCalibre> { server.client().libraryInfo() }
        }
    }

    @Test
    fun readsBooksWithEverythingAndWithNearlyNothing(): Unit = runBlocking {
        server.books[1] = """{"title":"Tale","authors":["A One","B Two"],"uuid":"u1","series":"Saga","series_index":2.5,
            "tags":["Fun"],"languages":["jpn"],"publisher":"House","pubdate":"2020-02-03T00:00:00+00:00",
            "last_modified":"2024-01-01T00:00:00+00:00","formats":["MOBI","EPUB","pdf"],
            "format_metadata":{"epub":{"size":12,"path":"x"},"pdf":{"size":34.0},"mobi":null},"comments":"<p>Hi</p>","rating":null}"""
        server.books[2] = """{"title":"Bare","authors":null,"uuid":null,"series":null,"series_index":null,"tags":null,
            "languages":null,"pubdate":"None","last_modified":null,"formats":null,"format_metadata":null,"comments":null}"""
        server.books[3] = """{"title":null}"""
        server.books[4] = "null"
        server.books[5] = """{"title":"Old","pubdate":"0101-01-01T00:00:00+00:00","series_index":1.0,"formats":["azw3"]}"""
        val books = server.client().books(listOf(5, 1, 9, 2, 3, 4))
        assertEquals(listOf(5, 1, 2), books.map { it.id })
        val (old, full, bare) = books
        assertEquals("A One, B Two", full.author)
        assertEquals("2.5", full.seriesNumber)
        assertEquals(LocalDate.of(2020, 2, 3), calibreDate("2020-02-03T00:00:00+00:00", ZoneOffset.UTC))
        assertEquals(listOf(CalibreFormat.Pdf, CalibreFormat.Epub), full.supported)
        assertEquals(CalibreFormat.Pdf, full.preferred)
        assertEquals(34L, full.size(CalibreFormat.Pdf))
        assertEquals(12L, full.size(CalibreFormat.Epub))
        assertEquals("<p>Hi</p>", full.comments)
        assertEquals(CalibreBook(2, "Bare"), bare)
        assertNull(old.published)
        assertNull(old.preferred)
        assertNull("an index without a series", old.seriesNumber)
        assertEquals("1", full.copy(seriesIndex = 1.0).seriesNumber)
    }

    @Test
    fun asksForBooksInBatches(): Unit = runBlocking {
        (1..120).forEach { server.addBook(it) }
        assertEquals((1..120).toList(), server.client().books((1..120).toList()).map { it.id })
        assertEquals(3, server.count("/ajax/books/Lib"))
        assertEquals(emptyList<CalibreBook>(), server.client().books(emptyList()))
        assertEquals(3, server.count("/ajax/books/Lib"))
    }

    @Test
    fun aQuerySurvivesTheWayToTheServer(): Unit = runBlocking {
        val query = CalibreQuery.combine("""title:"a+b" & c=d #1 100% ä 漢字""", supportedOnly = true, tag = """C:\ "x"""", language = "日本語")
        assertEquals(
            """(title:"a+b" & c=d #1 100% ä 漢字) and (formats:"=PDF" or formats:"=EPUB") and tags:"=C:\\ \"x\"" and languages:"=日本語"""",
            query,
        )
        server.client().search(query, "timestamp", descending = true, num = 50, offset = 100)
        val url = server.requests.single().requestUrl!!
        assertEquals(query, url.queryParameter("query"))
        assertFalse("a plus must not become a space", url.encodedQuery!!.contains('+'))
        assertEquals(listOf("timestamp", "desc", "50", "100"), listOf("sort", "sort_order", "num", "offset").map(url::queryParameter))
        assertEquals("", CalibreQuery.combine("  ", supportedOnly = false))
    }

    @Test
    fun anEmptyServerErrorMeansABadSearch(): Unit = runBlocking {
        server.routes["/ajax/search/Lib"] = { MockResponse().setResponseCode(500) }
        expect<CalibreException.SearchFailed> { server.client().search("\"", "title", false, 1, 0) }
        assertEquals(500, expect<CalibreException.Http> { server.client().search("", "title", false, 1, 0) }.code)
    }

    @Test
    fun readsAWholeCategory(): Unit = runBlocking {
        assertEquals("736572696573", CalibreCategory.Series.key)
        assertEquals("74616773", CalibreCategory.Tags.key)
        assertEquals("6c616e677561676573", CalibreCategory.Languages.key)
        val names = (1..501).map { """{"name":"S$it","count":$it,"url":"/calibre/ajax/books_in/x/$it/Lib"}""" }
        server.routes["/ajax/category/736572696573/Lib"] = { request ->
            val offset = request.requestUrl!!.queryParameter("offset")!!.toInt()
            server.json("""{"total_num":501,"items":[${names.drop(offset).take(500).joinToString(",")}]}""")
        }
        val items = server.client().category(CalibreCategory.Series)
        assertEquals(501, items.size)
        assertEquals(CalibreCategoryItem("S501", 501, "/calibre/ajax/books_in/x/501/Lib"), items.last())
        assertEquals(2, server.requests.size)
    }

    @Test
    fun aSeriesUsesTheServersPathOnlyOnTheSameOrigin(): Unit = runBlocking {
        server.routes["/ajax/books_in/7365/53/Lib"] = { server.json("""{"total_num":2,"book_ids":[7,8]}""") }
        val page = server.client().seriesIds("S", "/calibre/ajax/books_in/7365/53/Lib", 50, 0)
        assertEquals(CalibreIdPage(listOf(7, 8), 2), page)
        assertEquals("series_index", server.requests.single().requestUrl!!.queryParameter("sort"))
        for (foreign in listOf("https://example.org/x", "//example.org/x")) {
            expect<CalibreException.InvalidResponse> { server.client().seriesIds("S", foreign, 50, 0) }
        }
        server.client().seriesIds("""a "b"""", null, 50, 0)
        assertEquals("""series:"=a \"b\""""", server.requests.last().requestUrl!!.queryParameter("query"))
    }

    @Test
    fun coversMayBeMissing(): Unit = runBlocking {
        server.routes["/get/thumb/1/Lib"] = { server.json("jpg") }
        assertArrayEquals("jpg".toByteArray(), server.client().thumbnail(1))
        assertNull(server.client().thumbnail(2))
    }

    @Test
    fun failuresHaveTheirOwnMessages(): Unit = runBlocking {
        expect<CalibreException.NotFound> { server.client().book(1) }
        server.routes["/ajax/book/1/Lib"] = { server.json("""{"title":"  "}""") }
        expect<CalibreException.InvalidResponse> { server.client().book(1) }
        server.routes["/ajax/book/1/Lib"] = { MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST) }
        expect<CalibreException.Unreachable> { server.client().book(1) }
        assertEquals(UiText.Resource(R.string.calibre_error_gone), TransferException.Http(404, okhttp3.Headers.headersOf(), "").calibreMessage())
    }

    @Test
    fun plainHttpStaysOnTheLocalNetwork() {
        expect<CalibreException.InsecureConnection> { CalibreClient("http://example.org/".toHttpUrl(), "L", null, OkHttpClient()) }
        CalibreClient("https://example.org/".toHttpUrl(), "L", null, OkHttpClient())
        CalibreClient("http://192.168.1.2:8080/".toHttpUrl(), "L", null, OkHttpClient())
    }

    @Test
    fun aConnectionIsRememberedWithItsEncryptedPassword(): Unit = runBlocking {
        val login = DigestLogin("me", "right").also { server.login = it }
        val data = AbsTestServer.MemoryPreferences()
        val first = server.server(data)
        val probe = first.probe(" ${server.url}/ ", " me ", "right")
        assertEquals(server.url, probe.serverUrl)
        first.connect(probe, probe.info.libraries.single())
        first.changeBrowser { it.copy(tag = "Fun").picked(CalibreSort.Title) }
        first.setAddToShelf(false)
        first.saveView()
        val stored = data.data.value.asMap().values
        assertFalse(stored.any { it == "right" })

        val second = server.server(data)
        assertEquals(CalibreConnection(server.url, CalibreLibrary("Lib", "My library"), "me"), second.connection())
        assertEquals(CalibreSort.Title to false, second.settings.value.browser.run { sort to descending })
        assertEquals("Fun", second.settings.value.browser.tag)
        assertFalse(second.settings.value.addToShelf)
        second.client().libraryInfo()
        assertTrue(login.counts.isNotEmpty())

        second.disconnect()
        assertNull(second.connection())
        assertNull(second.settings.value.browser.tag)
        assertEquals(CalibreSort.Title, second.settings.value.browser.sort)
        assertFalse(data.data.value.asMap().values.any { it.toString().contains("thgir") || it == "me" })
        expect<CalibreException.NotConnected> { second.client() }
    }

    @Test
    fun theLoginGoesOnlyToItsServer(): Unit = runBlocking {
        server.login = DigestLogin("me", "right")
        val settings = server.server()
        val probe = settings.probe(server.url, "me", "right")
        settings.connect(probe, probe.info.libraries.single())
        settings.client(server.url, "Other").libraryInfo()
        server.requests.clear()
        expect<CalibreException.LoginRequired> { settings.client(server.web.url("/other").toString(), "Lib").libraryInfo() }
        assertEquals(1, server.requests.size)
        assertNull(server.requests.single().getHeader("Authorization"))
    }

    @Test
    fun aBadAddressIsRefusedBeforeAnythingIsSent(): Unit = runBlocking {
        val settings = server.server()
        expect<CalibreException.InvalidServerUrl> { settings.probe("ftp://x", "", "") }
        expect<CalibreException.InvalidServerUrl> { settings.probe("http://me:pw@192.168.1.2", "", "") }
        expect<CalibreException.InsecureConnection> { settings.probe("http://example.org", "", "") }
        Unit
    }
}
