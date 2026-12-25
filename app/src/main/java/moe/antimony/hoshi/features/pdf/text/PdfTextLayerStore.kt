package moe.antimony.hoshi.features.pdf.text

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/** `pdfinfo.json` and the recognized pages under `textlayer/` in a book folder. Calls block. */
internal class PdfTextLayerStore(private val bookRoot: File) {
    fun loadInfo(): PdfInfo? = read(File(bookRoot, INFO)) { json.decodeFromString<PdfInfo>(it) }?.takeIf { it.isConsistent }

    fun saveInfo(info: PdfInfo) = write(File(bookRoot, INFO), json.encodeToString(info))

    fun loadLayer(pageIndex: Int): PdfTextLayer? {
        val file = layerFile(pageIndex)
        val layer = read(file) { json.decodeFromString<PdfTextLayer>(it) } ?: return null
        if (layer.version == PdfTextLayer.CURRENT_VERSION && layer.pageIndex == pageIndex) return layer
        file.delete()
        return null
    }

    fun saveLayer(layer: PdfTextLayer) = write(layerFile(layer.pageIndex), json.encodeToString(layer))

    fun deleteLayer(pageIndex: Int) {
        layerFile(pageIndex).delete()
    }

    private fun layerFile(pageIndex: Int) = File(bookRoot, "$LAYERS/page-%05d.json".format(java.util.Locale.ROOT, pageIndex))

    private fun <T> read(file: File, decode: (String) -> T): T? = try {
        if (file.isFile) decode(file.readText()) else null
    } catch (_: SerializationException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun write(file: File, content: String) {
        file.parentFile?.mkdirs()
        val temporary = File.createTempFile(file.name, ".tmp", file.parentFile)
        try {
            temporary.writeText(content)
            Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (error: IOException) {
            temporary.delete()
            throw error
        }
    }

    companion object {
        const val INFO = "pdfinfo.json"
        const val LAYERS = "textlayer"
        private val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }
    }
}
