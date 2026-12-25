package moe.antimony.hoshi.features.pdf.upscale

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.OutputStream
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream

/** Writes 8-bit grey PNGs. Android's encoder only stores colour, which takes longer and more space. */
internal object GrayPng {
    private val signature = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 13, 10, 26, 10)

    fun write(pixels: ByteArray, width: Int, height: Int, output: OutputStream) {
        val data = DataOutputStream(output)
        data.write(signature)
        data.chunk("IHDR") {
            writeInt(width)
            writeInt(height)
            write(byteArrayOf(8, 0, 0, 0, 0))
        }
        data.chunk("IDAT") {
            val deflater = Deflater(COMPRESSION)
            try {
                DeflaterOutputStream(this, deflater, 64 * 1024).apply {
                    val row = ByteArray(width + 1)
                    for (y in 0 until height) {
                        // Each byte becomes its difference from the pixel above.
                        row[0] = if (y == 0) 0 else 2
                        val start = y * width
                        if (y == 0) pixels.copyInto(row, 1, start, start + width)
                        else for (x in 0 until width) row[x + 1] = (pixels[start + x] - pixels[start - width + x]).toByte()
                        write(row)
                    }
                    finish()
                }
            } finally {
                deflater.end()
            }
        }
        data.chunk("IEND") {}
        data.flush()
    }

    private fun DataOutputStream.chunk(type: String, write: DataOutputStream.() -> Unit) {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).apply {
            writeBytes(type)
            write()
            flush()
        }
        val content = bytes.toByteArray()
        writeInt(content.size - 4)
        write(content)
        writeInt(CRC32().apply { update(content) }.value.toInt())
    }

    private const val COMPRESSION = 3
}
