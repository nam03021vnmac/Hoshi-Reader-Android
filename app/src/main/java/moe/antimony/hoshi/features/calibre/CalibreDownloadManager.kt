package moe.antimony.hoshi.features.calibre

import android.content.Context
import dagger.Binds
import dagger.Lazy
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoMap
import dagger.multibindings.StringKey
import java.io.File
import java.io.IOException
import java.util.UUID
import javax.inject.Inject
import javax.inject.Qualifier
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Transient
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import moe.antimony.hoshi.R
import moe.antimony.hoshi.di.ApplicationScope
import moe.antimony.hoshi.di.IoDispatcher
import moe.antimony.hoshi.features.bookshelf.AndroidBookshelfRepository
import moe.antimony.hoshi.features.bookshelf.EpubFileImporter
import moe.antimony.hoshi.features.downloads.BackgroundTransfers
import moe.antimony.hoshi.features.downloads.FileTransfer
import moe.antimony.hoshi.features.downloads.TransferException
import moe.antimony.hoshi.features.downloads.TransferFreeSpaceMargin
import moe.antimony.hoshi.features.downloads.TransferNotice
import moe.antimony.hoshi.features.downloads.TransferSpec
import moe.antimony.hoshi.features.downloads.TransferWork
import moe.antimony.hoshi.features.downloads.moveAtomicallyTo
import moe.antimony.hoshi.ui.UiText

internal enum class CalibreJobState { Queued, Downloading, Importing, Failed, Done }

/** One book's download and import. */
@Serializable
internal data class CalibreJob(
    /** Changes with every new request for a book, so a cancelled one can't touch its successor. */
    val id: String,
    val uuid: String,
    val bookId: Int,
    val serverUrl: String,
    val libraryId: String,
    val title: String,
    val author: String? = null,
    val format: CalibreFormat,
    /** The library's size. The file sent can differ a little, since Calibre updates its metadata. */
    val size: Long? = null,
    val lastModified: String? = null,
    val shelf: String? = null,
    /** The place in the queue, which a retry keeps. */
    val sequence: Int,
    val state: CalibreJobState = CalibreJobState.Queued,
    /** The whole file is here and only has to be imported. */
    val staged: Boolean = false,
    /** Set before the import starts, so an interrupted one finds its book again. */
    val folder: String? = null,
    @Transient val error: UiText? = null,
    @Transient val received: Long = 0,
    @Transient val total: Long? = null,
) {
    val active: Boolean get() = state != CalibreJobState.Failed && state != CalibreJobState.Done
    val cancellable: Boolean get() = state != CalibreJobState.Importing
    val bytes: Long get() = total ?: size ?: 0
    val remaining: Long get() = if (staged) 0 else (bytes - received).coerceAtLeast(0)

    val progress: Float
        get() = when {
            staged || state == CalibreJobState.Done -> 1f
            bytes <= 0 -> 0f
            else -> (received.toDouble() / bytes).toFloat().coerceIn(0f, 1f)
        }
}

internal data class CalibreRequest(val book: CalibreBook, val format: CalibreFormat)

@Qualifier
@Retention(AnnotationRetention.BINARY)
internal annotation class CalibreWorkDir

/**
 * Downloads from Calibre, in the order they were added and two at a time. Imports run one after the
 * other and don't hold up the next download. State changes happen on the main thread; [run] does the
 * work inside [BackgroundTransfers]. Jobs and unfinished files live in [directory], outside every backup.
 */
