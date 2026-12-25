package moe.antimony.hoshi.features.audiobookshelf

import android.content.ContentResolver
import androidx.core.net.toUri
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import moe.antimony.hoshi.R
import moe.antimony.hoshi.di.FilesDir
import moe.antimony.hoshi.di.IoDispatcher
import moe.antimony.hoshi.epub.BookEntry
import moe.antimony.hoshi.epub.BookRepository
import moe.antimony.hoshi.epub.EpubBookParser
import moe.antimony.hoshi.epub.SasayakiPlaybackData
import moe.antimony.hoshi.features.bookshelf.BookshelfRepository
import moe.antimony.hoshi.features.downloads.moveAtomicallyTo
import moe.antimony.hoshi.features.sasayaki.SasayakiMatcher
import moe.antimony.hoshi.features.sasayaki.SasayakiParser
import moe.antimony.hoshi.features.sasayaki.SasayakiPlaybackServiceRuntime
import moe.antimony.hoshi.features.sync.GoogleDriveSyncManager
import moe.antimony.hoshi.features.sync.syncKey

@Singleton
internal class AndroidAbsBooks @Inject constructor(
    private val bookRepository: BookRepository,
    private val bookshelf: BookshelfRepository,
    private val parser: EpubBookParser,
    private val playback: SasayakiPlaybackServiceRuntime,
    private val sync: GoogleDriveSyncManager,
    private val contentResolver: ContentResolver,
    @param:FilesDir private val filesDir: File,
    @param:IoDispatcher private val io: CoroutineDispatcher,
) : AbsBooks {
    private val booksDirectory get() = filesDir.resolve("Books")

    override suspend fun index(): Map<String, File> = withContext(io) { AbsLink.index(booksDirectory) }

    override fun root(folder: String): File = booksDirectory.resolve(folder)

    override suspend fun local(root: File): AbsLocalBook? = withContext(io) {
        val metadata = bookRepository.loadMetadata(root) ?: return@withContext null
        AbsLocalBook(
            root = root,
            bookId = metadata.id,
            title = metadata.displayTitle,
            hasEbook = metadata.epub != null && !metadata.epubRemoved,
            hasAudio = hasPlayableAudio(root, bookRepository.loadSasayakiPlayback(root), ::canRead),
            hasMatch = bookRepository.loadSasayakiMatch(root) != null,
        )
    }

    override suspend fun importEpub(epub: File): File = bookshelf.importBook(epub.toUri()).root

    override suspend fun saveLink(root: File, link: AbsLink) {
        withContext(io) { bookRepository.storageLock.withLock { link.save(root) } }
        sync.store.notifyBooksChanged()
    }

    override suspend fun installAudio(root: File, audio: File, extension: String): Boolean = ownBook(root) {
        val name = AbsLink.audioName(extension)
        val installed = withContext(io) {
            bookRepository.storageLock.withLock {
                val saved = bookRepository.loadSasayakiPlayback(root)
                if (hasPlayableAudio(root, saved, ::canRead)) return@withLock false
                coroutineContext.ensureActive()
                val directory = root.resolve("Sasayaki").apply { mkdirs() }
                directory.listFiles { file -> file.name.startsWith("${AbsLink.AudioPrefix}.") }?.forEach(File::delete)
                audio.moveAtomicallyTo(directory.resolve(name))
                // Not saveSasayakiPlayback: getting audio is no listening progress to sync.
                bookRepository.applySasayakiPlayback(
                    root,
                    (saved ?: SasayakiPlaybackData(lastPosition = 0.0)).copy(audioUri = null, audioFileName = name),
                )
                true
            }
        }
        if (installed) withContext(Dispatchers.Main.immediate) { playback.attachDownloadedAudio(root, name) }
        installed
    }

    override suspend fun match(root: File, srt: File) = ownBook(root) {
        withContext(io) {
            val metadata = bookRepository.loadMetadata(root) ?: throw AbsException.Rule(R.string.abs_error_book_missing)
            val match = SasayakiMatcher.match(
                book = parser.parse(BookEntry(root, metadata)),
                cues = SasayakiParser.parseCues(srt.readBytes()),
            )
            coroutineContext.ensureActive()
            bookRepository.saveSasayakiMatch(root, match)
        }
        withContext(Dispatchers.Main.immediate) { sync.reloadSyncedMatch?.invoke(root.name.syncKey()) }
        Unit
    }

    /** Deleting the book waits for this, and a transcription of it excludes it. */
    private suspend fun <T> ownBook(root: File, action: suspend () -> T): T {
        val job = coroutineContext.job
        val registration = try {
            bookRepository.workRegistry.register(root) { job.cancelAndJoin() }
        } catch (_: IllegalStateException) {
            throw AbsException.Rule(if (root.isDirectory) R.string.abs_error_transcribing else R.string.abs_error_book_missing)
        }
        return registration.use { action() }
    }

    private fun canRead(uri: String): Boolean = try {
        contentResolver.openFileDescriptor(uri.toUri(), "r")?.use { true } ?: false
    } catch (_: java.io.IOException) {
        false
    } catch (_: SecurityException) {
        false
    }
}
