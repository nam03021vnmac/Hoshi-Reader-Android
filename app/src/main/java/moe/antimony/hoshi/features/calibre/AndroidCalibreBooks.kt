package moe.antimony.hoshi.features.calibre

import java.io.File
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import moe.antimony.hoshi.di.FilesDir
import moe.antimony.hoshi.di.IoDispatcher
import moe.antimony.hoshi.epub.BookEntry
import moe.antimony.hoshi.epub.BookMetadataReadException
import moe.antimony.hoshi.epub.BookRepository
import moe.antimony.hoshi.epub.resolveBookEpub
import moe.antimony.hoshi.features.bookshelf.BookshelfRepository
import moe.antimony.hoshi.features.sync.GoogleDriveSyncManager

/** The app's side of a download: the library and its shelves. */
internal interface CalibreBooks {
    /** The library now and after every change. */
    val changes: Flow<CalibreLocalIndex>
    suspend fun index(): CalibreLocalIndex
    /** Free bytes where the books are. */
    fun freeSpace(): Long
    suspend fun saveLink(folder: String, link: CalibreLink)
    /** The name of the shelf called [name], which is created when there is none. Null when that fails. */
    suspend fun shelf(name: String): String?
    /** A shelf that can't be changed is no reason to fail a download. */
    suspend fun moveToShelf(folders: List<String>, shelf: String)
}

@Singleton
internal class AndroidCalibreBooks @Inject constructor(
    private val bookRepository: BookRepository,
    private val bookshelf: BookshelfRepository,
    private val sync: GoogleDriveSyncManager,
    @param:FilesDir private val filesDir: File,
    @param:IoDispatcher private val io: CoroutineDispatcher,
) : CalibreBooks {
    private val booksDirectory get() = filesDir.resolve("Books")

    override val changes: Flow<CalibreLocalIndex> =
        sync.store.bookshelfChanged.map { index() }.distinctUntilChanged()

    override suspend fun index(): CalibreLocalIndex = withContext(io) {
        CalibreLocalIndex(
            booksDirectory.listFiles { file -> file.isDirectory && !file.name.startsWith(".") }.orEmpty()
                .sortedBy(File::getName)
                .map { root ->
                    val metadata = try {
                        bookRepository.loadMetadata(root)
                    } catch (_: BookMetadataReadException) {
                        return@map CalibreLocalBook(root.name, bookId = null, formats = emptySet(), damaged = true)
                    }
                    CalibreLocalBook(
                        folder = root.name,
                        bookId = metadata?.id,
                        formats = buildSet {
                            if (root.hasPdf()) add(CalibreFormat.Pdf)
                            if (resolveBookEpub(root, metadata) != null) add(CalibreFormat.Epub)
                        },
                        link = CalibreLink.load(root),
                    )
                },
        )
    }

    // The same measure as FileTransfer's own check.
    override fun freeSpace(): Long = filesDir.let(File::getUsableSpace)

    override suspend fun saveLink(folder: String, link: CalibreLink) {
        withContext(io) {
            bookRepository.storageLock.withLock {
                val root = booksDirectory.resolve(folder)
                if (!root.isDirectory) throw IOException("The book was removed")
                link.save(root)
            }
        }
        sync.store.notifyBooksChanged()
    }

    override suspend fun shelf(name: String): String? = try {
        name.trim().takeIf { it.isNotEmpty() }?.also { bookshelf.createShelf(it) }
    } catch (_: IOException) {
        null
    }

    override suspend fun moveToShelf(folders: List<String>, shelf: String) {
        try {
            val name = shelf(shelf) ?: return
            val entries = folders.mapNotNull { folder ->
                val root = booksDirectory.resolve(folder)
                bookRepository.loadMetadata(root)?.let { BookEntry(root, it) }
            }
            if (entries.isNotEmpty()) bookshelf.moveBooks(entries, name)
        } catch (_: IOException) {
        } finally {
            sync.store.notifyBooksChanged()
        }
    }

    /** The PDF reader's key in the metadata. Read as plain JSON, because this version's model may not have it. */
    private fun File.hasPdf(): Boolean {
        val name = try {
            (Json.parseToJsonElement(resolve("metadata.json").readText()) as? JsonObject)?.get("pdf") as? JsonPrimitive
        } catch (_: IOException) {
            null
        } catch (_: SerializationException) {
            null
        }?.contentOrNull ?: return false
        return File(name).name == name && resolve(name).isFile
    }
}
