package moe.antimony.hoshi.features.pdf.importing

import android.content.ContentResolver
import android.net.Uri
import java.io.InputStream
import moe.antimony.hoshi.importing.importDisplayName

private const val SNIFF_LENGTH = 1024

/** The content decides, a name only counts for a file that is neither a PDF nor an EPUB. */
internal fun isPdf(head: ByteArray, name: String): Boolean {
    if (String(head, Charsets.ISO_8859_1).contains("%PDF-")) return true
    val isArchive = head.size >= 4 && head[0] == 'P'.code.toByte() && head[1] == 'K'.code.toByte() &&
        head[2] == 3.toByte() && head[3] == 4.toByte()
    return !isArchive && name.endsWith(".pdf", ignoreCase = true)
}

internal fun InputStream.readPdfHead(): ByteArray {
    val buffer = ByteArray(SNIFF_LENGTH)
    var length = 0
    while (length < buffer.size) {
        val count = read(buffer, length, buffer.size - length)
        if (count < 0) break
        length += count
    }
    return buffer.copyOf(length)
}

internal fun ContentResolver.isPdf(uri: Uri): Boolean {
    val head = requireNotNull(openInputStream(uri)) { "Unable to open the selected book" }.use { it.readPdfHead() }
    return isPdf(head, importDisplayName(uri))
}
