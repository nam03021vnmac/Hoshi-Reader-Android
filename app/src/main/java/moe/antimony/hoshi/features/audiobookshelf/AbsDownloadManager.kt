package moe.antimony.hoshi.features.audiobookshelf

import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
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
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Transient
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import moe.antimony.hoshi.R
import moe.antimony.hoshi.di.ApplicationScope
import moe.antimony.hoshi.di.IoDispatcher
import moe.antimony.hoshi.epub.fitUtf8PathComponent
import moe.antimony.hoshi.features.downloads.BackgroundTransfers
import moe.antimony.hoshi.features.downloads.FileTransfer
import moe.antimony.hoshi.features.downloads.TransferNotice
import moe.antimony.hoshi.features.downloads.TransferSpec
import moe.antimony.hoshi.features.downloads.TransferWork
import moe.antimony.hoshi.features.downloads.moveAtomicallyTo
import moe.antimony.hoshi.ui.UiText

internal enum class AbsStep { Ebook, Audio, Srt }

internal enum class AbsJobState { Queued, Downloading, Matching, ConfirmReplace, Failed, Done }

@Serializable
internal data class AbsJobFile(val ino: String, val name: String, val ext: String, val size: Long? = null)

/** One item's download: ebook, then audio, then subtitles and their match, as far as each is planned. */
@Serializable
internal data class AbsDownloadJob(
    /** Changes with every new attempt at an item, so a cancelled one can't touch its successor. */
    val id: String,
    val itemId: String,
    val title: String,
    /** Becomes `abs.json` once the ebook is in the library. */
    val link: AbsLink,
    val ebook: AbsJobFile? = null,
    val audio: AbsJobFile? = null,
    val srt: AbsJobFile? = null,
    val folder: String? = null,
    val finished: Set<AbsStep> = emptySet(),
    val state: AbsJobState = AbsJobState.Queued,
    /** The user agreed to replace the book's current match. */
    val replaceMatch: Boolean = false,
    @Transient val error: UiText? = null,
    @Transient val received: Long = 0,
    @Transient val total: Long? = null,
) {
    /** Work for the background runner. */
    val runnable: Boolean
        get() = state == AbsJobState.Queued || state == AbsJobState.Downloading || state == AbsJobState.Matching
    val active: Boolean get() = runnable || state == AbsJobState.ConfirmReplace
    val steps: List<AbsStep> get() = AbsStep.entries.filter { file(it) != null }
    val step: AbsStep? get() = steps.firstOrNull { it !in finished }

    fun file(step: AbsStep): AbsJobFile? = when (step) {
        AbsStep.Ebook -> ebook
        AbsStep.Audio -> audio
        AbsStep.Srt -> srt
    }

    /** The whole job, weighted by file size. */
    val progress: Float
        get() {
            fun weight(step: AbsStep) = maxOf(file(step)?.size ?: 0, 1).toDouble()
            val all = steps.sumOf(::weight)
            if (all == 0.0) return 0f
            var done = steps.filter { it in finished }.sumOf(::weight)
            step?.let { current ->
                done += weight(current) * when (state) {
                    AbsJobState.Matching, AbsJobState.ConfirmReplace -> 1.0
                    AbsJobState.Queued, AbsJobState.Done -> 0.0
                    else -> total?.takeIf { it > 0 }?.let { received.toDouble() / it } ?: 0.0
                }
            }
            return (done / all).toFloat().coerceIn(0f, 1f)
        }
}

/** The app's side of a download: the library, Sasayaki and the open reader. */
internal interface AbsBooks {
    suspend fun index(): Map<String, File>
    fun root(folder: String): File
    suspend fun local(root: File): AbsLocalBook?
    /** Imports the EPUB, or returns the book that already has its title. */
    suspend fun importEpub(epub: File): File
    suspend fun saveLink(root: File, link: AbsLink)
    /** Moves [audio] into the book, unless it got audio in the meantime. */
    suspend fun installAudio(root: File, audio: File, extension: String): Boolean
    suspend fun match(root: File, srt: File)
}

