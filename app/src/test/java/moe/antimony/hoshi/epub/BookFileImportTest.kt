package moe.antimony.hoshi.epub

import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BookFileImportTest {
    @get:Rule val folder = TemporaryFolder()

    private val filesDir by lazy { folder.root.canonicalFile }
    private val source by lazy { filesDir.resolve("staged/book.epub").also { it.parentFile!!.mkdirs(); writeMinimalEpubArchive(it, title = "Its own title") } }
    private val repository by lazy { BookRepository(filesDir) }

    @Test
    fun movesTheFileIntoTheGivenFolder(): Unit = runBlocking {
        val bytes = source.readBytes()
        var published: File? = null
        val root = repository.importBookFile(source, "Tale (7)") { _, epub, _ -> published = epub }
        assertEquals("Tale (7)", root.name)
        assertArrayEquals(bytes, root.resolve("Tale (7).epub").readBytes())
        assertEquals(root.resolve("Tale (7).epub"), published)
        assertFalse(source.exists())
        assertNothingTemporary()
    }

    @Test
    fun aFolderWithAnEpubKeepsItAndTheFileStays(): Unit = runBlocking {
        val root = repository.createBookDirectory("Tale")
        root.resolve("mine.epub").writeText("mine")
        repository.saveMetadata(root, BookMetadata(UUID.randomUUID().toString(), "Tale", folder = "Tale", lastAccess = 0.0, epub = "mine.epub"))
        val bytes = source.readBytes()
        var imported = false
        assertEquals(root, repository.importBookFile(source, "Tale") { _, _, _ -> imported = true })
        assertFalse(imported)
        assertArrayEquals(bytes, source.readBytes())
        assertEquals("mine", root.resolve("mine.epub").readText())
        assertFalse(root.resolve("Tale.epub").exists())
        assertNothingTemporary()
    }

    @Test
    fun aFailedOrStoppedImportGivesTheFileBack(): Unit = runBlocking {
        val bytes = source.readBytes()
        for (error in listOf(IOException("disk full"), CancellationException("stopped"))) {
            try {
                repository.importBookFile(source, "Tale") { _, _, _ -> throw error }
                fail("The import must fail")
            } catch (caught: Exception) {
                assertEquals(error.message, caught.message)
            }
            assertArrayEquals(bytes, source.readBytes())
            assertFalse(filesDir.resolve("Books/Tale/Tale.epub").exists())
            assertNothingTemporary()
        }
        repository.importBookFile(source, "Tale") { _, _, _ -> }
        assertTrue(filesDir.resolve("Books/Tale/Tale.epub").isFile)
    }

    @Test
    fun aFileThatIsNoBookStays(): Unit = runBlocking {
        val broken = filesDir.resolve("broken.epub").apply { writeText("PK") }
        try {
            repository.importBookFile(broken, "Tale") { _, _, _ -> }
            fail("The import must fail")
        } catch (_: Exception) {
        }
        assertEquals("PK", broken.readText())
        assertNothingTemporary()
    }

    private fun assertNothingTemporary() = assertTrue(filesDir.resolve("ImportTemp").listFiles().orEmpty().isEmpty())
}
