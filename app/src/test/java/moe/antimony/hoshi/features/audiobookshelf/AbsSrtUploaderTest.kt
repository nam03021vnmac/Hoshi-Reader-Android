package moe.antimony.hoshi.features.audiobookshelf

import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import moe.antimony.hoshi.R
import moe.antimony.hoshi.epub.SasayakiMatch
import moe.antimony.hoshi.epub.SasayakiMatchData
import moe.antimony.hoshi.ui.UiText
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TemporaryFolder

class AbsSrtUploaderTest {
    private val folder = TemporaryFolder()
    private val server = AbsTestServer()
    @get:Rule val rules: RuleChain = RuleChain.outerRule(folder).around(server)

    private val root by lazy { folder.root.resolve("Book").apply { mkdir() } }
    private val match = SasayakiMatchData(listOf(SasayakiMatch("1", 0.0, 1.5, "Line", 0, 0, 4)), unmatched = 0)
    @Volatile private var files = ""
    @Volatile private var relPath = "Author/Title"

    @Test
    fun anAdminUploadRescansAndRemembersTheFile(): Unit = runBlocking {
        val uploader = uploader()
        assertEquals(
            AbsUploadCheck(UiText.Resource(R.string.abs_upload_ready_format, "Title.srt"), true),
            uploader.check(root),
        )
        server.routes["/api/items/item/scan"] = {
            files = SrtEntry
            server.json("""{"result":"UPDATED"}""")
        }
        assertEquals(UiText.Resource(R.string.abs_upload_listed), uploader.upload(root, match))

        val body = server.requests.single { it.path == "/abs/api/upload" }.body.readUtf8()
        assertTrue(body.contains("name=\"title\"\r\n\r\nTitle\r\n") && body.contains("name=\"author\"\r\n\r\nAuthor\r\n"))
        assertTrue(body.contains("filename=\"Title.srt\"") && body.contains("Line"))
        val link = AbsLink.load(root)!!
        assertEquals("77", link.srtIno)
        assertTrue(link.srtUploadedAt!! > 0)
        // From now on the same name is an overwrite the user must confirm.
        assertEquals("Title.srt", uploader.check(root)!!.replaces)
    }

    @Test
    fun withoutAdminRightsTheFileWaitsForTheServersScan(): Unit = runBlocking {
        server.userType = "user"
        val uploader = uploader()
        assertEquals(UiText.Resource(R.string.abs_upload_pending_scan), uploader.upload(root, match))
        assertEquals(0, server.count("/api/items/item/scan"))
    }

    @Test
    fun aFailedRescanStillReadsAsUploaded(): Unit = runBlocking {
        server.routes["/api/items/item/scan"] = { MockResponse().setResponseCode(500) }
        val result = uploader().upload(root, match) as UiText.Joined
        assertEquals(UiText.Resource(R.string.abs_upload_unconfirmed), result.parts.first())
        assertTrue(AbsLink.load(root)!!.srtUploadedAt != null)
    }

    @Test
    fun nothingIsSentWhenTheServerWouldWriteElsewhere(): Unit = runBlocking {
        val uploader = uploader()
        relPath = "Author/Title."
        val reason = UiText.Resource(R.string.abs_upload_other_folder_format, "Title.", "Title")
        assertEquals(AbsUploadCheck(reason, false), uploader.check(root))
        val error = assertThrows(AbsException.Rule::class.java) { runBlocking { uploader.upload(root, match) } }
        assertEquals(reason, error.reason)
        assertEquals(0, server.count("/api/upload"))
    }

    @Test
    fun rightsServerAndLinkAreChecked(): Unit = runBlocking {
        val uploader = uploader()
        val link = AbsLink.load(root)!!
        link.copy(serverURL = "http://10.0.0.9").save(root)
        assertEquals(UiText.Resource(R.string.abs_error_other_server), uploader.check(root)!!.message)
        link.copy(libraryItemId = "gone").save(root)
        assertEquals(UiText.Resource(R.string.abs_upload_item_gone), uploader.check(root)!!.message)
        File(root, AbsLink.FileName).delete()
        assertNull(uploader.check(root))

        link.save(root)
        server.permissions = """{"download":true,"upload":false}"""
        assertEquals(UiText.Resource(R.string.abs_error_upload_forbidden), uploader().check(root)!!.message)
    }

    private suspend fun uploader(): AbsSrtUploader {
        server.routes["/api/items/item"] = {
            server.json(
                """{"id":"item","libraryId":"books","folderId":"f","relPath":"$relPath","mediaType":"book",
                    "media":{"metadata":{"title":"Title"}},"libraryFiles":[$files]}""",
            )
        }
        server.routes["/api/upload"] = { MockResponse() }
        val auth = server.auth()
        auth.connect(server.url, "tester", "right")
        AbsLink(server.url, "books", "f", "item", "Author/Title").save(root)
        return AbsSrtUploader(auth, LinkOnlyBooks, AbsItemDetailsStore(auth, server.scope), Dispatchers.IO)
    }

    private object LinkOnlyBooks : AbsBooks {
        override suspend fun index() = error("unused")
        override fun root(folder: String) = error("unused")
        override suspend fun local(root: File) = error("unused")
        override suspend fun importEpub(epub: File) = error("unused")
        override suspend fun saveLink(root: File, link: AbsLink) = link.save(root)
        override suspend fun installAudio(root: File, audio: File, extension: String) = error("unused")
        override suspend fun match(root: File, srt: File) = error("unused")
    }

    private companion object {
        const val SrtEntry = """{"ino":"77","fileType":"text","metadata":{"filename":"Title.srt","ext":".srt"}}"""
    }
}