@Singleton
internal class CalibreDownloadManager @Inject constructor(
    private val server: CalibreServer,
    private val transfer: FileTransfer,
    private val background: CalibreTransferHost,
    private val books: CalibreBooks,
    private val importers: Map<CalibreFormat, @JvmSuppressWildcards CalibreBookImporter>,
    @param:CalibreWorkDir private val directory: File,
    @param:ApplicationScope private val scope: CoroutineScope,
    @param:IoDispatcher private val io: CoroutineDispatcher,
) : TransferWork {
    private val _jobs = MutableStateFlow<Map<String, CalibreJob>>(emptyMap())
    /** By book uuid. */
    val jobs: StateFlow<Map<String, CalibreJob>> = _jobs.asStateFlow()

    private val loadLock = Mutex()
    private var loaded = false
    private val saveLock = Mutex()
    /** Two imports can neither choose the same folder nor create the same shelf. */
    private val importLock = Mutex()
    private val running = mutableMapOf<String, Job>()
    private val downloading = mutableSetOf<String>()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val jobsFile get() = directory.resolve("jobs.json")

    init {
        scope.launch { ensureLoaded() }
    }

    /** Queues [requests] in their order. Books that are queued or running already keep their job. */
    fun enqueue(requests: List<CalibreRequest>, shelf: String? = null) {
        scope.launch {
            ensureLoaded()
            val connection = server.connection() ?: return@launch
            var sequence = _jobs.value.values.maxOfOrNull { it.sequence } ?: 0
            val added = requests.mapNotNull { (book, format) ->
                val key = book.uuid ?: "calibre-${book.id}"
                if (_jobs.value[key]?.active == true) return@mapNotNull null
                CalibreJob(
                    id = UUID.randomUUID().toString(),
                    uuid = key,
                    bookId = book.id,
                    serverUrl = connection.serverUrl,
                    libraryId = connection.library.id,
                    title = book.title,
                    author = book.author,
                    format = format,
                    size = book.size(format),
                    lastModified = book.lastModified,
                    shelf = shelf,
                    sequence = ++sequence,
                    state = if (book.uuid == null) CalibreJobState.Failed else CalibreJobState.Queued,
                    error = if (book.uuid == null) UiText.Resource(R.string.calibre_error_no_identifier) else null,
                )
            }
            val old = _jobs.getAndUpdate { all -> all + added.associateBy { it.uuid } }
            added.forEach { job -> old[job.uuid]?.let { discard(it) } }
            launchRunner(added.filter { it.active })
        }
    }

    /** Puts books that are here already on [shelf]. */
    fun moveToShelf(folders: List<String>, shelf: String) {
        scope.launch { importLock.withLock { books.moveToShelf(folders, shelf) } }
    }

    /** Resumes the download, or imports the file again when all of it is here. */
    fun retry(uuid: String) = retry(listOfNotNull(_jobs.value[uuid]))
    fun retryFailed() = retry(_jobs.value.values.toList())

    private fun retry(jobs: List<CalibreJob>) {
        val queued = jobs.filter { it.state == CalibreJobState.Failed }
            .mapNotNull { job -> change(job) { it.copy(state = CalibreJobState.Queued, error = null) } }
        if (queued.isNotEmpty()) scope.launch { launchRunner(queued) }
    }

    /** Stops and forgets a job. A running import can't be stopped. */
    fun cancel(uuid: String) = remove { it.uuid == uuid && it.cancellable }
    override fun cancelAll() = remove { it.active && it.cancellable }
    fun clearFinished() = remove { it.state == CalibreJobState.Done }

    private fun remove(which: (CalibreJob) -> Boolean) {
        val removed = _jobs.getAndUpdate { all -> all.filterValues { !which(it) } }.values.filter(which)
        if (removed.isEmpty()) return
        scope.launch {
            removed.forEach { discard(it) }
            save()
            wake.trySend(Unit)
        }
    }

    /** The bytes that [bytes] more need next to the unfinished downloads, or null when they fit. */
    fun spaceShortfall(bytes: Long): Long? {
        val needed = bytes + _jobs.value.values.filter { it.active }.sumOf { it.remaining }
        return needed.takeIf { books.freeSpace() < it + TransferFreeSpaceMargin }
    }

    // The runner

    override suspend fun run(report: (TransferNotice) -> Unit) = supervisorScope {
        ensureLoaded()
        val seen = mutableSetOf<String>()
        val notices = launch {
            _jobs.collect { all ->
                all.values.filter { it.active }.mapTo(seen) { it.id }
                notice(all.values.filter { it.id in seen && it.state != CalibreJobState.Failed })?.let(report)
            }
        }
        while (true) {
            val waiting = _jobs.value.values.filter { it.active && it.id !in running }.sortedBy { it.sequence }
            for (job in waiting) {
                if (!job.staged && downloading.size >= MaxDownloads) continue
                if (!job.staged) downloading += job.id
                val child = launch(start = CoroutineStart.LAZY) { process(job) }
                running[job.id] = child
                child.invokeOnCompletion {
                    scope.launch {
                        if (running.remove(job.id, child)) downloading -= job.id
                        wake.trySend(Unit)
                    }
                }
                child.start()
            }
            if (running.isEmpty()) break
            wake.receive()
        }
        notices.cancel()
    }

    private suspend fun process(started: CalibreJob) {
        val job = _jobs.value[started.uuid]?.takeIf { it.id == started.id && it.active } ?: return
        try {
            val importer = checkNotNull(importers[job.format])
            importer.unavailable()?.let { throw CalibreException.Rule(it) }
            // A book that got into the library some other way only needs its link. A new one looks without
            // the lock: waiting for a running import here would hold up its download.
            if (place(job, books.index()) is CalibrePlacement.Existing && importLock.withLock { linkExisting(job) }) return
            val file = job.stagedFile()
            if (!withContext(io) { file.isFile }) {
                download(job, file) ?: return
            }
            val importing = change(job) { it.copy(state = CalibreJobState.Importing, staged = true) } ?: return
            save()
            downloading -= job.id
            wake.trySend(Unit)
            importLock.withLock { import(importing, file, importer) }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            if (error is CalibreException.UnusableFile) withContext(io) { job.stagedFile().delete() }
            val staged = withContext(io) { job.stagedFile().isFile }
            change(job) { it.copy(state = CalibreJobState.Failed, staged = staged, error = error.calibreMessage()) }
            save()
        }
    }

    /** Null when the job was cancelled. */
    private suspend fun download(job: CalibreJob, target: File): File? {
        change(job) { it.copy(state = CalibreJobState.Downloading, staged = false, received = 0, total = null) } ?: return null
        save()
        val size = job.size ?: 0
        val others = _jobs.value.values.filter { it.id != job.id && it.state == CalibreJobState.Downloading }.sumOf { it.remaining }
        if (size > 0 && books.freeSpace() < size + others + TransferFreeSpaceMargin) throw TransferException.NotEnoughSpace(size)
        val client = server.client(job.serverUrl, job.libraryId)
        var shown = 0L
        return transfer.download(
            TransferSpec(target, "${job.serverUrl} ${job.libraryId} ${job.uuid} ${job.format.key}", job.size) { rejected ->
                client.downloadRequest(job.bookId, job.format, rejected)
            },
        ) { progress ->
            val total = progress.totalBytes
            val step = (total ?: 0) / 200
            if (progress.receivedBytes < shown || progress.receivedBytes - shown > step || progress.receivedBytes == total) {
                shown = progress.receivedBytes
                change(job) { it.copy(received = progress.receivedBytes, total = total) }
            }
        }
    }

    private suspend fun import(job: CalibreJob, file: File, importer: CalibreBookImporter) {
        if (!withContext(io) { file.hasFormat(job.format) }) {
            throw CalibreException.UnusableFile(UiText.Resource(R.string.calibre_error_wrong_type_format, job.format.label))
        }
        // The library may have changed since the last look. Anyone else can still take a folder first.
        repeat(MaxPlacements) {
            val folder = when (val placement = place(job, books.index())) {
                is CalibrePlacement.Existing -> return finish(job, placement.folder, moveToShelf = true)
                is CalibrePlacement.New -> placement.folder
            }
            change(job) { it.copy(folder = folder) }
            save()
            val request = CalibreImportRequest(file, job.format, job.title, job.author, folder, job.shelf?.let { books.shelf(it) })
            val outcome = importer.import(request)
            if (outcome is CalibreImportOutcome.Imported) return finish(job, outcome.folder, moveToShelf = false)
        }
        throw CalibreException.Rule(R.string.calibre_error_no_folder)
    }

    private suspend fun linkExisting(job: CalibreJob): Boolean {
        val here = place(job, books.index()) as? CalibrePlacement.Existing ?: return false
        finish(job, here.folder, moveToShelf = true)
        return true
    }

    private fun place(job: CalibreJob, index: CalibreLocalIndex): CalibrePlacement =
        CalibreFolders.place(index, job.uuid, job.bookId, job.title, job.format, _jobs.value[job.uuid]?.folder)

    /** The book is in the library now, so a stopped runner mustn't leave it without its link. */
    private suspend fun finish(job: CalibreJob, folder: String, moveToShelf: Boolean) = withContext(NonCancellable) {
        books.saveLink(
            folder,
            CalibreLink(
                serverURL = job.serverUrl,
                libraryId = job.libraryId,
                bookId = job.bookId,
                uuid = job.uuid,
                format = job.format.key,
                lastModified = job.lastModified,
                downloadedAt = CalibreLink.swiftDate(System.currentTimeMillis()),
            ),
        )
        if (moveToShelf && job.shelf != null) books.moveToShelf(listOf(folder), job.shelf)
        discardFiles(job)
        change(job) { it.copy(state = CalibreJobState.Done, folder = folder) }
        save()
    }

    // State

    /** Null when [job] was cancelled or replaced. */
    private fun change(job: CalibreJob, change: (CalibreJob) -> CalibreJob): CalibreJob? =
        _jobs.updateAndGet { all ->
            val current = all[job.uuid]
            if (current?.id == job.id) all + (job.uuid to change(current)) else all
        }[job.uuid]?.takeIf { it.id == job.id }

    private suspend fun launchRunner(jobs: List<CalibreJob>) {
        try {
            write()
        } catch (error: IOException) {
            jobs.forEach { job -> change(job) { it.copy(state = CalibreJobState.Failed, error = error.calibreMessage()) } }
            return
        }
        if (jobs.isEmpty()) return
        background.start(_jobs.value.values.filter { it.active }.sumOf { it.remaining }.takeIf { it > 0 })
        wake.trySend(Unit)
    }

    private suspend fun discard(job: CalibreJob) {
        running[job.id]?.cancelAndJoin()
        discardFiles(job)
    }

    private suspend fun discardFiles(job: CalibreJob) {
        withContext(io) { job.directory().deleteRecursively() }
    }

    private suspend fun ensureLoaded() = loadLock.withLock {
        if (loaded) return@withLock
        val saved = withContext(io) {
            val jobs = try {
                json.decodeFromString(ListSerializer(CalibreJob.serializer()), jobsFile.readText())
            } catch (_: IOException) {
                emptyList()
            } catch (_: SerializationException) {
                emptyList()
            }
            val kept = jobs.mapTo(HashSet()) { it.id }
            directory.listFiles().orEmpty().filter { it.isDirectory && it.name !in kept }.forEach { it.deleteRecursively() }
            jobs
        }
        // Jobs without a scheduled runner were stopped for good, e.g. from the system's task manager.
        val resumes = saved.none { it.active } || background.isScheduled()
        _jobs.value = saved.associate { job ->
            job.uuid to when {
                job.active && resumes -> job.copy(state = CalibreJobState.Queued)
                else -> job.copy(state = CalibreJobState.Failed, error = UiText.Resource(R.string.abs_error_interrupted))
            }
        }
        loaded = true
    }

    /** A state that can't be written only means that some steps run again after a restart. */
    private suspend fun save() {
        try {
            write()
        } catch (_: IOException) {
        }
    }

    /** Finished jobs are gone with the process; the book itself says where it came from. */
    private suspend fun write() = saveLock.withLock {
        withContext(io) {
            val jobs = _jobs.value.values.filter { it.state != CalibreJobState.Done }.sortedBy { it.sequence }
            directory.mkdirs()
            val temporary = directory.resolve("jobs.json.tmp")
            temporary.writeText(json.encodeToString(ListSerializer(CalibreJob.serializer()), jobs))
            temporary.moveAtomicallyTo(jobsFile)
        }
    }

    private fun CalibreJob.directory(): File = directory.resolve(id)
    private fun CalibreJob.stagedFile(): File = directory().resolve("book.${format.key}")

    companion object {
        const val TransferKey = "calibre"
        private const val MaxDownloads = 2
        private const val MaxPlacements = 3
        private val json = Json { ignoreUnknownKeys = true }

        /** What is running, and how much of this run's jobs is done. */
        internal fun notice(jobs: List<CalibreJob>): TransferNotice? {
            val current = jobs.filter { it.active }.ifEmpty { return null }.sortedBy { it.sequence }
            val shown = current.filter { it.state != CalibreJobState.Queued }.ifEmpty { current.take(1) }
            val total = jobs.sumOf { maxOf(it.bytes, 1) }
            val done = jobs.sumOf { it.progress * maxOf(it.bytes, 1).toDouble() }
            return TransferNotice(shown.joinToString { it.title }, (done / total).toFloat())
        }

        private fun File.hasFormat(format: CalibreFormat): Boolean = inputStream().use { input ->
            val magic = ByteArray(4)
            input.read(magic) == 4 && when (format) {
                CalibreFormat.Pdf -> magic.contentEquals("%PDF".toByteArray())
                CalibreFormat.Epub -> magic.contentEquals(byteArrayOf('P'.code.toByte(), 'K'.code.toByte(), 3, 4))
            }
        }
    }
}

