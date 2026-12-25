package moe.antimony.hoshi.features.pdf.ocr

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Preprocessing and decoding parameters derived from the models' own configuration. */
@Serializable
internal data class OcrParams(
    val model: String = "",
    val det: Detection = Detection(),
    val rec: Recognition = Recognition(),
) {
    // Defaults are PaddleOCR's own. The bundled files set every value.
    @Serializable
    data class Detection(
        val limitSideLen: Int = 1536,
        val channelOrder: String = "BGR",
        val scale: Float = 1f / 255,
        val mean: List<Float> = listOf(0.485f, 0.456f, 0.406f),
        val std: List<Float> = listOf(0.229f, 0.224f, 0.225f),
        val thresh: Float = 0.3f,
        val boxThresh: Float = 0.6f,
        val unclipRatio: Float = 1.6f,
        val maxCandidates: Int = 300,
        val minSize: Int = 3,
    )

    @Serializable
    data class Recognition(
        val imageHeight: Int = 48,
        val minWidth: Int = 320,
        val maxWidth: Int = 3200,
        val channelOrder: String = "BGR",
        val scale: Float = 1f / 255,
        val mean: List<Float> = listOf(0.5f, 0.5f, 0.5f),
        val std: List<Float> = listOf(0.5f, 0.5f, 0.5f),
        val useSpaceChar: Boolean? = null,
        val batchSize: Int = 6,
        /** Caps batch size × padded width, which bounds output memory and spreads lines across workers. */
        val maxBatchWidth: Int = 1280,
        /** Blank input after the widest line. The standard model misses characters without it. */
        val endPadding: Int = 128,
        val minConfidence: Float = 0.5f,
    )

    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        fun parse(text: String): OcrParams = try {
            json.decodeFromString<OcrParams>(text)
        } catch (error: IllegalArgumentException) {
            throw OcrException("Invalid OCR model parameters", error)
        }
    }
}

/** One entry per LF-terminated line. Entries can be whitespace, so nothing is trimmed. */
internal fun parseOcrDictionary(bytes: ByteArray): List<String> {
    val lines = bytes.toString(Charsets.UTF_8).split('\n')
    val entries = if (lines.last().isEmpty()) lines.dropLast(1) else lines
    if (entries.isEmpty()) throw OcrException("OCR dictionary is empty")
    return entries
}
