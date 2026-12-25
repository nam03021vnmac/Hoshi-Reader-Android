package moe.antimony.hoshi.features.audiobookshelf

import java.io.IOException
import moe.antimony.hoshi.R
import moe.antimony.hoshi.features.downloads.TransferException
import moe.antimony.hoshi.ui.UiText
import moe.antimony.hoshi.ui.withErrorDetails

/** Failures with a message of their own. None carries a token, header or request body. */
internal sealed class AbsException(val text: UiText, message: String, cause: Throwable? = null) : IOException(message, cause) {
    private constructor(resource: Int, message: String) : this(UiText.Resource(resource), message)

    class InvalidServerUrl : AbsException(R.string.abs_error_invalid_url, "Invalid server URL")
    class InsecureConnection : AbsException(R.string.abs_error_insecure, "Plain HTTP to a public host")
    class NotAudiobookshelf : AbsException(R.string.abs_error_not_abs, "Not an Audiobookshelf server")
    class ServerNotInitialized : AbsException(R.string.abs_error_not_initialized, "Server is not set up")
    class LocalLoginDisabled : AbsException(R.string.abs_error_local_login_disabled, "Local login is disabled")
    class InvalidCredentials : AbsException(R.string.abs_error_credentials, "Invalid credentials")
    class NotSignedIn : AbsException(R.string.abs_error_not_signed_in, "Not signed in")
    class SessionExpired : AbsException(R.string.abs_error_session_expired, "Session expired")
    class InvalidResponse : AbsException(R.string.abs_error_invalid_response, "Invalid response")
    class Redirected : AbsException(R.string.abs_error_redirected, "The server redirected the request")
    class Unreachable(cause: Throwable) :
        AbsException(UiText.Resource(R.string.abs_error_unreachable), "Server unreachable", cause)
    class Http(val code: Int, val detail: String?) : AbsException(
        detail?.let(UiText::Literal) ?: UiText.Resource(R.string.abs_error_http_format, code),
        "HTTP $code",
    )

    /** A rule of the app rather than of the connection. */
    class Rule(val reason: UiText) : AbsException(reason, "Not possible") {
        constructor(resource: Int, vararg args: Any) : this(UiText.Resource(resource, *args))
    }
}

/** What the user reads. Connection failures keep their technical detail. */
internal fun Throwable.absMessage(): UiText = when (this) {
    is AbsException.Unreachable -> text.withErrorDetails(cause ?: this)
    is AbsException -> text
    is TransferException.Network -> UiText.Resource(R.string.abs_error_unreachable).withErrorDetails(cause ?: this)
    is TransferException.NotEnoughSpace ->
        UiText.Resource(R.string.abs_error_no_space_format, (neededBytes / (1024 * 1024)).coerceAtLeast(1))
    is TransferException.Http -> when {
        code == 204 || headers["X-Accel-Redirect"] != null -> UiText.Resource(R.string.abs_error_accel_redirect)
        code in 300..399 -> UiText.Resource(R.string.abs_error_redirected)
        code == 401 -> UiText.Resource(R.string.abs_error_session_expired)
        code == 403 -> UiText.Resource(R.string.abs_error_download_forbidden)
        code == 404 -> UiText.Resource(R.string.abs_error_file_gone)
        else -> detail?.let(UiText::Literal) ?: UiText.Resource(R.string.abs_error_http_format, code)
    }
    else -> UiText.Resource(R.string.abs_error_failed).withErrorDetails(this)
}
