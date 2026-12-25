package moe.antimony.hoshi.features.pdf.ocr

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import androidx.annotation.MainThread
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import moe.antimony.hoshi.R
import moe.antimony.hoshi.di.ApplicationScope
import moe.antimony.hoshi.di.IoDispatcher
import moe.antimony.hoshi.features.sasayaki.transcription.HttpSasayakiModelTransport
import moe.antimony.hoshi.features.sasayaki.transcription.SasayakiModelFile
import moe.antimony.hoshi.features.sasayaki.transcription.SasayakiModelStore
import moe.antimony.hoshi.features.sasayaki.transcription.SasayakiModelTransport
import moe.antimony.hoshi.ui.UiText
import moe.antimony.hoshi.ui.withErrorDetails

internal sealed interface OcrModelState {
    data object Checking : OcrModelState

    /** [downloadBytes] leaves out files another pack already installed. */
    data class NotInstalled(val downloadBytes: Long) : OcrModelState
    data class Downloading(val progress: Float) : OcrModelState
    data object Installed : OcrModelState
    data class Failed(val message: UiText, val downloadBytes: Long) : OcrModelState
}

/**
 * Downloads, verifies and deletes OCR model packs, and hands out the engine of an installed one.
 * Packs share one directory, so the common detector is downloaded once.
 */
