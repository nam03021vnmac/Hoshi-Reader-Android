package moe.antimony.hoshi.features.audiobookshelf

import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import moe.antimony.hoshi.di.CacheDir
import moe.antimony.hoshi.di.IoDispatcher
import moe.antimony.hoshi.features.downloads.moveAtomicallyTo

/** Covers in the system-managed cache. The item's `updatedAt` is part of the name, so a new cover is fetched. */
@Singleton
internal class AbsCovers @Inject constructor(
    private val auth: AbsAuthRepository,
    @CacheDir cacheDir: File,
    @param:IoDispatcher private val io: CoroutineDispatcher,
) {
    private val directory = cacheDir.resolve("audiobookshelf-covers")
    private val slots = Semaphore(4)

    /** Null when there is no cover or it can't be loaded now. */
    suspend fun file(itemId: String, updatedAt: Long): File? = withContext(io) {
        val key = MessageDigest.getInstance("SHA-256")
            .digest("${auth.session.value.serverUrl} $itemId".toByteArray())
            .joinToString("", limit = 16, truncated = "") { "%02x".format(it) }
        val file = directory.resolve("$key-$updatedAt.jpg")
        if (file.isFile) return@withContext file
        slots.withPermit {
            if (file.isFile) return@withPermit file
            try {
                val bytes = auth.client().cover(itemId, CoverWidth) ?: return@withPermit null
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

    private companion object {
        const val CoverWidth = 600
    }
}
