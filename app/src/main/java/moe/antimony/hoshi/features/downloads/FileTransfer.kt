package moe.antimony.hoshi.features.downloads

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Duration
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import moe.antimony.hoshi.di.IoDispatcher
import okhttp3.Call
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/** Bytes kept free beyond the file itself, so a download never fills the device. */
internal const val TransferFreeSpaceMargin = 200L * 1024 * 1024

/**
 * One file to fetch. [target] is only created, atomically, once every byte has arrived; until then
 * the data sits beside it in `<target>.part`, described by `<target>.part.json`.
 */
internal class TransferSpec(
    val target: File,
    /** Names the remote file (server, item, file id). A partial file of another source is discarded. */
    val source: String,
    val expectedBytes: Long? = null,
    /** Builds the request, credentials included. Called with the refused request after a 401. */
    val request: suspend (rejected: Request?) -> Request,
)

internal data class TransferProgress(val receivedBytes: Long, val totalBytes: Long?)

internal sealed class TransferException(message: String, cause: Throwable? = null) : IOException(message, cause) {
    class Http(val code: Int, val headers: Headers, val detail: String?) : TransferException("HTTP $code")
    class NotEnoughSpace(val neededBytes: Long) : TransferException("Not enough free space")
    /** The connection failed or was lost, and stayed that way through the retries. */
    class Network(cause: IOException) : TransferException(cause.message ?: "Network error", cause)
    class InvalidResponse(message: String) : TransferException(message)
}

/**
 * Streams files to disk and resumes them with `Range` / `If-Range`. Knows nothing about who asks:
 * callers bring the request, decide where the file belongs and run it inside a [TransferWork].
 *
 * [download] returns or throws only after its last write, so joining a cancelled caller is enough
 * before starting another attempt on the same target. One target must have one caller at a time.
 */
@Singleton
internal class FileTransfer internal constructor(
    client: OkHttpClient,
    private val io: CoroutineDispatcher,
    private val freeSpace: (File) -> Long,
    private val retryDelaysMillis: List<Long>,
) {
    @Inject constructor(@IoDispatcher io: CoroutineDispatcher) : this(
        client = OkHttpClient(),
        io = io,
        freeSpace = File::getUsableSpace,
        retryDelaysMillis = listOf(1_000, 2_000, 5_000, 10_000, 20_000),
    )

    // A redirect could carry the credentials to another origin, so 3xx is an error like any other.
    private val client = client.newBuilder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .callTimeout(0, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    suspend fun download(spec: TransferSpec, onProgress: (TransferProgress) -> Unit = {}): File = withContext(io) {
        spec.target.parentFile?.mkdirs()
        val part = spec.target.partFile()
        checkSpace(spec.target, (spec.expectedBytes ?: 0) - part.length())
        var rejected: Request? = null
        var failures = 0
        while (true) {
            val request = spec.request(rejected)
            val before = part.length()
            try {
                fetch(spec, part, request, onProgress)
                break
            } catch (error: TransferException.Http) {
                // Once per connection: a token can also expire between two resumed connections.
                if (error.code != 401 || rejected != null) throw error
                rejected = request
            } catch (error: TransferException) {
                throw error
            } catch (error: IOException) {
                coroutineContext.ensureActive()
                rejected = null
                failures = if (part.length() > before) 1 else failures + 1
                if (failures > retryDelaysMillis.size) throw TransferException.Network(error)
                delay(retryDelaysMillis[failures - 1])
            }
        }
        // The last point where a cancelled attempt can still be kept from publishing.
        coroutineContext.ensureActive()
        part.moveAtomicallyTo(spec.target)
        spec.target.partInfoFile().delete()
        spec.target
    }

    private suspend fun fetch(
        spec: TransferSpec,
        part: File,
        request: Request,
        onProgress: (TransferProgress) -> Unit,
    ) {
        val infoFile = spec.target.partInfoFile()
        val saved = infoFile.readPartInfo()?.takeIf { it.source == spec.source }
        var offset = if (saved?.validator() != null) part.length() else 0
        if (saved?.total != null && offset == saved.total && offset > 0) return
        if (saved?.total != null && offset > saved.total) offset = 0

        val call = client.newCall(request.newBuilder().apply {
            // Compressed bytes would make offsets and lengths meaningless.
            header("Accept-Encoding", "identity")
            if (offset > 0) {
                header("Range", "bytes=$offset-")
                saved?.ifRange()?.let { header("If-Range", it) }
            }
        }.build())
        try {
            call.executeCancellably { response ->
                when (response.code) {
                    200 -> offset = 0
                    206 -> if (offset == 0L || saved == null || !saved.continuedBy(response, offset)) {
                        discardPartial(spec.target)
                        throw IOException("The server resumed a different file")
                    }
                    416 -> {
                        discardPartial(spec.target)
                        if (offset > 0) throw IOException("The server refused to resume")
                        throw response.httpError()
                    }
                    else -> throw response.httpError()
                }
                val body = response.body ?: throw TransferException.InvalidResponse("Empty response")
                val total = if (offset > 0) saved?.total else body.contentLength().takeIf { it >= 0 }
                if (offset == 0L) {
                    // Old bytes must never be described by the new file's validators.
                    part.delete()
                    infoFile.writeText(partJson.encodeToString(PartInfo.serializer(), PartInfo(
                        source = spec.source,
                        etag = response.header("ETag"),
                        lastModified = response.header("Last-Modified"),
                        date = response.header("Date"),
                        total = total,
                    )))
                }
                if (total != null) checkSpace(spec.target, total - offset)
                val received = write(body.byteStream(), part, offset, total ?: spec.expectedBytes, onProgress)
                if (total != null && received != total) throw IOException("Received $received of $total bytes")
            }
        } catch (error: IOException) {
            coroutineContext.ensureActive()
            throw error
        }
    }

    /** Blocking reads don't notice a cancelled coroutine; closing the connection ends them. */
    private suspend fun Call.executeCancellably(block: suspend (Response) -> Unit) = coroutineScope {
        val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                this@executeCancellably.cancel()
            }
        }
        execute().use { block(it) }
        watcher.cancel()
    }

    private suspend fun write(
        input: java.io.InputStream,
        part: File,
        offset: Long,
        total: Long?,
        onProgress: (TransferProgress) -> Unit,
    ): Long {
        var received = offset
        FileOutputStream(part, offset > 0).use { output ->
            val buffer = ByteArray(64 * 1024)
            onProgress(TransferProgress(received, total))
            while (true) {
                coroutineContext.ensureActive()
                val read = input.read(buffer)
                if (read < 0) break
                output.write(buffer, 0, read)
                received += read
                onProgress(TransferProgress(received, total))
            }
            output.fd.sync()
        }
        return received
    }

    private fun checkSpace(target: File, remaining: Long) {
        val needed = remaining.coerceAtLeast(0)
        val directory = target.absoluteFile.parentFile ?: return
        if (freeSpace(directory) < needed + TransferFreeSpaceMargin) throw TransferException.NotEnoughSpace(needed)
    }

    companion object {
        /** Forgets an unfinished download. Join its attempt first. */
        fun discardPartial(target: File) {
            target.partFile().delete()
            target.partInfoFile().delete()
        }
    }
}