@Qualifier
@Retention(AnnotationRetention.BINARY)
internal annotation class AbsWorkDir

/**
 * Downloads from Audiobookshelf. State changes happen on the main thread; [run] does the work inside
 * [BackgroundTransfers]. Jobs and unfinished files live in [directory], outside every backup.
 */
@Singleton
internal class AbsDownloadManager @Inject constructor(
    private val auth: AbsAuthRepository,
    private val transfer: FileTransfer,
    private val background: AbsTransferHost,
    private val books: AbsBooks,
    @param:AbsWorkDir private val directory: File,
    @param:ApplicationScope private val scope: CoroutineScope,
    @param:IoDispatcher private val io: CoroutineDispatcher,
) : TransferWork {
    private val _jobs = MutableStateFlow<Map<String, AbsDownloadJob>>(emptyMap())
    /** By item id. */
    val jobs: StateFlow<Map<String, AbsDownloadJob>> = _jobs.asStateFlow()

    private val _notices = MutableStateFlow<Map<String, UiText>>(emptyMap())
    /** Why the last [start] of an item had nothing to do. */
    val notices: StateFlow<Map<String, UiText>> = _notices.asStateFlow()

    private val loadLock = Mutex()
    private var loaded = false
    private val saveLock = Mutex()
    private val running = mutableMapOf<String, Job>()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val jobsFile get() = directory.resolve("jobs.json")

    init {
        scope.launch { ensureLoaded() }
    }

    fun start(action: AbsItemAction, item: AbsItemDetail) {
        scope.launch {
            ensureLoaded()
            if (_jobs.value[item.id]?.active == true) return@launch
            _notices.update { it - item.id }
            val server = auth.session.value.takeIf { it.signedIn }?.serverUrl ?: return@launch notice(item.id, R.string.abs_error_not_signed_in)
            val root = if (action == AbsItemAction.GetMissing) books.index()[item.id] else null
            val local = root?.let { books.local(it) }
            val eligibility = AbsEligibility.of(item, local?.title)
            val (audio, srt) = eligibility.missingMedia(local)
            val ebook = eligibility.ebook.available.takeIf { action == AbsItemAction.Download }
            val job = AbsDownloadJob(
                id = UUID.randomUUID().toString(),
                itemId = item.id,
                title = item.displayTitle,
                link = AbsLink(server, item.libraryId, item.folderId, item.id, item.relPath, ebookIno = eligibility.ebook.available?.ino),
                ebook = ebook?.toJobFile("book"),
                audio = audio?.toJobFile("audio"),
                srt = srt?.toJobFile("subtitles"),
                folder = root?.name,
            )
            when {
                action == AbsItemAction.GetMissing && local == null -> notice(item.id, R.string.abs_error_book_missing)
                action == AbsItemAction.Download && ebook == null -> notice(item.id, R.string.abs_error_no_file)
                job.steps.isEmpty() -> notice(item.id, R.string.abs_nothing_missing)
                else -> {
                    val old = _jobs.getAndUpdate { it + (item.id to job) }[item.id]
                    old?.let { discard(it) }
                    launchRunner(job)
                }
            }
        }
    }

    fun retry(itemId: String) {
        val job = _jobs.value[itemId]?.takeIf { it.state == AbsJobState.Failed } ?: return
        val queued = change(job) { it.copy(state = AbsJobState.Queued, error = null) } ?: return
        scope.launch { launchRunner(queued) }
    }

    /** Stops the job and forgets it. A book that is already in the library stays. */
    fun cancel(itemId: String) {
        val job = _jobs.getAndUpdate { it - itemId }[itemId] ?: return
        scope.launch {
            discard(job)
            save()
        }
    }

    override fun cancelAll() = _jobs.value.values.filter { it.runnable }.forEach { cancel(it.itemId) }

    /** The answer to "replace the current match with the server's subtitles?". */
    fun resolveReplace(itemId: String, replace: Boolean) {
        val job = _jobs.value[itemId]?.takeIf { it.state == AbsJobState.ConfirmReplace } ?: return
        scope.launch {
            if (replace) {
                change(job) { it.copy(state = AbsJobState.Queued, replaceMatch = true) }?.let { launchRunner(it) }
            } else {
                change(job) { it.copy(state = AbsJobState.Done, finished = it.finished + AbsStep.Srt) }
                discard(job)
                save()
            }
        }
    }

    fun clearNotice(itemId: String) = _notices.update { it - itemId }

    // The runner

    override suspend fun run(report: (TransferNotice) -> Unit) = supervisorScope {
        ensureLoaded()
        val slots = Semaphore(MaxConcurrent)
        val notices = launch {
            _jobs.collect { all ->
                val current = all.values.filter { it.runnable }
                if (current.isNotEmpty()) {
                    report(TransferNotice(current.joinToString { it.title }, current.map { it.progress }.average().toFloat()))
                }
            }
        }
        while (true) {
            _jobs.value.values.filter { it.runnable && it.id !in running }.forEach { job ->
                val child = launch(start = CoroutineStart.LAZY) { slots.withPermit { process(job) } }
                running[job.id] = child
                child.invokeOnCompletion {
                    scope.launch {
                        running.remove(job.id, child)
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

    private suspend fun process(started: AbsDownloadJob) {
        var job = _jobs.value[started.itemId]?.takeIf { it.id == started.id && it.runnable } ?: return
        try {
            while (true) {
                val step = job.step
                if (step == null) {
                    change(job) { it.copy(state = AbsJobState.Done) }
                    discardFiles(job)
                    save()
                    return
                }
                job = changeAndSave(job) { it.copy(state = AbsJobState.Downloading, received = 0, total = it.file(step)?.size) } ?: return
                val file = fetch(job, step)
                job = when (step) {
                    AbsStep.Ebook -> installEbook(job, file)
                    AbsStep.Audio -> installAudio(job, file)
                    AbsStep.Srt -> installSubtitles(job, file)
                } ?: return
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            change(job) { it.copy(state = AbsJobState.Failed, error = error.absMessage()) }
            save()
        }
    }

    /** The file of [step], from an earlier run when that got as far as the whole file. */
    private suspend fun fetch(job: AbsDownloadJob, step: AbsStep): File {
        val file = checkNotNull(job.file(step))
        val target = job.directory().resolve(step.name).resolve(file.localName())
        if (withContext(io) { target.isFile }) return target
        val client = auth.client()
        if (AbsServerUrl.normalize(job.link.serverURL) != AbsServerUrl.normalize(client.baseUrl.toString())) {
            throw AbsException.Rule(R.string.abs_error_other_server)
        }
        var shown = 0L
        return transfer.download(
            TransferSpec(target, "${job.link.serverURL} ${job.itemId} ${file.ino}", file.size) { rejected ->
                client.downloadRequest(job.itemId, file.ino, rejected)
            },
        ) { progress ->
            val total = progress.totalBytes
            val step005 = (total ?: 0) / 200
            if (progress.receivedBytes < shown || progress.receivedBytes - shown > step005 || progress.receivedBytes == total) {
                shown = progress.receivedBytes
                change(job) { it.copy(received = progress.receivedBytes, total = total) }
            }
        }
    }

    private suspend fun installEbook(job: AbsDownloadJob, epub: File): AbsDownloadJob? {
        val root = try {
            if (!withContext(io) { epub.isZip() }) throw AbsException.Rule(R.string.abs_error_not_epub)
            books.importEpub(epub)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            // A broken file must be fetched again, not retried forever.
            withContext(io) { epub.delete() }
            throw error
        }
        val existing = withContext(io) { AbsLink.load(root) }
        if (existing != null && existing.libraryItemId != job.itemId) throw AbsException.Rule(R.string.abs_error_linked_elsewhere)
        val link = job.link.copy(
            audioIno = existing?.audioIno,
            audioFileName = existing?.audioFileName,
            srtIno = existing?.srtIno,
            srtUploadedAt = existing?.srtUploadedAt,
        )
        books.saveLink(root, link)
        val local = books.local(root)
        return changeAndSave(job) {
            it.copy(
                folder = root.name,
                link = link,
                // Linking a book the user already had: its own audio stays.
                audio = it.audio.takeUnless { local?.hasAudio == true },
                finished = it.finished + AbsStep.Ebook,
                received = 0,
            )
        }
    }

    private suspend fun installAudio(job: AbsDownloadJob, audio: File): AbsDownloadJob? {
        val root = bookRoot(job)
        val file = checkNotNull(job.audio)
        if (books.installAudio(root, audio, file.ext)) {
            updateLink(job, root) { it.copy(audioIno = file.ino, audioFileName = file.name) }
        }
        return changeAndSave(job) { it.copy(finished = it.finished + AbsStep.Audio, received = 0) }
    }

    /** Null when the job now waits for the user. */
    private suspend fun installSubtitles(job: AbsDownloadJob, srt: File): AbsDownloadJob? {
        val root = bookRoot(job)
        if (!job.replaceMatch && books.local(root)?.hasMatch == true) {
            changeAndSave(job) { it.copy(state = AbsJobState.ConfirmReplace) }
            return null
        }
        changeAndSave(job) { it.copy(state = AbsJobState.Matching) } ?: return null
        books.match(root, srt)
        updateLink(job, root) { it.copy(srtIno = checkNotNull(job.srt).ino) }
        return changeAndSave(job) { it.copy(finished = it.finished + AbsStep.Srt) }
    }

    private suspend fun bookRoot(job: AbsDownloadJob): File {
        val root = job.folder?.let(books::root)
        if (root == null || !withContext(io) { root.isDirectory }) throw AbsException.Rule(R.string.abs_error_book_missing)
        return root
    }

    private suspend fun updateLink(job: AbsDownloadJob, root: File, change: (AbsLink) -> AbsLink) {
        val link = withContext(io) { AbsLink.load(root) } ?: job.link
        if (link.libraryItemId == job.itemId) books.saveLink(root, change(link))
    }

    // State

    /** Null when [job] was cancelled or replaced. */
    private fun change(job: AbsDownloadJob, change: (AbsDownloadJob) -> AbsDownloadJob): AbsDownloadJob? =
        _jobs.updateAndGet { all ->
            val current = all[job.itemId]
            if (current?.id == job.id) all + (job.itemId to change(current)) else all
        }[job.itemId]?.takeIf { it.id == job.id }

    private suspend fun changeAndSave(job: AbsDownloadJob, change: (AbsDownloadJob) -> AbsDownloadJob): AbsDownloadJob? =
        change(job, change)?.also { save() }

    private fun notice(itemId: String, message: Int) = _notices.update { it + (itemId to UiText.Resource(message)) }

    private suspend fun launchRunner(job: AbsDownloadJob) {
        try {
            write()
        } catch (error: IOException) {
            change(job) { it.copy(state = AbsJobState.Failed, error = error.absMessage()) }
            return
        }
        val bytes = job.steps.filter { it !in job.finished }.sumOf { job.file(it)?.size ?: 0 }
        background.start(bytes.takeIf { it > 0 })
        wake.trySend(Unit)
    }

    private suspend fun discard(job: AbsDownloadJob) {
        running[job.id]?.cancelAndJoin()
        discardFiles(job)
    }

    private suspend fun discardFiles(job: AbsDownloadJob) {
        withContext(io) { job.directory().deleteRecursively() }
    }

    private suspend fun ensureLoaded() = loadLock.withLock {
        if (loaded) return@withLock
        val saved = withContext(io) {
            val jobs = try {
                json.decodeFromString(ListSerializer(AbsDownloadJob.serializer()), jobsFile.readText())
            } catch (_: IOException) {
                emptyList()
            } catch (_: SerializationException) {
                emptyList()
            }
            val kept = jobs.mapTo(HashSet()) { it.id }
            directory.listFiles().orEmpty().filter { it.isDirectory && it.name !in kept }.forEach { it.deleteRecursively() }
            jobs
        }
        // A job without a scheduled runner was stopped for good, e.g. from the system's task manager.
        val resumes = saved.none { it.runnable } || background.isScheduled()
        _jobs.value = saved.associate { job ->
            val interrupted = job.state == AbsJobState.Failed || job.runnable && !resumes
            job.itemId to if (interrupted) {
                job.copy(state = AbsJobState.Failed, error = UiText.Resource(R.string.abs_error_interrupted))
            } else {
                job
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

    /** Finished jobs are gone with the process; the book itself says what it has. */
    private suspend fun write() = saveLock.withLock {
        withContext(io) {
            val jobs = _jobs.value.values.filter { it.state != AbsJobState.Done }
            directory.mkdirs()
            val temporary = directory.resolve("jobs.json.tmp")
            temporary.writeText(json.encodeToString(ListSerializer(AbsDownloadJob.serializer()), jobs))
            temporary.moveAtomicallyTo(jobsFile)
        }
    }

    private fun AbsDownloadJob.directory(): File = directory.resolve(id)

    companion object {
        const val TransferKey = "audiobookshelf"
        private const val MaxConcurrent = 2
        private val json = Json { ignoreUnknownKeys = true }

        private fun AbsFile.toJobFile(fallback: String) = AbsJobFile(
            ino = checkNotNull(ino),
            name = name ?: "$fallback.${ext.orEmpty()}",
            ext = ext.orEmpty(),
            size = size,
        )

        /** Server names are untrusted; the importer also shows and checks this one. */
        internal fun AbsJobFile.localName(): String {
            val base = name.substringAfterLast('/').substringAfterLast('\\').removeSuffix(".$ext")
                .replace(Regex("[\\p{Cntrl}:*?\"<>|]"), "_").trim().trimStart('.').ifEmpty { "file" }
            return base.fitUtf8PathComponent(200) + "." + ext.filter(Char::isLetterOrDigit)
        }

        private fun File.isZip(): Boolean = inputStream().use { input ->
            val magic = ByteArray(4)
            input.read(magic) == 4 && magic.contentEquals(byteArrayOf('P'.code.toByte(), 'K'.code.toByte(), 3, 4))
        }
    }
}

/** What the manager needs from [BackgroundTransfers]; that one needs the manager in turn. */
internal interface AbsTransferHost {
    fun start(estimatedBytes: Long?)
    suspend fun isScheduled(): Boolean
}

@Singleton
internal class BackgroundAbsTransferHost @Inject constructor(
    private val transfers: dagger.Lazy<BackgroundTransfers>,
) : AbsTransferHost {
    override fun start(estimatedBytes: Long?) = transfers.get().start(AbsDownloadManager.TransferKey, estimatedBytes)
    override suspend fun isScheduled() = transfers.get().isScheduled(AbsDownloadManager.TransferKey)
}

@Module
@InstallIn(SingletonComponent::class)
internal interface AbsDownloadModule {
    @Binds
    @IntoMap
    @StringKey(AbsDownloadManager.TransferKey)
    fun transferWork(manager: AbsDownloadManager): TransferWork

    @Binds
    fun transferHost(host: BackgroundAbsTransferHost): AbsTransferHost

    @Binds
    fun books(books: AndroidAbsBooks): AbsBooks

    companion object {
        @dagger.Provides
        @AbsWorkDir
        fun workDirectory(@dagger.hilt.android.qualifiers.ApplicationContext context: android.content.Context): File =
            context.noBackupFilesDir.resolve("audiobookshelf")
    }
}
