package moe.antimony.hoshi.features.audiobookshelf

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import moe.antimony.hoshi.R
import moe.antimony.hoshi.network.isPrivateHttpHost
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.ByteString.Companion.decodeBase64
import okio.Buffer

internal object AbsServerUrl {
    /**
     * Adds a missing scheme and strips trailing slashes. Null unless it is an http(s) URL with a host.
     * [requireAllowed] decides whether the app may talk to it.
     */
    fun parse(raw: String): HttpUrl? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        val url = if ("://" in text) {
            text.toHttpUrlOrNull()
        } else {
            "http://$text".toHttpUrlOrNull()?.let { if (it.host.isPrivateHttpHost()) it else "https://$text".toHttpUrlOrNull() }
        } ?: return null
        if (url.query != null || url.fragment != null || url.username.isNotEmpty() || url.password.isNotEmpty()) return null
        return url.newBuilder().build().toString().trimEnd('/').toHttpUrlOrNull()
    }

    fun normalize(raw: String): String? = parse(raw)?.toString()?.trimEnd('/')

    /** Plain HTTP would show the password and tokens to everyone on the way, so only to private hosts. */
    fun requireAllowed(url: HttpUrl) {
        if (!url.isHttps && !url.host.isPrivateHttpHost()) throw AbsException.InsecureConnection()
    }
}

/**
 * One signed-in (or signing-in) connection to an Audiobookshelf server.
 *
 * Both tokens rotate on every refresh. Concurrent 401s share one refresh, which runs in [scope] so
 * that a cancelled caller can't lose the new pair, and [onTokens] stores it before anyone uses it.
 */
