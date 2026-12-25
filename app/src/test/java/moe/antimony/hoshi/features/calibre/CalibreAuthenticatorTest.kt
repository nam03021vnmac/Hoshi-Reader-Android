package moe.antimony.hoshi.features.calibre

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestRule

class CalibreAuthenticatorTest {
    private val server = CalibreTestServer()
    @get:Rule val rule: TestRule = server

    @Test
    fun answersTheExamplesOfRfc7616() {
        val challenge = mapOf<String?, String>(
            "realm" to "http-auth@example.org",
            "qop" to "auth, auth-int",
            "nonce" to "7ypf/xlj9XXwfDPEoM4URrv/xwf94BcCAzFZH4GiTo0v",
            "opaque" to "FQhe/qaU925kfnzjCev0ciny7QMkPqMAFRtzCUYo5tdS",
        )
        fun answer(algorithm: String) = digestFields(
            digestAuthorization(
                challenge + ("algorithm" to algorithm),
                CalibreCredential("Mufasa", "Circle of Life"),
                "GET",
                "/dir/index.html",
                "f2/wE4q74E6zIJEtWaHKaf5wv/H5QzzpXusqGemxURZJ",
                1,
            ),
        )
        assertEquals("8ca523f5e9506fed4657c9700eebdbec", answer("MD5")["response"])
        val sha = answer("SHA-256")
        assertEquals("753927fa0e85d155564e2e272a28d1802ca10daf4496794697cf8db5856cb6c1", sha["response"])
        assertEquals("FQhe/qaU925kfnzjCev0ciny7QMkPqMAFRtzCUYo5tdS", sha["opaque"])
        assertEquals(listOf("SHA-256", "auth", "00000001"), listOf(sha["algorithm"], sha["qop"], sha["nc"]))
    }

    @Test
    fun answersTheExampleOfRfc2617AndServersWithoutQop() {
        val challenge = mapOf<String?, String>(
            "realm" to "testrealm@host.com",
            "nonce" to "dcd98b7102dd2f0e8b11d0f600bfb0c093",
            "opaque" to "5ccc069c403ebaf9f0171e9517f40e41",
        )
        fun answer(challenge: Map<String?, String>) =
            digestFields(digestAuthorization(challenge, CalibreCredential("Mufasa", "Circle Of Life"), "GET", "/dir/index.html", "0a4f113b", 1))
        assertEquals("6629fae49393a05397450978507c4ef1", answer(challenge + ("qop" to "auth,auth-int"))["response"])
        val legacy = answer(challenge)
        assertEquals("670fd8c2df070c60b045671b8b24ff02", legacy["response"])
        assertFalse("nc" in legacy || "qop" in legacy || "cnonce" in legacy || "algorithm" in legacy)
    }

    @Test
    fun quotesNamesAndEncodesThoseOutsideAscii() {
        val challenge = mapOf<String?, String>("realm" to "a \"b\" \\", "nonce" to "n")
        val quoted = digestAuthorization(challenge, CalibreCredential("me\"", "p"), "GET", "/", "c", 1)
        assertTrue(quoted, quoted.startsWith("Digest username=\"me\\\"\", realm=\"a \\\"b\\\" \\\\\""))
        val encoded = digestAuthorization(challenge, CalibreCredential("Jäsøn", "p"), "GET", "/", "c", 1)
        assertTrue(encoded, encoded.startsWith("Digest username*=UTF-8''J%C3%A4s%C3%B8n, "))
    }

    @Test
    fun signsAheadAfterTheFirstChallengeAndCounts(): Unit = runBlocking {
        for (algorithm in listOf("MD5", "SHA-256")) {
            server.requests.clear()
            val login = DigestLogin("me", "pass wörd", algorithm).also { server.login = it }
            val client = server.client(CalibreCredential("me", "pass wörd"))
            client.libraryInfo()
            client.search("tags:\"=ä\"", "title", false, 5, 0)
            client.search("", "title", false, 5, 0)
            assertEquals(4, server.requests.size)
            assertNull(server.requests.first().getHeader("Authorization"))
            assertEquals(listOf("00000001", "00000002", "00000003"), login.counts)
        }
    }

