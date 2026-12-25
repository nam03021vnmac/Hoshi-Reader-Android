package moe.antimony.hoshi.features.audiobookshelf

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.rules.ExternalResource

/**
 * A small Audiobookshelf: rotating tokens checked on every request, and whatever [routes] adds.
 * [main] stands for the app's main thread.
 */
internal class AbsTestServer : ExternalResource() {
    val web = MockWebServer()
    val requests = CopyOnWriteArrayList<RecordedRequest>()
    val routes = mutableMapOf<String, (RecordedRequest) -> MockResponse>()
    private val executor = Executors.newSingleThreadExecutor()
    val main = executor.asCoroutineDispatcher()
    val scope = CoroutineScope(SupervisorJob() + main)
    val url get() = web.url("/abs").toString()

    @Volatile var generation = 1
    @Volatile var refreshStatus = 200
    @Volatile var permissions = """{"download":true,"upload":true}"""
    @Volatile var userType = "admin"
    /** Runs while the refresh is on its way. */
    @Volatile var onRefresh: () -> Unit = {}

    override fun before() {
        web.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += request
                return answer(request)
            }
        }
        web.start(InetAddress.getByName("127.0.0.1"), 0)
    }

    override fun after() {
        scope.cancel()
        main.close()
        web.shutdown()
    }

    fun count(path: String) = requests.count { it.requestUrl!!.encodedPath == "/abs$path" }

    fun expireAccess() {
        generation += 1
    }

    fun auth(store: AbsSessionStore = store()) = AbsAuthRepository(store, OkHttpClient(), scope)

    fun store(data: DataStore<Preferences> = MemoryPreferences()) = AbsSessionStore(data, ReversingCipher)

    class MemoryPreferences : DataStore<Preferences> {
        @Volatile var writable = true
        override val data = MutableStateFlow(emptyPreferences())
        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
            if (!writable) throw IOException("disk full")
            return transform(data.value).also { data.value = it }
        }
    }

    fun json(body: String, code: Int = 200) = MockResponse().setResponseCode(code).setBody(body)

    private fun answer(request: RecordedRequest): MockResponse {
        val path = request.requestUrl!!.encodedPath.removePrefix("/abs")
        return when {
            path == "/status" -> routes[path]?.invoke(request)
                ?: json("""{"app":"audiobookshelf","serverVersion":"2.38.0","isInit":true,"authMethods":["local"]}""")
            path == "/login" -> if (request.body.clone().readUtf8().contains("\"password\":\"right\"")) json(user()) else MockResponse().setResponseCode(401)
            path == "/logout" -> json("{}")
            path == "/auth/refresh" -> {
                onRefresh()
                when {
                    refreshStatus != 200 -> MockResponse().setResponseCode(refreshStatus)
                    request.getHeader("x-refresh-token") != "refresh" -> MockResponse().setResponseCode(401)
                    else -> json(user())
                }
            }
            request.getHeader("Authorization") != "Bearer access$generation" -> MockResponse().setResponseCode(401)
            else -> routes[path]?.invoke(request) ?: when (path) {
                "/api/me" -> json(userBody())
                "/api/libraries" -> json("""{"libraries":[{"id":"books","name":"Books","mediaType":"book"},{"id":"pods","name":"Pods","mediaType":"podcast"}]}""")
                else -> MockResponse().setResponseCode(404)
            }
        }
    }

    private fun userBody() = """{"username":"tester","type":"$userType","permissions":$permissions,
        "token":"legacy","accessToken":"access$generation","refreshToken":"refresh"}"""

    private fun user() = """{"user":${userBody()}}"""

    object ReversingCipher : AbsTokenCipher {
        override fun encrypt(value: String) = "~" + value.reversed()
        override fun decrypt(value: String) = value.takeIf { it.startsWith("~") }?.drop(1)?.reversed()
    }
}
