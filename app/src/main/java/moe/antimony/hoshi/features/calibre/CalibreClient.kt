package moe.antimony.hoshi.features.calibre

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import moe.antimony.hoshi.network.isPrivateHttpHost
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okio.Buffer

/** Read-only access to one library of a Calibre content server, through `/ajax` and `/get`. */
internal class CalibreClient(
    val baseUrl: HttpUrl,
    private val libraryId: String?,
    credential: CalibreCredential?,
    http: OkHttpClient,
) {
    private val auth = CalibreAuthenticator(baseUrl, credential)
    private val http = http.newBuilder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .addInterceptor(auth)
        .authenticator(auth)
        .build()

    init {
        // Without TLS everyone on the way could read the library, or replace a book.
        if (!baseUrl.isHttps && !baseUrl.host.isPrivateHttpHost()) throw CalibreException.InsecureConnection()
    }

    suspend fun libraryInfo(): CalibreLibraryInfo {
        val text = try {
            get(url("ajax", "library-info"))
        } catch (_: CalibreException.NotFound) {
            throw CalibreException.NotCalibre()
        }.toString(Charsets.UTF_8)
        return try {
            CalibreLibraryInfo.parse(text.calibreObject())
        } catch (_: CalibreException.InvalidResponse) {
            null
        }?.takeIf { it.libraries.isNotEmpty() } ?: throw CalibreException.NotCalibre()
    }

    /** One page of ids. An empty [query] means every book and `num = 0` asks for the total alone. */
    suspend fun search(query: String, sort: String, descending: Boolean, num: Int, offset: Int): CalibreIdPage = try {
        CalibreIdPage.parse(json(url("ajax", "search", library()) {
            addQueryParameter("query", query)
            page(sort, descending, num, offset)
        }))
    } catch (error: CalibreException.Http) {
        // The answer to a query that Calibre can't parse is an empty 500.
        throw if (error.code == 500 && query.isNotEmpty()) CalibreException.SearchFailed() else error
    }

    /** In the order of [ids], without the books that are gone. */
    suspend fun books(ids: List<Int>): List<CalibreBook> = ids.chunked(PageSize).flatMap { page ->
        CalibreBook.parseBatch(
            json(url("ajax", "books", library()) { addQueryParameter("ids", page.joinToString(",")) }),
            page,
        )
    }

    suspend fun book(id: Int): CalibreBook =
        CalibreBook.parse(id, json(url("ajax", "book", id.toString(), library()))) ?: throw CalibreException.InvalidResponse()

    /** Every item of a category by name. Categories are small, so the app can search them itself. */
    suspend fun category(category: CalibreCategory): List<CalibreCategoryItem> = buildList {
        do {
            val page = CalibreCategoryPage.parse(json(url("ajax", "category", category.key, library()) {
                addQueryParameter("num", CategoryPageSize.toString())
                addQueryParameter("offset", size.toString())
                addQueryParameter("sort", "name")
            }))
            addAll(page.items)
        } while (page.items.isNotEmpty() && size < page.total)
    }

    /** A series in reading order, from its category [url] or, when that is unknown, by its name. */
    suspend fun seriesIds(name: String, url: String?, num: Int, offset: Int): CalibreIdPage {
        if (url == null) return search(CalibreQuery.exact("series", name), SeriesOrder, false, num, offset)
        // The server's path already has the prefix of a reverse proxy.
        val resolved = baseUrl.resolve(url)
            ?.takeIf { it.scheme == baseUrl.scheme && it.host == baseUrl.host && it.port == baseUrl.port }
            ?: throw CalibreException.InvalidResponse()
        return CalibreIdPage.parse(json(resolved.newBuilder().page(SeriesOrder, false, num, offset).build()))
    }

    /** JPEG bytes, or null when the book has no cover. */
    suspend fun thumbnail(id: Int): ByteArray? = try {
        get(url("get", "thumb", id.toString(), library()) { addQueryParameter("sz", ThumbnailSize) }).takeIf { it.isNotEmpty() }
    } catch (_: CalibreException.NotFound) {
        null
    }

    /**
     * The request for a file, which the transfer layer sends over its own connection. It can't answer
     * challenges, so a missing or [rejected] login is renewed here first.
     */
    suspend fun downloadRequest(bookId: Int, format: CalibreFormat, rejected: Request?): Request {
        if (auth.hasCredential && (rejected != null || !auth.hasChallenge)) {
            auth.forgetChallenge()
            get(url("ajax", "library-info"))
        }
        return auth.sign(Request.Builder().url(url("get", format.key, bookId.toString(), library())).build())
    }

    private fun library() = libraryId ?: throw CalibreException.NotConnected()

    private fun url(vararg path: String, query: HttpUrl.Builder.() -> Unit = {}): HttpUrl =
        baseUrl.newBuilder().apply { path.forEach(::addPathSegment) }.apply(query).build()

    private fun HttpUrl.Builder.page(sort: String, descending: Boolean, num: Int, offset: Int) = this
        .addQueryParameter("sort", sort)
        .addQueryParameter("sort_order", if (descending) "desc" else "asc")
        .addQueryParameter("num", num.toString())
        .addQueryParameter("offset", offset.toString())

    private suspend fun json(url: HttpUrl) = get(url).toString(Charsets.UTF_8).calibreObject()

    private suspend fun get(url: HttpUrl): ByteArray = suspendCancellableCoroutine { continuation ->
        val call = http.newCall(Request.Builder().url(url).build())
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) =
                continuation.resumeWithException(CalibreException.Unreachable(e))

            override fun onResponse(call: Call, response: Response) {
                val bytes = try {
                    response.use { it.checked() }
                } catch (error: CalibreException) {
                    return continuation.resumeWithException(error)
                } catch (error: IOException) {
                    return continuation.resumeWithException(CalibreException.Unreachable(error))
                }
                continuation.resume(bytes)
            }
        })
    }

    private fun Response.checked(): ByteArray = when (code) {
        in 200..299 -> {
            val source = body?.source()
            if (source?.request(MaxResponseBytes + 1) == true) throw CalibreException.InvalidResponse()
            Buffer().apply { source?.let(::writeAll) }.readByteArray()
        }
        in 300..399 -> throw CalibreException.Redirected()
        401 -> throw when {
            auth.cannotAnswer(this) -> CalibreException.UnsupportedLogin()
            auth.hasCredential -> CalibreException.InvalidCredentials()
            else -> CalibreException.LoginRequired()
        }
        404 -> throw CalibreException.NotFound()
        else -> throw CalibreException.Http(code)
    }

    companion object {
        const val PageSize = 50
        private const val CategoryPageSize = 500
        private const val SeriesOrder = "series_index"
        private const val ThumbnailSize = "400x600"
        private const val MaxResponseBytes = 64L * 1024 * 1024
    }
}