    @Test
    fun renewsAStaleNonceOnce(): Unit = runBlocking {
        val login = DigestLogin("me", "right").also { server.login = it }
        val client = server.client(CalibreCredential("me", "right"))
        client.libraryInfo()
        login.nonce = "nonce2"
        client.libraryInfo()
        assertEquals(4, server.requests.size)
        assertEquals("00000001", login.counts.last())

        // The nonce expires again while the answer is on its way.
        login.nonce = "nonce3"
        var first = true
        server.login = null
        server.routes["/ajax/library-info"] = { request ->
            val refused = login.refuse(request)
            if (first && refused != null) login.nonce = "nonce4"
            first = false
            refused ?: server.json("""{"library_map":{"Lib":"L"}}""")
        }
        client.libraryInfo()
        assertEquals(7, server.requests.size)
    }

    @Test
    fun aWrongPasswordIsTriedOnce(): Unit = runBlocking {
        server.login = DigestLogin("me", "right")
        expect<CalibreException.InvalidCredentials> { server.client(CalibreCredential("me", "wrong")).libraryInfo() }
        assertEquals(2, server.requests.size)
        expect<CalibreException.LoginRequired> { server.client().libraryInfo() }
        assertEquals(3, server.requests.size)
    }

    @Test
    fun parallelRequestsNeverRepeatACount(): Unit = runBlocking {
        val login = DigestLogin("me", "right").also { server.login = it }
        val client = server.client(CalibreCredential("me", "right"))
        client.libraryInfo()
        List(20) { async { client.libraryInfo() } }.awaitAll()
        assertEquals(21, login.counts.toSet().size)
    }

    @Test
    fun basicIsNotAnsweredOverPlainHttp(): Unit = runBlocking {
        server.routes["/ajax/library-info"] = { MockResponse().setResponseCode(401).setHeader("WWW-Authenticate", "Basic realm=\"calibre\"") }
        expect<CalibreException.UnsupportedLogin> { server.client(CalibreCredential("me", "right")).libraryInfo() }
        assertEquals(1, server.requests.size)
        assertNull(server.requests.single().getHeader("Authorization"))
    }

    @Test
    fun choosesTheStrongestChallengeAndBasicOnlyOverHttps() {
        val digest = "Digest realm=\"r\", nonce=\"n\", qop=\"auth\", algorithm="
        val https = authenticator("https://host/")
        assertEquals("SHA-256", digestFields(https.answer("https://host/", "Basic realm=\"r\"", digest + "MD5", digest + "SHA-256")!!)["algorithm"])
        assertEquals("Basic bWU6cMOkc3M=", authenticator("https://host/").answer("https://host/", "Basic realm=\"r\"", digest + "MD5-sess"))
        assertNull(authenticator("http://host/").answer("http://host/", "Basic realm=\"r\"", digest + "MD5-sess"))
        assertNull(authenticator("http://host/").answer("http://host/", "Digest realm=\"r\", nonce=\"n\", qop=\"auth-int\""))
    }

    @Test
    fun neverSignsForAnotherOrigin() {
        val challenge = "Digest realm=\"r\", nonce=\"n\", qop=\"auth\""
        val auth = authenticator("https://host/")
        for (other in listOf("http://host/", "https://host:444/", "https://other/")) {
            assertNull(other, auth.answer(other, challenge))
        }
        assertNotNull(auth.answer("https://host/a", challenge))
        assertNull(auth.sign(Request.Builder().url("https://other/").build()).header("Authorization"))
        assertNotNull(auth.sign(Request.Builder().url("https://host/b").build()).header("Authorization"))
    }

    @Test
    fun aRedirectIsNotFollowed(): Unit = runBlocking {
        server.routes["/ajax/library-info"] = { MockResponse().setResponseCode(302).setHeader("Location", "https://example.org/") }
        expect<CalibreException.Redirected> { server.client(CalibreCredential("me", "right")).libraryInfo() }
    }

    @Test
    fun thePasswordStaysOutOfText() {
        assertFalse(CalibreCredential("me", "secret").toString().contains("secret"))
    }

    private fun authenticator(url: String) = CalibreAuthenticator(url.toHttpUrl(), CalibreCredential("me", "päss")) { "cnonce" }

    private fun CalibreAuthenticator.answer(url: String, vararg challenges: String): String? {
        val response = Response.Builder().request(Request.Builder().url(url).build()).protocol(Protocol.HTTP_1_1).code(401).message("")
        challenges.forEach { response.addHeader("WWW-Authenticate", it) }
        return authenticate(null, response.build())?.header("Authorization")
    }
}

internal inline fun <reified T : Throwable> expect(block: () -> Unit): T {
    try {
        block()
    } catch (error: Throwable) {
        if (error is T) return error
        throw error
    }
    fail("Expected ${T::class.simpleName}")
    error("unreachable")
}