/** What the manager needs from [BackgroundTransfers]; that one needs the manager in turn. */
internal interface CalibreTransferHost {
    fun start(estimatedBytes: Long?)
    suspend fun isScheduled(): Boolean
}

@Singleton
internal class BackgroundCalibreTransferHost @Inject constructor(
    private val transfers: Lazy<BackgroundTransfers>,
) : CalibreTransferHost {
    override fun start(estimatedBytes: Long?) = transfers.get().start(CalibreDownloadManager.TransferKey, estimatedBytes)
    override suspend fun isScheduled() = transfers.get().isScheduled(CalibreDownloadManager.TransferKey)
}

@Module
@InstallIn(SingletonComponent::class)
internal interface CalibreModule {
    @Binds
    @IntoMap
    @StringKey(CalibreDownloadManager.TransferKey)
    fun transferWork(manager: CalibreDownloadManager): TransferWork

    @Binds
    fun transferHost(host: BackgroundCalibreTransferHost): CalibreTransferHost

    @Binds
    fun books(books: AndroidCalibreBooks): CalibreBooks

    @Binds
    fun epubFileImporter(repository: AndroidBookshelfRepository): EpubFileImporter

    @Binds
    @IntoMap
    @CalibreFormatKey(CalibreFormat.Epub)
    fun epubImporter(importer: CalibreEpubImporter): CalibreBookImporter

    @Binds
    @IntoMap
    @CalibreFormatKey(CalibreFormat.Pdf)
    fun pdfImporter(importer: CalibrePdfImporterPlaceholder): CalibreBookImporter

    companion object {
        @Provides
        @CalibreWorkDir
        fun workDirectory(@ApplicationContext context: Context): File = context.noBackupFilesDir.resolve("calibre")
    }
}
