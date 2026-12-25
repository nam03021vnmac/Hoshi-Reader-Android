package moe.antimony.hoshi.features.calibre

import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import moe.antimony.hoshi.features.audiobookshelf.AbsTestServer
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.rules.ExternalResource

/**
 * A small Calibre content server under a URL prefix, with a library `Lib` of synthetic [books].
 * [main] stands for the app's main thread.
 */
internal class CalibreTestServer : ExternalResource() {
    val web = MockWebServer()
    val requests = CopyOnWriteArrayList<RecordedRequest>()
    /** By path, before the default answers. */
    val routes = mutableMapOf<String, (RecordedRequest) -> MockResponse>()
    /** Ids to metadata. */
    val books = sortedMapOf<Int, String>()
    /** Refuses requests without this `Authorization`. */
    @Volatile var login: DigestLogin? = null
    private val executor = Executors.newSingleThreadExecutor()
    val main = executor.asCoroutineDispatcher()
    val scope = CoroutineScope(SupervisorJob() + main)
    val url get() = web.url("/calibre").toString()

    override fun before() {
        web.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += request
                login?.refuse(request)?.let { return it }
                val path = request.requestUrl!!.encodedPath.removePrefix("/calibre")
                return routes[path]?.invoke(request) ?: answer(path, request)
            }
        }
        web.start(InetAddress.getByName("127.0.0.1"), 0)
    }

    override fun after() {
        scope.cancel()
        main.close()
        web.shutdown()
    }

    fun client(credential: CalibreCredential? = null) = CalibreClient(web.url("/calibre"), "Lib", credential, OkHttpClient())

    fun server(data: AbsTestServer.MemoryPreferences = AbsTestServer.MemoryPreferences()) =
        CalibreServer(data, ReversingCipher, OkHttpClient(), scope)

    fun count(path: String) = requests.count { it.requestUrl!!.encodedPath == "/calibre$path" }

    fun addBook(id: Int, format: String = "epub", size: Long = 1000, series: String? = null, title: String = "Book $id"): CalibreBook {
        books[id] = """{"title":"$title","authors":["Writer $id"],"uuid":"uuid-$id","formats":["$format"],
            "format_metadata":{"$format":{"size":$size}},"series":${series?.let { "\"$it\"" }},"series_index":$id.0}"""
        return CalibreBook.parse(id, books.getValue(id).calibreObject())!!
    }

    private fun answer(path: String, request: RecordedRequest): MockResponse {
        val url = request.requestUrl!!
        fun page(name: String, all: List<String>): MockResponse {
            val offset = url.queryParameter("offset")!!.toInt()
            val shown = all.drop(offset).take(url.queryParameter("num")!!.toInt())
            return json("""{"total_num":${all.size},"offset":$offset,"num":${shown.size},"$name":[${shown.joinToString(",")}]}""")
        }
        return when (path) {
            "/ajax/library-info" -> json("""{"library_map":{"Lib":"My library"},"default_library":"Lib"}""")
            "/ajax/search/Lib" -> page("book_ids", books.keys.map(Int::toString))
            "/ajax/books/Lib" -> json(url.queryParameter("ids")!!.split(",").joinToString(",", "{", "}") { "\"$it\":${books[it.toInt()]}" })
            else -> MockResponse().setResponseCode(404)
        }
    }

    fun json(body: String, code: Int = 200) = MockResponse().setResponseCode(code).setBody(body)

    object ReversingCipher : CalibrePasswordCipher {
        override fun encrypt(password: String, server: String) = "$server~" + password.reversed()
        override fun decrypt(value: String, server: String) = value.takeIf { it.startsWith("$server~") }?.removePrefix("$server~")?.reversed()
    }
}

/** Checks Digest answers as a server does. A [nonce] is good until it is changed. */
internal class DigestLogin(private val username: String, private val password: String, private val algorithm: String = "MD5") {
    @Volatile var nonce = "nonce1"
    val counts = CopyOnWriteArrayList<String>()

    fun refuse(request: RecordedRequest): MockResponse? {
        val header = request.getHeader("Authorization")
        val sent = header?.let(::digestFields)
        val stale = sent != null && sent["nonce"] != nonce
        if (sent != null && !stale) {
            val expected = digestAuthorization(
                mapOf("realm" to "calibre", "nonce" to nonce, "qop" to "auth", "algorithm" to algorithm),
                CalibreCredential(username, password),
                request.method!!,
                request.path!!,
                sent.getValue("cnonce"),
                sent.getValue("nc").toInt(16),
            )
            if (digestFields(expected)["response"] == sent["response"] && sent["uri"] == request.path) {
                counts += sent.getValue("nc")
                return null
            }
        }
        return MockResponse().setResponseCode(401)
            .setHeader("WWW-Authenticate", "Digest realm=\"calibre\", nonce=\"$nonce\", algorithm=\"$algorithm\", qop=\"auth\", stale=\"$stale\"")
    }
}

internal fun digestFields(header: String): Map<String, String> =
    Regex("([\\w*]+)=(?:\"((?:\\\\.|[^\"])*)\"|([^,]*))").findAll(header.removePrefix("Digest "))
        .associate { it.groupValues[1] to it.groupValues[2].ifEmpty { it.groupValues[3] } }
