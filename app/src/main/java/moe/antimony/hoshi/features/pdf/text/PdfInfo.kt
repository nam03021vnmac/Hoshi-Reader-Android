package moe.antimony.hoshi.features.pdf.text

import kotlinx.serialization.Serializable

/** Contents of `pdfinfo.json`, shared with iOS. */
@Serializable
data class PdfInfo(
    val pageCount: Int,
    val pageSources: List<PdfTextSource> = List(pageCount) { PdfTextSource.Unknown },
    /** Filled as text layers are built, null until then. */
    val pageCharacterCounts: List<Int?> = List(pageCount) { null },
    val forceOCR: Boolean = false,
    /** Pages recognized on request, they keep that layer even when the embedded text is usable. */
    val ocrPages: Set<Int> = emptySet(),
    /** Recognized with the manga model instead of the selected one. */
    val isManga: Boolean = false,
    val upscaleImages: Boolean = false,
) {
    /** Keeps the book's choices and drops everything recorded per page. */
    fun resetPages(pageCount: Int) = PdfInfo(
        pageCount = pageCount, forceOCR = forceOCR, isManga = isManga, upscaleImages = upscaleImages,
    )

    val isConsistent: Boolean get() = pageSources.size == pageCount && pageCharacterCounts.size == pageCount
}
