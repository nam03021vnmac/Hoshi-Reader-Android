package moe.antimony.hoshi.features.pdf.importing

import android.graphics.Bitmap
import java.io.File
import moe.antimony.hoshi.features.pdf.engine.PdfDocumentFile
import moe.antimony.hoshi.features.pdf.engine.PdfRegion

private const val COVER_LONG_SIDE = 768
private const val COVER_QUALITY = 85

internal fun writePdfCover(document: PdfDocumentFile, pageIndex: Int, region: PdfRegion, file: File): Boolean {
    val bitmap = document.renderImage(pageIndex, COVER_LONG_SIDE, region) ?: return false
    var written = false
    try {
        file.outputStream().use { output ->
            written = bitmap.compress(Bitmap.CompressFormat.JPEG, COVER_QUALITY, output)
            output.fd.sync()
        }
    } finally {
        bitmap.recycle()
        if (!written) file.delete()
    }
    return written
}
