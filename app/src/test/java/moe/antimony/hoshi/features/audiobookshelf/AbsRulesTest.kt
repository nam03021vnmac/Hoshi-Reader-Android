package moe.antimony.hoshi.features.audiobookshelf

import java.io.File
import moe.antimony.hoshi.R
import moe.antimony.hoshi.epub.SasayakiPlaybackData
import moe.antimony.hoshi.ui.UiText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AbsRulesTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun serverUrlsGetASchemeAndPlainHttpStaysPrivate() {
        assertEquals("http://192.168.1.5:13378", AbsServerUrl.normalize(" 192.168.1.5:13378/ "))
        assertEquals("https://books.example.com/abs", AbsServerUrl.normalize("books.example.com/abs//"))
        assertEquals("http://nas.local", AbsServerUrl.normalize("http://NAS.local/"))
        listOf("", "ftp://host", "http://", "http://user:secret@192.168.1.5", "http://192.168.1.5/?a=b").forEach {
            assertNull(it, AbsServerUrl.normalize(it))
        }
        AbsServerUrl.requireAllowed(AbsServerUrl.parse("https://books.example.com")!!)
        AbsServerUrl.requireAllowed(AbsServerUrl.parse("http://10.0.0.2")!!)
        assertThrows(AbsException.InsecureConnection::class.java) {
            AbsServerUrl.requireAllowed(AbsServerUrl.parse("http://books.example.com")!!)
        }
    }

    @Test
    fun sanitizesNamesLikeTheServer() {
        val cases = mapOf(
            "Title" to "Title",
            "Vol: 1: end" to "Vol - 1 end",
            "a/b?c<d>e\\f*g|h\"i" to "abcdefghi",
            "ends with dots. . " to "ends with dots",
            "wide\u3000space  twice" to "wide space twice",
            "\u304b\u3099" to "\u304c",
            "..." to null,
            "" to null,
            "CON" to null,
            "com1.txt" to null,
            "console" to "console",
            "tab\there" to "tabhere",
        )
        cases.forEach { (raw, expected) -> assertEquals(raw, expected, AbsUploadPath.sanitize(raw)) }

        val long = AbsUploadPath.sanitize("\ud842\udfb7".repeat(80) + ".srt")!!
        assertTrue(long.endsWith("\udfb7.srt") && long.length * 2 <= 255)
    }

    @Test
    fun uploadsOnlyGoToFoldersTheServerRebuildsExactly() {
        assertEquals(AbsUploadPath.Components("T", null, null), AbsUploadPath.components("T", false))
        assertEquals(AbsUploadPath.Components("T", "A", null), AbsUploadPath.components("A/T", false))
        val full = AbsUploadPath.components("/A/S/T/", false)
        assertEquals(AbsUploadPath.Components("T", "A", "S"), full)
        assertEquals(
            listOf("title" to "T", "author" to "A", "series" to "S", "library" to "lib", "folder" to "fol"),
            AbsUploadPath.formFields("lib", "fol", full),
        )
        fun reason(path: String, isFile: Boolean = false) =
            assertThrows(AbsException.Rule::class.java) { AbsUploadPath.components(path, isFile) }.reason
        assertEquals(UiText.Resource(R.string.abs_upload_single_file), reason("T.epub", true))
        assertEquals(UiText.Resource(R.string.abs_upload_no_folder), reason("/"))
        assertEquals(UiText.Resource(R.string.abs_upload_too_deep_format, 4), reason("a/b/c/d"))
        assertEquals(UiText.Resource(R.string.abs_upload_other_folder_format, "T.", "T"), reason("A/T."))
        // A decomposed folder name is another folder than the composed one the server writes.
        assertEquals(UiText.Resource(R.string.abs_upload_other_folder_format, "\u304b\u3099", "\u304c"), reason("\u304b\u3099"))
        assertThrows(AbsException.Rule::class.java) { AbsUploadPath.components("A/../T", false) }
    }

    @Test
    fun onlyThePrimaryEpubAndOnePlayableAudioFileCount() {
        val epub = file("1", "book.epub")
        assertEquals(epub, AbsEligibility.of(item(ebook = epub, format = "epub")).ebook.available)
        assertEquals(AbsPart.Missing, AbsEligibility.of(item()).ebook)
        val pdf = file("2", "book.pdf")
        assertEquals(
            AbsPart.Unsupported(UiText.Resource(R.string.abs_ebook_unsupported_format, "PDF")),
            AbsEligibility.of(item(ebook = pdf, format = "pdf")).ebook,
        )
        assertEquals(
            AbsPart.Unsupported(UiText.Resource(R.string.abs_ebook_supplementary)),
            AbsEligibility.of(item(ebook = pdf, format = "pdf", files = listOf(epub.copy(fileType = "ebook", isSupplementary = true)))).ebook,
        )
        for (ext in listOf("mp3", "m4b", "m4a", "opus")) {
            assertTrue(ext, AbsEligibility.of(item(audio = listOf(file("3", "a.$ext")))).audio.available != null)
        }
        for (ext in listOf("flac", "ogg", "wma", "awb")) {
            assertTrue(ext, AbsEligibility.of(item(audio = listOf(file("3", "a.$ext")))).audio is AbsPart.Unsupported)
        }
        assertEquals(
            AbsPart.Unsupported(UiText.Resource(R.string.abs_audio_multiple_format, 2)),
            AbsEligibility.of(item(audio = listOf(file("3", "1.mp3"), file("4", "2.mp3")))).audio,
        )
        assertTrue(AbsEligibility.of(item(audio = listOf(file("", "1.mp3").copy(ino = null)))).audio is AbsPart.Unsupported)
    }

    @Test
    fun theSubtitlesNamedAfterTheBookWinOverNewerOnes() {
        val named = file("1", "Title.srt").copy(mtimeMs = 1)
        val newer = file("2", "other.srt").copy(mtimeMs = 9)
        val local = file("3", "Local name.srt").copy(mtimeMs = 5)
        assertEquals(named, AbsEligibility.of(item(files = listOf(newer, named, local)), "Local name").srt.available)
        assertEquals(local, AbsEligibility.of(item(files = listOf(newer, local)), "Local name").srt.available)
        assertEquals(newer, AbsEligibility.of(item(files = listOf(local, newer))).srt.available)
        assertEquals("Vol_ 1.srt", AbsEligibility.serverSrtName("Vol: 1"))
    }

    @Test
    fun theActionFollowsWhatTheDeviceAlreadyHas() {
        val eligibility = AbsEligibility.of(
            item(file("1", "b.epub"), "epub", listOf(file("2", "a.m4b")), listOf(file("3", "Title.srt"))),
        )
        val local = AbsLocalBook(folder.root, "id", "Title", hasEbook = true, hasAudio = true, hasMatch = true)
        assertEquals(AbsItemAction.Download, eligibility.action(null))
        assertEquals(AbsItemAction.Download, eligibility.action(local.copy(hasEbook = false)))
        assertEquals(AbsItemAction.Open, eligibility.action(local))
        assertEquals(AbsItemAction.GetMissing, eligibility.action(local.copy(hasAudio = false)))
        assertEquals(AbsItemAction.GetMissing, eligibility.action(local.copy(hasMatch = false)))
        assertNull(AbsEligibility.of(item()).action(null))
    }

    @Test
    fun linksAreReadLikeTheOnesFromIosAndIndexedByItem() {
        val books = folder.root
        val ios = books.resolve("B").apply { mkdir() }
        ios.resolve("abs.json").writeText(
            """{"serverURL":"http://10.0.0.2","libraryId":"l","folderId":"f","libraryItemId":"one","relPath":"A\/T",
                "srtUploadedAt":804081600.5,"future":1}""",
        )
        assertEquals(804081600.5, AbsLink.load(ios)!!.srtUploadedAt!!, 0.0)
        assertEquals(0.0, AbsLink.swiftDate(978_307_200_000), 0.0)
        books.resolve("C").mkdir()
        AbsLink("http://10.0.0.2", "l", "f", "one", "A/T").save(books.resolve("C"))
        AbsLink("http://10.0.0.2", "l", "f", "two", "A/U").save(books.resolve("A").apply { mkdir() })
        books.resolve("broken").apply { mkdir() }.resolve("abs.json").writeText("{")
        books.resolve(".staging").apply { mkdir() }.let { AbsLink("s", "l", "f", "three", "x").save(it) }

        assertEquals(mapOf("two" to "A", "one" to "B"), AbsLink.index(books).mapValues { it.value.name })
        assertEquals(listOf("abs.json"), books.resolve("C").list()!!.toList())
    }

    @Test
    fun onlyDownloadedAudioIsLeftOutOfBackups() {
        assertTrue(AbsLink.isDownloadedAudio("Book/Sasayaki/abs_audio.m4b"))
        listOf("Book/Sasayaki/audio.m4b", "Book/abs.json", "Book/abs_audio.m4b", "Book/x/Sasayaki/abs_audio.m4b").forEach {
            assertFalse(it, AbsLink.isDownloadedAudio(it))
        }
    }

    @Test
    fun aRestoredNameWithoutItsFileIsNoAudio() {
        val playback = SasayakiPlaybackData(lastPosition = 12.0, audioFileName = "abs_audio.m4b")
        val media = folder.root.resolve("Sasayaki").apply { mkdir() }
        assertFalse(hasPlayableAudio(folder.root, playback) { true })
        media.resolve("abs_audio.m4b").writeText("audio")
        assertTrue(hasPlayableAudio(folder.root, playback) { true })
        assertFalse(hasPlayableAudio(folder.root, playback.copy(audioUri = "content://gone", audioFileName = null)) { false })
        assertFalse(hasPlayableAudio(folder.root, null) { true })
    }

    private fun file(ino: String, name: String) =
        AbsFile(ino, name, name.substringAfterLast('.'), 10, 0, null, false)

    private fun item(
        ebook: AbsFile? = null,
        format: String? = null,
        audio: List<AbsFile> = emptyList(),
        files: List<AbsFile> = emptyList(),
    ) = AbsItemDetail(
        "item", "lib", "fol", "A/Title", false, false, "book", 0, "Title", null, null, null, null, false, null,
        ebook, format, audio, files,
    )
}
