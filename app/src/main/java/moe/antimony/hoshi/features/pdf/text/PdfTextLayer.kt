package moe.antimony.hoshi.features.pdf.text

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.FloatArraySerializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

/**
 * A rectangle in page space: points from the bottom left corner of the page as displayed, after
 * its crop box and /Rotate are applied, with y pointing up.
 */
@Serializable(with = PdfRectSerializer::class)
data class PdfRect(val left: Float, val bottom: Float, val right: Float, val top: Float) {
    val width: Float get() = right - left
    val height: Float get() = top - bottom
    val centerX: Float get() = (left + right) / 2
    val centerY: Float get() = (bottom + top) / 2

    fun union(other: PdfRect) = PdfRect(
        min(left, other.left), min(bottom, other.bottom), max(right, other.right), max(top, other.top),
    )

    fun expanded(by: Float) = PdfRect(left - by, bottom - by, right + by, top + by)

    fun contains(x: Float, y: Float) = x in left..right && y in bottom..top
}

/** `[x, y, width, height]` rounded to 0.1, as in the iOS text layer files. */
internal object PdfRectSerializer : KSerializer<PdfRect> {
    private val delegate = FloatArraySerializer()
    override val descriptor: SerialDescriptor = SerialDescriptor("PdfRect", delegate.descriptor)

    override fun serialize(encoder: Encoder, value: PdfRect) = encoder.encodeSerializableValue(
        delegate,
        floatArrayOf(value.left, value.bottom, value.width, value.height).also { values ->
            values.indices.forEach { values[it] = (values[it] * 10).roundToInt() / 10f }
        },
    )

    override fun deserialize(decoder: Decoder): PdfRect {
        val values = decoder.decodeSerializableValue(delegate)
        require(values.size == 4) { "A rectangle has 4 values, found ${values.size}" }
        return PdfRect(values[0], values[1], values[0] + values[2], values[1] + values[3])
    }
}

@Serializable
enum class PdfTextSource {
    /** Not classified yet. */
    @SerialName("unknown") Unknown,

    /** The page's own text is usable. */
    @SerialName("embedded") Embedded,

    /** Recognized, and cached on disk. */
    @SerialName("ocr") Ocr,

    /** Classified, no text found. */
    @SerialName("empty") Empty,
}

/** One user-perceived character, which can be several UTF-16 units. */
@Serializable
data class PdfGlyph(
    @SerialName("c") val character: String,
    @SerialName("r") val rect: PdfRect,
)

@Serializable
data class PdfTextLine(
    @SerialName("v") val isVertical: Boolean,
    /** Furigana. Left out of scans, sentences and character counts. */
    @SerialName("r") val isRuby: Boolean = false,
    /** Lines of one block are read on from each other, scans and sentences stay inside it. */
    @SerialName("b") val blockIndex: Int = 0,
    @SerialName("g") val glyphs: List<PdfGlyph>,
) {
    val bounds: PdfRect by lazy(LazyThreadSafetyMode.PUBLICATION) {
        if (glyphs.isEmpty()) PdfRect(0f, 0f, 0f, 0f) else glyphs.map(PdfGlyph::rect).reduce(PdfRect::union)
    }

    /** Size across the reading direction. */
    val thickness: Float get() = if (isVertical) bounds.width else bounds.height

    val text: String get() = glyphs.joinToString("") { it.character }
}

@Serializable
data class PdfTextLayer(
    val version: Int = CURRENT_VERSION,
    val pageIndex: Int,
    val source: PdfTextSource,
    /** What produced the lines, cached layers of another engine are stale. */
    val engine: String,
    /** In reading order. */
    val lines: List<PdfTextLine>,
) {
    /** Characters of the text itself, without furigana. */
    val characterCount: Int get() = lines.sumOf { if (it.isRuby) 0 else it.glyphs.size }

    companion object {
        /** Bump it when the format or the layout rules change, cached pages are then rebuilt. */
        const val CURRENT_VERSION = 1

        fun empty(pageIndex: Int) =
            PdfTextLayer(pageIndex = pageIndex, source = PdfTextSource.Empty, engine = "none", lines = emptyList())
    }
}

/** Page rotation and visible box, which map user space (where text is positioned) to page space. */
data class PdfPageGeometry(
    val left: Float,
    val bottom: Float,
    val right: Float,
    val top: Float,
    /** Clockwise quarter turns, 0 to 3. */
    val quarterTurns: Int = 0,
) {
    private val boxWidth get() = right - left
    private val boxHeight get() = top - bottom
    val width: Float get() = if (quarterTurns % 2 == 0) boxWidth else boxHeight
    val height: Float get() = if (quarterTurns % 2 == 0) boxHeight else boxWidth
    val bounds: PdfRect get() = PdfRect(0f, 0f, width, height)

    fun toPage(x: Float, y: Float): Pair<Float, Float> {
        val localX = x - left
        val localY = y - bottom
        return when (quarterTurns.mod(4)) {
            1 -> localY to boxWidth - localX
            2 -> boxWidth - localX to boxHeight - localY
            3 -> boxHeight - localY to localX
            else -> localX to localY
        }
    }
}