internal class AbsClient(
    val baseUrl: HttpUrl,
    tokens: AbsTokens?,
    http: OkHttpClient,
    private val scope: CoroutineScope,
    /** The rotated tokens, or null when the server ended the session. */
    private val onTokens: suspend (AbsClient, AbsTokens?) -> Unit,
) {
    private val http = http.newBuilder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    private val lock = Mutex()
    private var tokens: AbsTokens? = tokens
    private var refresh: Deferred<AbsTokens>? = null

    init {
        AbsServerUrl.requireAllowed(baseUrl)
    }

    // Auth

    suspend fun status(): AbsServerStatus {
        val response = perform(request("status").build())
        if (response.code != 200) throw AbsException.NotAudiobookshelf()
        return try {
            AbsServerStatus.parse(response.text().absObject())
        } catch (_: AbsException.InvalidResponse) {
            null
        } ?: throw AbsException.NotAudiobookshelf()
    }

    suspend fun login(username: String, password: String): Pair<AbsUser, AbsTokens> {
        val body = buildJsonObject {
            put("username", username)
            put("password", password)
        }
        val response = perform(request("login").header("x-return-tokens", "true").post(body.toBody()).build())
        if (response.code == 401) throw AbsException.InvalidCredentials()
        val json = response.checked().text().absObject().obj("user") ?: throw AbsException.InvalidResponse()
        val user = AbsUser.parse(json) ?: throw AbsException.InvalidResponse()
        val fresh = AbsTokens.parse(json) ?: throw AbsException.InvalidResponse()
        lock.withLock { tokens = fresh }
        return user to fresh
    }

    /** Best effort: the device forgets the session either way. */
    suspend fun logout() {
        val old = lock.withLock { tokens.also { tokens = null } } ?: return
        try {
            perform(
                request("logout").header("x-refresh-token", old.refresh).post(EmptyBody).build(),
                timeoutSeconds = 5,
            )
        } catch (_: AbsException) {
        }
    }

    // Library

    suspend fun me(): AbsUser = AbsUser.parse(json(request("api", "me"))) ?: throw AbsException.InvalidResponse()

    suspend fun libraries(): List<AbsLibrary> = json(request("api", "libraries")).objects("libraries", AbsLibrary::parse)

    suspend fun items(
        libraryId: String,
        page: Int,
        sort: AbsItemSort,
        descending: Boolean,
        filter: AbsFilter?,
    ): AbsPage<AbsItem> = AbsPage.parse(
        json(listRequest(libraryId, "items", page, sort.key, descending, filter, "minified" to "1")),
        AbsItem::parse,
    )

    /** The books of one series in reading order. */
    suspend fun seriesItems(libraryId: String, seriesId: String, page: Int): AbsPage<AbsItem> = AbsPage.parse(
        json(
            listRequest(libraryId, "items", page, "sequence", false, AbsFilter(AbsFilterGroup.Series, seriesId, ""), "minified" to "1"),
        ),
        AbsItem::parse,
    )

    suspend fun series(
        libraryId: String,
        page: Int,
        sort: AbsSeriesSort,
        descending: Boolean,
        filter: AbsFilter?,
    ): AbsPage<AbsSeries> = AbsPage.parse(
        json(listRequest(libraryId, "series", page, sort.key, descending, filter)),
        AbsSeries::parse,
    )

    suspend fun filterData(libraryId: String): AbsFilterData =
        AbsFilterData.parse(json(request("api", "libraries", libraryId, "filterdata")))

    suspend fun item(id: String): AbsItemDetail =
        AbsItemDetail.parse(json(request("api", "items", id) { addQueryParameter("expanded", "1") }))
            ?: throw AbsException.InvalidResponse()

    /** Unknown ids are left out; one forbidden item, or an empty list, fails the call with a 403. */
    suspend fun batchItems(ids: List<String>): List<AbsItemDetail> {
        if (ids.isEmpty()) return emptyList()
        val body = buildJsonObject { putJsonArray("libraryItemIds") { ids.forEach { add(it) } } }
        return json(request("api", "items", "batch", "get").post(body.toBody())).objects("libraryItems", AbsItemDetail::parse)
    }

    /** JPEG bytes, or null when the item has no cover. */
    suspend fun cover(itemId: String, width: Int): ByteArray? = try {
        send(
            request("api", "items", itemId, "cover") {
                addQueryParameter("width", width.toString())
                addQueryParameter("format", "jpeg")
            },
        ).bytes.takeIf { it.isNotEmpty() }
    } catch (error: AbsException.Http) {
        if (error.code == 404) null else throw error
    }

    // Files

    /**
     * An authorised download for the transfer layer. Refreshes first when the token is about to
     * expire, or when it is the one [rejected] was just refused with.
     */
    suspend fun downloadRequest(itemId: String, ino: String, rejected: Request?): Request {
        val stale = rejected?.header("Authorization")?.removePrefix("Bearer ")
        val current = lock.withLock { tokens } ?: throw AbsException.NotSignedIn()
        val token = when {
            stale != null -> refreshed(stale)
            current.access.expiresSoon() -> refreshed(current.access)
            else -> current
        }
        return request("api", "items", itemId, "file", ino, "download").authorized(token)
    }

    /** `POST /api/upload` writes into `folder/author/series/title` and overwrites a file of the same name. */
    suspend fun upload(fields: List<Pair<String, String>>, fileName: String, mimeType: String, data: ByteArray) {
        val body = absMultipartBody(fields, fileName, mimeType, data)
        try {
            send(request("api", "upload").post(body), timeoutSeconds = 60)
        } catch (error: AbsException.Http) {
            throw if (error.code == 403) AbsException.Rule(R.string.abs_error_upload_forbidden) else error
        }
    }

    /** False when the account may not scan. */
    suspend fun scan(itemId: String): Boolean = try {
        send(request("api", "items", itemId, "scan").post(EmptyBody), timeoutSeconds = 120)
        true
    } catch (error: AbsException.Http) {
        if (error.code == 403) false else throw error
    }

    // Requests

    private fun request(vararg path: String, query: HttpUrl.Builder.() -> Unit = {}): Request.Builder =
        Request.Builder().url(baseUrl.newBuilder().apply { path.forEach(::addPathSegment) }.apply(query).build())

    private fun listRequest(
        libraryId: String,
        kind: String,
        page: Int,
        sort: String,
        descending: Boolean,
        filter: AbsFilter?,
        vararg extra: Pair<String, String>,
    ): Request.Builder = request("api", "libraries", libraryId, kind) {
        extra.forEach { (name, value) -> addQueryParameter(name, value) }
        // Series have no default order on the server, so the sort is always sent.
        addQueryParameter("sort", sort)
        addQueryParameter("desc", if (descending) "1" else "0")
        addQueryParameter("limit", PageSize.toString())
        addQueryParameter("page", page.toString())
        filter?.let { addQueryParameter("filter", it.queryValue) }
    }

    private suspend fun json(request: Request.Builder): JsonObject = send(request).text().absObject()

    /** A 401 refreshes the tokens and retries once. */
    private suspend fun send(request: Request.Builder, timeoutSeconds: Int? = null): AbsResponse {
        val current = lock.withLock { tokens } ?: throw AbsException.NotSignedIn()
        val response = perform(request.authorized(current), timeoutSeconds)
        if (response.code != 401) return response.checked()
        return perform(request.authorized(refreshed(current.access)), timeoutSeconds).checked()
    }

    /** The tokens that replace [stale]. A caller whose token was already replaced gets the new ones. */
    private suspend fun refreshed(stale: String): AbsTokens {
        val pending = lock.withLock {
            val current = tokens ?: throw AbsException.NotSignedIn()
            if (current.access != stale) return current
            refresh ?: scope.async { performRefresh(current) }.also { refresh = it }
        }
        return pending.await()
    }

    private suspend fun performRefresh(old: AbsTokens): AbsTokens {
        try {
            val response = perform(request("auth", "refresh").header("x-refresh-token", old.refresh).post(EmptyBody).build())
            val expired = response.code == 401
            val fresh = if (expired) null else {
                response.checked().text().absObject().obj("user")?.let(AbsTokens::parse) ?: throw AbsException.InvalidResponse()
            }
            // Signed out while the refresh was on its way: its result belongs to nobody.
            if (lock.withLock { tokens !== old }) throw AbsException.NotSignedIn()
            onTokens(this, fresh)
            lock.withLock {
                if (tokens !== old) throw AbsException.NotSignedIn()
                tokens = fresh
            }
            return fresh ?: throw AbsException.SessionExpired()
        } finally {
            withContext(NonCancellable) { lock.withLock { refresh = null } }
        }
    }

    private suspend fun perform(request: Request, timeoutSeconds: Int? = null): AbsResponse {
        val client = timeoutSeconds?.toLong()?.let {
            http.newBuilder().readTimeout(it, TimeUnit.SECONDS).writeTimeout(it, TimeUnit.SECONDS)
                .callTimeout(if (it < 15) it else 0, TimeUnit.SECONDS).build()
        } ?: http
        return suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) =
                    continuation.resumeWithException(AbsException.Unreachable(e))

                override fun onResponse(call: Call, response: Response) {
                    val result = try {
                        response.use { AbsResponse(it.code, it.readLimited()) }
                    } catch (error: AbsException) {
                        return continuation.resumeWithException(error)
                    } catch (error: IOException) {
                        return continuation.resumeWithException(AbsException.Unreachable(error))
                    }
                    continuation.resume(result)
                }
            })
        }
    }

    private class AbsResponse(val code: Int, val bytes: ByteArray) {
        fun text() = bytes.toString(Charsets.UTF_8)

        fun checked(): AbsResponse {
            if (code in 200..299) return this
            if (code in 300..399) throw AbsException.Redirected()
            val text = text().trim()
            val json = try {
                text.absObject()
            } catch (_: AbsException.InvalidResponse) {
                null
            }
            val detail = json?.text("error") ?: json?.text("message")
                ?: text.takeIf { json == null && it.isNotEmpty() && it.length < 200 && !it.startsWith("<") }
            throw AbsException.Http(code, detail?.takeIf(String::isNotBlank))
        }
    }

    private fun Response.readLimited(): ByteArray {
        val source = body?.source() ?: return ByteArray(0)
        if (source.request(MaxResponseBytes + 1)) throw AbsException.InvalidResponse()
        return Buffer().apply { writeAll(source) }.readByteArray()
    }

    companion object {
        const val PageSize = 50
        private const val MaxResponseBytes = 64L * 1024 * 1024
        private val EmptyBody = ByteArray(0).toRequestBody()

        private fun JsonObject.toBody(): RequestBody = toString().toRequestBody("application/json".toMediaType())
        private fun Request.Builder.authorized(tokens: AbsTokens): Request =
            header("Authorization", "Bearer ${tokens.access}").build()

        /** Less than a minute left on the JWT. A token that can't be read is left to the 401 path. */
        internal fun String.expiresSoon(nowMillis: Long = System.currentTimeMillis()): Boolean {
            val payload = split('.').takeIf { it.size == 3 }?.get(1)?.decodeBase64()?.utf8() ?: return false
            val expiry = try {
                payload.absObject()["exp"]?.jsonPrimitive?.longOrNull
            } catch (_: AbsException.InvalidResponse) {
                null
            } catch (_: IllegalArgumentException) {
                null
            } ?: return false
            return expiry * 1000 - nowMillis < 60_000
        }
    }
}

