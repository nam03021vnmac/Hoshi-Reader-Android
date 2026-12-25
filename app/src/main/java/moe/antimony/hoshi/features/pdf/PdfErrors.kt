package moe.antimony.hoshi.features.pdf

import moe.antimony.hoshi.R
import moe.antimony.hoshi.features.pdf.engine.PdfOpenException
import moe.antimony.hoshi.ui.UiText
import moe.antimony.hoshi.ui.withErrorDetails

internal val PdfOpenException.text: UiText
    get() = UiText.Resource(when (this) {
        is PdfOpenException.Unreadable -> R.string.pdf_error_unreadable
        is PdfOpenException.PasswordProtected -> R.string.pdf_error_password_protected
        is PdfOpenException.Empty -> R.string.pdf_error_empty
    })

/** Says why a PDF can't be opened in the app language, everything else keeps its diagnostic details. */
internal fun UiText.withBookErrorDetails(error: Throwable): UiText =
    if (error is PdfOpenException) UiText.Joined(listOf(this, error.text)) else withErrorDetails(error)
