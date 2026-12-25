package moe.antimony.hoshi.features.calibre

import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import moe.antimony.hoshi.di.CacheDir
import moe.antimony.hoshi.di.IoDispatcher
import moe.antimony.hoshi.features.downloads.moveAtomicallyTo

/** Covers in the system-managed cache. The time of the last change is part of the name, so a new cover is fetched. */
@Singleton
internal class CalibreCovers @Inject constructor(
    private val server: CalibreServer,
    @CacheDir cacheDir: File,
    @param:IoDispatcher private val io: CoroutineDispatcher,
) {
    private val directory = cacheDir.resolve("calibre-covers")
    private val slots = Semaphore(4)
    private val firstVolumes = ConcurrentHashMap<Pair<CalibreConnection, String>, CalibreBook>()

    /** Null when there is no cover or it can't be loaded now. */
    suspend fun file(book: CalibreBook): File? = withContext(io) {
        val connection = server.connection() ?: return@withContext null
        val key = hash("${connection.serverUrl} ${connection.library.id} ${book.uuid ?: book.id}")
        val file = directory.resolve("$key-${hash(book.lastModified.orEmpty())}.jpg")
        if (file.isFile) return@withContext file
        slots.withPermit {
            if (file.isFile) return@withPermit file
            try {
                val bytes = server.client().thumbnail(book.id) ?: return@withPermit null
                directory.mkdirs()
                val temporary = directory.resolve("${UUID.randomUUID()}.tmp")
                temporary.writeBytes(bytes)
                directory.listFiles { old -> old.name.startsWith("$key-") }?.forEach(File::delete)
                temporary.moveAtomicallyTo(file)
                file
            } catch (_: IOException) {
                null
            }
        }
    }

    /** A series shows the cover of its first volume. */
    suspend fun file(series: CalibreCategoryItem): File? {
        val connection = server.connection() ?: return null
        val key = connection to series.name
        val book = firstVolumes[key] ?: try {
            val client = server.client()
            val first = client.seriesIds(series.name, series.url, 1, 0).ids
            client.books(first).firstOrNull()?.also { firstVolumes[key] = it }
        } catch (_: IOException) {
            null
        }
        return book?.let { file(it) }
    }

    private fun hash(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("", limit = 16, truncated = "") { "%02x".format(it) }
}
