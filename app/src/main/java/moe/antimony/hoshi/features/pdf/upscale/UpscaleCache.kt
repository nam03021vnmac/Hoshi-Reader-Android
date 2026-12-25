package moe.antimony.hoshi.features.pdf.upscale

import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.security.MessageDigest

/** One upscaled page. [document] has to change whenever the PDF file does. */
internal data class UpscalePageKey(val document: String, val page: Int, val inputLongSide: Int)

/**
 * Upscaled pages under the app's cache directory. The least recently used ones go first once they
 * take more than [maxBytes]. Calls do file work and may come from several threads.
 */
internal class UpscaleCache(
    private val root: File,
    private val modelIdentifier: String,
    private val maxBytes: Long = 512L shl 20,
    private val now: () -> Long = System::currentTimeMillis,
) {
    @Synchronized
    fun find(key: UpscalePageKey): File? = file(key).takeIf(File::isFile)?.also { it.setLastModified(now()) }

    /** Returns null when the page can't be stored, for example because storage is full. */
    @Synchronized
    fun store(key: UpscalePageKey, write: (OutputStream) -> Unit): File? {
        val file = file(key)
        val partial = File(file.path + PARTIAL)
        return try {
            file.parentFile?.mkdirs()
            partial.outputStream().buffered().use(write)
            if (!partial.renameTo(file)) throw IOException("Cannot store ${file.name}")
            file.setLastModified(now())
            trim(keep = file)
            file
        } catch (_: IOException) {
            partial.delete()
            null
        }
    }

    @Synchronized
    fun remove(key: UpscalePageKey) {
        file(key).delete()
    }

    @Synchronized
    fun removeDocument(document: String) {
        directory(document).deleteRecursively()
    }

    @Synchronized
    fun clear() {
        root.deleteRecursively()
    }

    @Synchronized
    fun totalBytes(): Long = files().sumOf(File::length)

    private fun trim(keep: File) {
        val files = files()
        files.filter { it.name.endsWith(PARTIAL) }.forEach(File::delete)
        val pages = files.filterNot { it.name.endsWith(PARTIAL) }.map { Triple(it, it.length(), it.lastModified()) }
        var total = pages.sumOf { it.second }
        for ((file, length) in pages.sortedBy { it.third }) {
            if (total <= maxBytes) break
            if (file != keep && file.delete()) {
                total -= length
                file.parentFile?.delete() // Only succeeds when it's empty.
            }
        }
    }

    private fun files(): List<File> = root.walkTopDown().filter(File::isFile).toList()

    private fun file(key: UpscalePageKey) =
        File(directory(key.document), "%05d-%d-%s".format(java.util.Locale.ROOT, key.page, key.inputLongSide, modelIdentifier))

    private fun directory(document: String): File {
        val digest = MessageDigest.getInstance("SHA-256").digest(document.encodeToByteArray())
        return File(root, digest.take(16).joinToString("") { "%02x".format(java.util.Locale.ROOT, it) })
    }

    private companion object {
        const val PARTIAL = ".partial"
    }
}