/**
 * The body as busboy, the server's parser, reads it: parameters are raw UTF-8 with `"` and `\`
 * escaped. OkHttp's own builder would percent-encode quotes.
 */
internal fun absMultipartBody(
    fields: List<Pair<String, String>>,
    fileName: String,
    mimeType: String,
    data: ByteArray,
    boundary: String = "HoshiReaderBoundary-${java.util.UUID.randomUUID()}",
): RequestBody {
    val buffer = Buffer()
    fields.forEach { (name, value) ->
        buffer.writeUtf8("--$boundary\r\nContent-Disposition: form-data; name=\"${name.quoted()}\"\r\n\r\n$value\r\n")
    }
    // The web client names its file parts "0", "1", …
    buffer.writeUtf8("--$boundary\r\nContent-Disposition: form-data; name=\"0\"; filename=\"${fileName.quoted()}\"\r\n")
    buffer.writeUtf8("Content-Type: $mimeType\r\n\r\n").write(data).writeUtf8("\r\n--$boundary--\r\n")
    return buffer.readByteArray().toRequestBody("multipart/form-data; boundary=$boundary".toMediaType())
}

private fun String.quoted(): String = buildString {
    for (char in this@quoted) {
        when {
            char == '"' || char == '\\' -> append('\\').append(char)
            char < ' ' || char == '\u007f' -> append('_')
            else -> append(char)
        }
    }
}
