package moe.antimony.hoshi.features.audiobookshelf

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class AbsAuthRepositoryTest {
    @get:Rule internal val server = AbsTestServer()

    @Test
    fun signingInStoresTheRotatingPairEncryptedAndSurvivesARestart(): Unit = runBlocking {
        val saved = AbsTestServer.MemoryPreferences()
        val store = server.store(saved)
        server.auth(store).connect(server.url + "/", "tester", "right")

        val session = server.auth(store).signedIn()
        assertEquals(server.url, session.serverUrl)
        assertEquals("tester", session.username)
        assertTrue(session.isAdmin && session.canDownload && session.canUpload)
        assertEquals("true", server.requests.single { it.path == "/abs/login" }.getHeader("x-return-tokens"))
        val text = saved.data.value.asMap().values.joinToString()
        assertFalse(text.contains("access1") || text.contains("right") || text.contains("legacy"))
    }

    @Test
    fun rejectsWrongPasswordsAndOtherServers() {
        val auth = server.auth()
        assertThrows(AbsException.InvalidCredentials::class.java) { runBlocking { auth.connect(server.url, "tester", "wrong") } }
        server.routes["/status"] = { MockResponse().setBody("<html>hello</html>") }
        assertThrows(AbsException.NotAudiobookshelf::class.java) { runBlocking { auth.connect(server.url, "tester", "right") } }
        server.routes["/status"] = { server.json("""{"serverVersion":"2.38.0","isInit":false}""") }
        assertThrows(AbsException.ServerNotInitialized::class.java) { runBlocking { auth.connect(server.url, "tester", "right") } }
        server.routes["/status"] = { server.json("""{"serverVersion":"2.38.0","isInit":true,"authMethods":["openid"]}""") }
        assertThrows(AbsException.LocalLoginDisabled::class.java) { runBlocking { auth.connect(server.url, "tester", "right") } }
        assertEquals(1, server.count("/login"))
    }

    @Test
    fun concurrent401sShareOneRefresh(): Unit = runBlocking {
        val auth = connected()
        server.expireAccess()
        server.onRefresh = { Thread.sleep(200) }

        val client = auth.client()
        List(8) { async(Dispatchers.IO) { client.me() } }.awaitAll()

        assertEquals(1, server.count("/auth/refresh"))
        assertEquals(AbsSignInState.SignedIn, auth.session.value.state)
    }

    @Test
    fun aLate401ForAnAlreadyReplacedTokenUsesTheNewOne(): Unit = runBlocking {
        val auth = connected()
        val client = auth.client()
        val old = client.downloadRequest("item", "1", null)
        server.expireAccess()
        client.me()

        val again = client.downloadRequest("item", "1", old)

        assertEquals("Bearer access2", again.header("Authorization"))
        assertEquals(1, server.count("/auth/refresh"))
    }

    @Test
    fun aCancelledCallerDoesNotLoseTheNewPair(): Unit = runBlocking {
        val store = server.store()
        val auth = connected(store)
        server.expireAccess()
        val arrived = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        server.onRefresh = {
            arrived.countDown()
            proceed.await(5, TimeUnit.SECONDS)
        }
        val client = auth.client()
        val caller = launch(Dispatchers.IO) { client.me() }
        assertTrue(arrived.await(5, TimeUnit.SECONDS))
        caller.cancelAndJoin()
        proceed.countDown()

        client.me()

        assertEquals(1, server.count("/auth/refresh"))
        assertEquals("access2", store.read().second?.access)
    }

    @Test
    fun aRefusedRefreshEndsTheSessionButKeepsTheServer(): Unit = runBlocking {
        val store = server.store()
        val auth = connected(store)
        server.expireAccess()
        server.refreshStatus = 401

        val client = auth.client()
        assertThrows(AbsException.SessionExpired::class.java) { runBlocking { client.me() } }

        assertEquals(AbsSession(AbsSignInState.Expired, server.url, "tester"), auth.session.value)
        assertThrows(AbsException.SessionExpired::class.java) { runBlocking { auth.client() } }
        assertNull(store.read().second)
        val restarted = server.auth(store)
        assertEquals(AbsSignInState.Expired, withTimeout(5_000) { restarted.session.first { it.state != AbsSignInState.Loading } }.state)
    }

    @Test
    fun aServerErrorDuringTheRefreshKeepsTheSession(): Unit = runBlocking {
        val auth = connected()
        server.expireAccess()
        server.refreshStatus = 502
        val client = auth.client()
        assertThrows(AbsException.Http::class.java) { runBlocking { client.me() } }
        assertTrue(auth.session.value.signedIn)

        server.refreshStatus = 200
        assertEquals("tester", client.me().username)
    }

    @Test
    fun aPairThatCannotBeStoredStillServesThisProcess(): Unit = runBlocking {
        val saved = AbsTestServer.MemoryPreferences()
        val auth = connected(server.store(saved))
        saved.writable = false
        server.expireAccess()
        assertEquals("tester", auth.client().me().username)
        assertTrue(auth.session.value.signedIn)
        assertThrows(AbsException.Rule::class.java) { runBlocking { auth.signOut() } }
        assertTrue(auth.session.value.signedIn)
    }

    @Test
    fun signingOutDuringARefreshDropsItsResult(): Unit = runBlocking {
        val store = server.store()
        val auth = connected(store)
        server.expireAccess()
        val arrived = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        server.onRefresh = {
            arrived.countDown()
            proceed.await(5, TimeUnit.SECONDS)
        }
        val client = auth.client()
        val caller = async(Dispatchers.IO) { runCatching { client.me() } }
        assertTrue(arrived.await(5, TimeUnit.SECONDS))
        auth.signOut()
        proceed.countDown()

        assertTrue(caller.await().exceptionOrNull() is AbsException.NotSignedIn)
        assertEquals(AbsSession(AbsSignInState.SignedOut), auth.session.value)
        assertNull(store.read().second)
        assertEquals("refresh", server.requests.single { it.path == "/abs/logout" }.getHeader("x-refresh-token"))
    }

    @Test
    fun aRedirectNeverCarriesTheToken(): Unit = runBlocking {
        val auth = connected()
        server.routes["/api/libraries"] = { MockResponse().setResponseCode(302).setHeader("Location", server.url + "/elsewhere") }
        val client = auth.client()
        assertThrows(AbsException.Redirected::class.java) { runBlocking { client.libraries() } }
        assertEquals(0, server.count("/elsewhere"))
    }

    private suspend fun connected(store: AbsSessionStore = server.store()) =
        server.auth(store).also { it.connect(server.url, "tester", "right") }

    private suspend fun AbsAuthRepository.signedIn() = withTimeout(5_000) { session.first { it.signedIn } }
}