/** Same-volume rename: other readers see the old file or the complete new one. */
internal fun File.moveAtomicallyTo(target: File) {
    Files.move(toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
}

private fun File.partFile() = File(path + ".part")
private fun File.partInfoFile() = File(path + ".part.json")

@Serializable
private data class PartInfo(
    val source: String,
    val etag: String? = null,
    val lastModified: String? = null,
    val date: String? = null,
    val total: Long? = null,
) {
    /** Whatever identifies this version of the file; without it a partial file can't be trusted. */
    fun validator(): String? = etag ?: lastModified

    /** RFC 9110 allows only strong validators in If-Range. */
    fun ifRange(): String? = etag?.takeUnless { it.startsWith("W/") } ?: lastModified?.takeIf {
        val modified = it.httpDate()
        val served = date?.httpDate()
        modified != null && served != null && Duration.between(modified, served) >= Duration.ofSeconds(60)
    }

    /** A 206 must be the same version and start exactly where the partial file ends. */
    fun continuedBy(response: Response, offset: Long): Boolean {
        val range = Regex("bytes (\\d+)-(\\d+)/(\\d+|\\*)").matchEntire(response.header("Content-Range").orEmpty()) ?: return false
        if (range.groupValues[1].toLongOrNull() != offset) return false
        val size = range.groupValues[3].toLongOrNull()
        if (total != null && (size == null || size != total || range.groupValues[2].toLongOrNull() != total - 1)) return false
        val currentEtag = response.header("ETag")
        val currentModified = response.header("Last-Modified")
        return when {
            etag != null && currentEtag != null -> etag == currentEtag
            lastModified != null && currentModified != null -> lastModified == currentModified
            // A server may leave the validators out of a 206 only when If-Range confirmed them.
            else -> ifRange() != null
        }
    }
}

private val partJson = Json { ignoreUnknownKeys = true }

private fun File.readPartInfo(): PartInfo? =
    if (!isFile) null else try {
        partJson.decodeFromString(PartInfo.serializer(), readText())
    } catch (_: IllegalArgumentException) {
        null
    }

private fun String.httpDate(): Instant? = try {
    ZonedDateTime.parse(this, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant()
} catch (_: java.time.format.DateTimeParseException) {
    null
}

private fun Response.httpError(): TransferException.Http {
    val text = try {
        peekBody(1024).string().trim()
    } catch (_: IOException) {
        ""
    }
    return TransferException.Http(code, headers, text.takeIf { it.isNotEmpty() && it.length < 200 && !it.startsWith("<") })
}
