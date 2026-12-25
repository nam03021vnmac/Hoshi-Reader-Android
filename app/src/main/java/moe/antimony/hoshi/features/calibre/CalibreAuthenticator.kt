package moe.antimony.hoshi.features.calibre

import java.security.MessageDigest
import java.security.SecureRandom
import okhttp3.Authenticator
import okhttp3.Challenge
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import okhttp3.Route

internal class CalibreCredential(val username: String, val password: String) {
    override fun toString() = "CalibreCredential"
}

/**
 * The optional login of one server: Digest (RFC 7616, and RFC 2617 servers without a qop) with MD5 or
 * SHA-256, and Basic over HTTPS only. Requests to any other origin are never signed.
 *
 * The last challenge is remembered, so only the first request, and one whose nonce expired, is refused.
 */
internal class CalibreAuthenticator(
    private val server: HttpUrl,
    private val credential: CalibreCredential?,
    private val newCnonce: () -> String = ::randomCnonce,
) : Authenticator, Interceptor {
    private var challenge: Challenge? = null
    private var nonceCount = 0

    val hasCredential: Boolean get() = credential != null
    val hasChallenge: Boolean @Synchronized get() = challenge != null

    override fun intercept(chain: Interceptor.Chain): Response = chain.proceed(sign(chain.request()))

    override fun authenticate(route: Route?, response: Response): Request? {
        if (credential == null || !response.request.url.isServer()) return null
        val offered = supported(response) ?: return null
        val refusals = generateSequence(response) { it.priorResponse }.count()
        val stale = offered.authParams["stale"].equals("true", ignoreCase = true)
        // One answer to a new challenge. Another refusal means a wrong login, unless only the nonce was old.
        if (refusals > (if (stale) 2 else 1)) return null
        synchronized(this) {
            challenge = offered
            nonceCount = 0
        }
        return sign(response.request)
    }

    /** Answers the last known challenge ahead of time. Unchanged when there is none. */
    fun sign(request: Request): Request {
        if (credential == null || !request.url.isServer()) return request
        val value = synchronized(this) {
            val known = challenge ?: return request
            if (known.isBasic()) {
                Credentials.basic(credential.username, credential.password, Charsets.UTF_8)
            } else {
                nonceCount += 1
                digestAuthorization(known.authParams, credential, request.method, request.url.requestTarget(), newCnonce(), nonceCount)
            }
        }
        return request.newBuilder().header("Authorization", value).build()
    }

    @Synchronized
    fun forgetChallenge() {
        challenge = null
    }

    /** True when the server asks for a login only in ways that this app doesn't offer. */
    fun cannotAnswer(response: Response): Boolean = response.challenges().isNotEmpty() && supported(response) == null

    private fun supported(response: Response): Challenge? {
        val challenges = response.challenges()
        val digests = challenges.filter { it.scheme.equals("Digest", ignoreCase = true) && it.isSupportedDigest() }
        return digests.firstOrNull { it.authParams["algorithm"].equals("SHA-256", ignoreCase = true) }
            ?: digests.firstOrNull()
            ?: challenges.firstOrNull { it.isBasic() && response.request.isHttps }
    }

    private fun Challenge.isBasic() = scheme.equals("Basic", ignoreCase = true)

    private fun Challenge.isSupportedDigest(): Boolean =
        authParams["nonce"] != null && authParams["realm"] != null &&
            digestAlgorithm(authParams["algorithm"]) != null &&
            authParams["qop"].let { it == null || it.offersAuth() }

    private fun HttpUrl.isServer() = scheme == server.scheme && host == server.host && port == server.port
}

/** The `Authorization` value for a Digest challenge. */
internal fun digestAuthorization(
    challenge: Map<String?, String>,
    credential: CalibreCredential,
    method: String,
    uri: String,
    cnonce: String,
    count: Int,
): String {
    val digest = MessageDigest.getInstance(checkNotNull(digestAlgorithm(challenge["algorithm"])))
    fun hash(text: String) = digest.digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
    val realm = challenge["realm"].orEmpty()
    val nonce = challenge["nonce"].orEmpty()
    val withQop = challenge["qop"]?.offersAuth() == true
    val nc = "%08x".format(count)
    val secret = hash("${credential.username}:$realm:${credential.password}")
    val target = hash("$method:$uri")
    val response = hash(if (withQop) "$secret:$nonce:$nc:$cnonce:auth:$target" else "$secret:$nonce:$target")
    return buildList {
        // Header values are ASCII; RFC 7616 has its own field for other names.
        if (credential.username.all { it in ' '..'~' }) {
            add("username=${credential.username.quoted()}")
        } else {
            add("username*=UTF-8''${credential.username.percentEncoded()}")
        }
        add("realm=${realm.quoted()}")
        add("nonce=${nonce.quoted()}")
        add("uri=${uri.quoted()}")
        challenge["algorithm"]?.let { add("algorithm=$it") }
        add("response=\"$response\"")
        challenge["opaque"]?.let { add("opaque=${it.quoted()}") }
        if (withQop) {
            add("qop=auth")
            add("nc=$nc")
            add("cnonce=${cnonce.quoted()}")
        }
    }.joinToString(", ", prefix = "Digest ")
}

/** The Java name of a supported algorithm. The `-sess` variants aren't. */
private fun digestAlgorithm(name: String?): String? = when (name?.uppercase()) {
    null, "MD5" -> "MD5"
    "SHA-256" -> "SHA-256"
    else -> null
}

private fun String.offersAuth() = split(',').any { it.trim().equals("auth", ignoreCase = true) }

private fun HttpUrl.requestTarget(): String = encodedPath + encodedQuery?.let { "?$it" }.orEmpty()

private fun String.quoted() = "\"" + replace("\\", "\\\\").replace("\"", "\\\"") + "\""

private fun String.percentEncoded() = toByteArray().joinToString("") { byte ->
    val char = byte.toInt().toChar()
    if (char in 'a'..'z' || char in 'A'..'Z' || char in '0'..'9') char.toString() else "%%%02X".format(byte)
}

private fun randomCnonce(): String =
    ByteArray(16).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) }