@Singleton
internal class OcrModelStore internal constructor(
    private val directory: File,
    private val transport: SasayakiModelTransport,
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher,
    private val packFiles: (OcrModelPack) -> OcrPackFiles,
    private val createEngine: (OcrModelPack, detector: File, recognizer: File) -> OcrEngine,
) {
    @Inject
    constructor(
        @ApplicationContext context: Context,
        @ApplicationScope scope: CoroutineScope,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
    ) : this(
        directory = File(context.noBackupFilesDir, "OcrModels"),
        transport = HttpSasayakiModelTransport(),
        scope = scope,
        ioDispatcher = ioDispatcher,
        packFiles = OcrModelManifest::files,
        createEngine = { pack, detector, recognizer ->
            PaddleOcrEngine(pack.engineIdentifier, ocrModelSource(context, pack, detector, recognizer), ocrThreadCount(context))
        },
    ) {
        context.registerComponentCallbacks(object : ComponentCallbacks2 {
            // Android 14 and later only report the levels after the app leaves the screen.
            override fun onTrimMemory(level: Int) {
                @Suppress("DEPRECATION")
                if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) releaseEngine()
            }

            @Deprecated("Deprecated in Java")
            override fun onLowMemory() = releaseEngine()

            override fun onConfigurationChanged(newConfig: Configuration) = Unit
        })
    }

    private class ActiveEngine(val pack: OcrModelPack, val engine: OcrEngine)

    private val mutableStates = MutableStateFlow(OcrModelPack.entries.associateWith<OcrModelPack, OcrModelState> { OcrModelState.Checking })
    val states: StateFlow<Map<OcrModelPack, OcrModelState>> = mutableStates.asStateFlow()

    // Only used on the main thread.
    private val downloads = mutableMapOf<OcrModelPack, Job>()

    /** Held while files are installed or a shared file is deleted. */
    private val fileMutex = Mutex()
    private val engineMutex = Mutex()
    private var active: ActiveEngine? = null

    init {
        scope.launch { refresh() }
    }

    fun totalBytes(pack: OcrModelPack): Long = packFiles(pack).bytes

    @MainThread
    fun download(pack: OcrModelPack) {
        if (downloads[pack]?.isActive == true) return
        setState(pack, OcrModelState.Downloading(0f))
        downloads[pack] = scope.launch {
            val failure = try {
                fileMutex.withLock {
                    SasayakiModelStore(directory, transport, ioDispatcher, packFiles(pack).all).ensure(
                        onDownloadRequired = {},
                        onProgress = { progress -> reportProgress(pack, progress.toFloat()) },
                    )
                }
                null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                UiText.Resource(R.string.ocr_model_download_failed).withErrorDetails(error)
            }
            downloads -= pack
            refresh()
            if (failure != null) setState(pack, OcrModelState.Failed(failure, missingBytes(pack)))
        }
    }

    /** Keeps the verified part of the download for the next attempt. */
    @MainThread
    fun cancelDownload(pack: OcrModelPack) {
        scope.launch { stopDownload(pack) }
    }

    @MainThread
    fun delete(pack: OcrModelPack): Job = scope.launch {
        stopDownload(pack)
        engineMutex.withLock {
            active?.takeIf { it.pack == pack }?.engine?.release()
            if (active?.pack == pack) active = null
        }
        val files = packFiles(pack)
        // Waiting for another pack's download only matters for the file both use.
        val sharedInUse = downloads.keys.any { files.detector in packFiles(it).all }
        try {
            remove(files.recognizer)
            if (!sharedInUse) fileMutex.withLock {
                val others = OcrModelPack.entries.filter { it != pack && files.detector in packFiles(it).all }
                if (others.none { isPublished(packFiles(it).recognizer) }) remove(files.detector)
            }
            refresh()
        } catch (error: IOException) {
            refresh()
            val message = UiText.Resource(R.string.ocr_model_delete_failed).withErrorDetails(error)
            setState(pack, OcrModelState.Failed(message, missingBytes(pack)))
        }
    }

    /**
     * The engine of [pack], or null when it isn't installed. Files are verified before first use;
     * a damaged one is removed and reported in [states], so downloading again repairs the pack.
     */
    suspend fun engine(pack: OcrModelPack): OcrEngine? = engineMutex.withLock {
        val current = active
        if (current?.pack == pack) return@withLock current.engine
        val files = packFiles(pack)
        if (files.all.any { !isPublished(it) }) return@withLock null
        val damaged = files.all.filterNot { matchesHash(it) }
        if (damaged.isNotEmpty()) {
            damaged.forEach { remove(it) }
            refresh()
            val error = IOException("Integrity check failed: ${damaged.joinToString { it.name }}")
            val message = UiText.Resource(R.string.ocr_model_damaged).withErrorDetails(error)
            setState(pack, OcrModelState.Failed(message, missingBytes(pack)))
            return@withLock null
        }
        current?.engine?.release()
        createEngine(pack, File(directory, files.detector.name), File(directory, files.recognizer.name))
            .also { active = ActiveEngine(pack, it) }
    }

    /** Frees model memory, for example when the reader closes. Recognition can continue later. */
    fun releaseEngine() {
        scope.launch { engineMutex.withLock { active?.engine?.release() } }
    }

    private suspend fun stopDownload(pack: OcrModelPack) {
        val job = downloads[pack] ?: return
        job.cancelAndJoin()
        // A newer download may have started while this one was stopping.
        if (downloads[pack] === job) {
            downloads -= pack
            refresh()
        }
    }

    private fun reportProgress(pack: OcrModelPack, progress: Float) = mutableStates.update { states ->
        val current = states[pack]
        if (current is OcrModelState.Downloading && (progress - current.progress >= 0.005f || progress >= 1f)) {
            states + (pack to OcrModelState.Downloading(progress))
        } else states
    }

    private fun setState(pack: OcrModelPack, state: OcrModelState) = mutableStates.update { it + (pack to state) }

    /** Rereads packs without a running download. One pack's change can affect what another still needs. */
    private suspend fun refresh() {
        for (pack in OcrModelPack.entries) {
            val missing = missingBytes(pack)
            if (pack in downloads) continue
            mutableStates.update { states ->
                val current = states[pack]
                states + (pack to when {
                    missing == 0L -> OcrModelState.Installed
                    current is OcrModelState.Failed -> current.copy(downloadBytes = missing)
                    else -> OcrModelState.NotInstalled(missing)
                })
            }
        }
    }

    private suspend fun missingBytes(pack: OcrModelPack): Long =
        packFiles(pack).all.filterNot { isPublished(it) }.sumOf { it.bytes }

    /** Files are verified before they are published under this name, so size is enough here. */
    private suspend fun isPublished(file: SasayakiModelFile): Boolean = withContext(ioDispatcher) {
        File(directory, file.name).let { it.isFile && it.length() == file.bytes }
    }

    private suspend fun matchesHash(file: SasayakiModelFile): Boolean = withContext(ioDispatcher) {
        val digest = MessageDigest.getInstance("SHA-256")
        File(directory, file.name).inputStream().use { input ->
            val buffer = ByteArray(256 * 1024)
            while (true) {
                ensureActive()
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        digest.digest().joinToString("") { "%02x".format(it) } == file.sha256
    }

    /** Also removes the file's partial downloads. */
    private suspend fun remove(file: SasayakiModelFile) = withContext(ioDispatcher) {
        directory.listFiles().orEmpty().filter { it.name == file.name || it.name.startsWith("${file.name}.") }.forEach {
            if (!it.delete() && it.exists()) throw IOException("Cannot delete ${it.name}")
        }
    }
}

internal fun ocrModelSource(context: Context, pack: OcrModelPack, detector: File, recognizer: File) = OcrModelSource(
    detector,
    recognizer,
    dictionary = { context.assets.open(pack.dictionaryAsset).use { it.readBytes() } },
    params = { context.assets.open(pack.paramsAsset).use { it.readBytes().decodeToString() } },
)

/** Devices sold with 8 GB report a little less. */
private fun ocrThreadCount(context: Context): Int {
    val memory = ActivityManager.MemoryInfo()
    context.getSystemService(ActivityManager::class.java).getMemoryInfo(memory)
    return if (memory.totalMem >= 7L * 1024 * 1024 * 1024) 4 else 2
}
