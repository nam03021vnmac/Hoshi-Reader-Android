package moe.antimony.hoshi.features.pdf.ocr

import android.graphics.Bitmap

/** Recognizes the text of a rendered page. Coordinates are bitmap pixels with a top-left origin. */
internal interface OcrEngine {
    /** Changes whenever the model or pipeline changes, so cached results can be invalidated. */
    val identifier: String

    /**
     * Pages are processed one at a time across all engines. [bitmap] must stay valid until this
     * returns or throws. Cancellation takes effect between model runs.
     */
    suspend fun recognize(bitmap: Bitmap): List<OcrLine>

    /** Frees the loaded models once the current page is done. The next request loads them again. */
    suspend fun release()
}

internal data class OcrRect(val left: Double, val top: Double, val right: Double, val bottom: Double) {
    val width: Double get() = right - left
    val height: Double get() = bottom - top

    fun union(other: OcrRect) = OcrRect(
        minOf(left, other.left), minOf(top, other.top), maxOf(right, other.right), maxOf(bottom, other.bottom),
    )
}

/** One dictionary entry, which can span several UTF-16 units. */
internal data class OcrGlyph(val character: String, val rect: OcrRect)

/** Lines are unordered and include furigana. Spaces appear in [text] but have no glyph. */
internal data class OcrLine(
    val bounds: OcrRect,
    val isVertical: Boolean,
    val text: String,
    val confidence: Float,
    val glyphs: List<OcrGlyph>,
)

internal data class OcrTimings(val loadMillis: Long, val detectionMillis: Long, val recognitionMillis: Long)

internal class OcrResult(val lines: List<OcrLine>, val timings: OcrTimings)

internal class OcrException(message: String, cause: Throwable? = null) : Exception(message, cause)
