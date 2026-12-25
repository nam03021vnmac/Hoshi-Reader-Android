package moe.antimony.hoshi.features.pdf.text

import android.graphics.Bitmap
import moe.antimony.hoshi.features.pdf.ocr.OcrLine

/** Recognizes the text of a page image. */
internal interface PdfTextRecognizer {
    /** Stored as [PdfTextLayer.engine]. Pages cached under another identifier are recognized again. */
    val identifier: String

    /** Lines in pixels of [bitmap] from its top left corner. The caller recycles [bitmap] afterwards. */
    suspend fun recognize(bitmap: Bitmap): List<OcrLine>
}

enum class PdfOcrMode {
    /** Recognize pages without usable text of their own. */
    Auto,

    /** Ignore embedded text. */
    Always,
    Off,
}

/** How pages without usable text are handled. */
internal data class PdfOcrConfiguration(
    val mode: PdfOcrMode,
    /** Null while the selected model isn't installed. */
    val recognizer: PdfTextRecognizer?,
    /** Identifier of the selected model, installed or not. */
    val engineIdentifier: String,
) {
    companion object {
        val Off = PdfOcrConfiguration(PdfOcrMode.Off, recognizer = null, engineIdentifier = "none")
    }
}

/** The page has no usable text and no recognizer is available. */
class PdfRecognizerMissingException : IllegalStateException("The OCR model is not installed")

/** The only place where recognized lines in pixels become text lines in page space. */
internal object OcrTextLayerBuilder {
    /** [scale] is pixels per point, [pageHeight] the displayed height in points. */
    fun layer(lines: List<OcrLine>, scale: Float, pageHeight: Float, pageIndex: Int, engine: String): PdfTextLayer =
        layer(
            lines.map { line ->
                PdfTextLine(line.isVertical, glyphs = line.glyphs.map { glyph ->
                    PdfGlyph(
                        glyph.character,
                        PdfRect(
                            left = (glyph.rect.left / scale).toFloat(), bottom = (pageHeight - glyph.rect.bottom / scale).toFloat(),
                            right = (glyph.rect.right / scale).toFloat(), top = (pageHeight - glyph.rect.top / scale).toFloat(),
                        ),
                    )
                })
            },
            pageIndex, engine,
        )

    fun layer(lines: List<PdfTextLine>, pageIndex: Int, engine: String): PdfTextLayer {
        val ordered = LayoutAnalyzer.analyze(lines)
        return PdfTextLayer(
            pageIndex = pageIndex,
            source = if (ordered.isEmpty()) PdfTextSource.Empty else PdfTextSource.Ocr,
            engine = engine,
            lines = ordered,
        )
    }
}
