package moe.antimony.hoshi.features.pdf.ocr

import android.graphics.Bitmap
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.security.MessageDigest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import moe.antimony.hoshi.R
import moe.antimony.hoshi.features.sasayaki.transcription.SasayakiDownloadResponse
import moe.antimony.hoshi.features.sasayaki.transcription.SasayakiModelFile
import moe.antimony.hoshi.ui.UiText
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class OcrModelStoreTest {
    private val directory = Files.createTempDirectory("ocr-models").toFile()
    private val detector = file("det.onnx", "detector")
    private val standard = OcrPackFiles(detector, file("small.onnx", "small"))
    private val manga = OcrPackFiles(detector, file("manga.onnx", "manga!"))
    private val served = (standard.all + manga.all).associate { it.url to it.name }.toMutableMap()
    private val contents = mapOf("det.onnx" to "detector", "small.onnx" to "small", "manga.onnx" to "manga!")
    private val requests = mutableListOf<String>()
    private val engines = mutableListOf<FakeEngine>()
    private var corrupt = false
    private var gate: CompletableDeferred<Unit>? = null

    @After fun cleanUp() { directory.deleteRecursively() }

    @Test fun installsVerifiedFilesAndSharesTheDetector() = runTest {
        val store = store()
        assertEquals(OcrModelState.NotInstalled(13), store.state(OcrModelPack.Standard))

        store.download(OcrModelPack.Standard)
        assertEquals(OcrModelState.Downloading(0f), store.state(OcrModelPack.Standard))
        advanceUntilIdle()

        assertEquals(OcrModelState.Installed, store.state(OcrModelPack.Standard))
        // The other pack only needs its own recognizer now.
        assertEquals(OcrModelState.NotInstalled(6), store.state(OcrModelPack.Manga))
        store.download(OcrModelPack.Manga)
        advanceUntilIdle()
        assertEquals(OcrModelState.Installed, store.state(OcrModelPack.Manga))
        assertEquals(listOf("det.onnx", "small.onnx", "manga.onnx"), requests)
        assertEquals(setOf("det.onnx", "small.onnx", "manga.onnx"), directory.list()!!.toSet())
    }

    @Test fun rejectsADownloadWithTheWrongHashAndCanRetry() = runTest {
        corrupt = true
        val store = store()
        store.download(OcrModelPack.Standard)
        advanceUntilIdle()

        val failed = store.state(OcrModelPack.Standard) as OcrModelState.Failed
        assertEquals(R.string.ocr_model_download_failed, failed.resource())
        assertTrue(directory.listFiles().orEmpty().isEmpty())
        assertNull(store.engine(OcrModelPack.Standard))

        corrupt = false
        store.download(OcrModelPack.Standard)
        advanceUntilIdle()
        assertEquals(OcrModelState.Installed, store.state(OcrModelPack.Standard))
    }

    @Test fun cancellingReturnsToNotInstalledAndTheNextDownloadCompletes() = runTest {
        gate = CompletableDeferred()
        val store = store()
        store.download(OcrModelPack.Standard)
        testScheduler.runCurrent()
        store.cancelDownload(OcrModelPack.Standard)
        advanceUntilIdle()
        assertEquals(OcrModelState.NotInstalled(13), store.state(OcrModelPack.Standard))

        gate = null
        store.download(OcrModelPack.Standard)
        advanceUntilIdle()
        assertEquals(OcrModelState.Installed, store.state(OcrModelPack.Standard))
    }

    @Test fun restartingRightAfterCancellingKeepsTheNewDownload() = runTest {
        gate = CompletableDeferred()
        val store = store()
        store.download(OcrModelPack.Standard)
        testScheduler.runCurrent()
        store.cancelDownload(OcrModelPack.Standard)
        testScheduler.runCurrent()
        gate = null
        store.download(OcrModelPack.Standard)
        advanceUntilIdle()
        assertEquals(OcrModelState.Installed, store.state(OcrModelPack.Standard))
    }

    @Test fun deletingKeepsTheDetectorWhileAnotherPackUsesIt() = runTest {
        val store = installed()
        val engine = store.engine(OcrModelPack.Standard) as FakeEngine

        store.delete(OcrModelPack.Standard).join()

        assertEquals(1, engine.releases)
        assertNull(store.engine(OcrModelPack.Standard))
        assertEquals(OcrModelState.NotInstalled(5), store.state(OcrModelPack.Standard))
        assertEquals(OcrModelState.Installed, store.state(OcrModelPack.Manga))
        assertEquals(setOf("det.onnx", "manga.onnx"), directory.list()!!.toSet())

        store.delete(OcrModelPack.Manga).join()
        assertTrue(directory.list()!!.isEmpty())
        assertEquals(OcrModelState.NotInstalled(13), store.state(OcrModelPack.Standard))
    }

    @Test fun removesDamagedFilesBeforeUseAndRepairsThem() = runTest {
        installed()
        File(directory, "det.onnx").writeText("detectoR")
        val store = store()
        assertEquals(OcrModelState.Installed, store.state(OcrModelPack.Standard))

        assertNull(store.engine(OcrModelPack.Standard))
        val failed = store.state(OcrModelPack.Standard) as OcrModelState.Failed
        assertEquals(R.string.ocr_model_damaged, failed.resource())
        assertEquals(8, failed.downloadBytes)
        // The shared file is missing for the other pack too.
        assertEquals(OcrModelState.NotInstalled(8), store.state(OcrModelPack.Manga))

        requests.clear()
        store.download(OcrModelPack.Standard)
        advanceUntilIdle()
        assertEquals(listOf("det.onnx"), requests)
        assertNotNull(store.engine(OcrModelPack.Standard))
        assertEquals(OcrModelState.Installed, store.state(OcrModelPack.Manga))
    }

    @Test fun keepsOneEngineAndReleasesItWhenSwitchingPacks() = runTest {
        val store = installed()
        val first = store.engine(OcrModelPack.Standard) as FakeEngine
        assertSame(first, store.engine(OcrModelPack.Standard))
        assertEquals("ppocrv6-small-1", first.identifier)

        val second = store.engine(OcrModelPack.Manga) as FakeEngine
        assertEquals(1, first.releases)
        assertEquals("ppocrv6-manga-1", second.identifier)
        store.releaseEngine()
        advanceUntilIdle()
        assertEquals(1, second.releases)
        assertSame(second, store.engine(OcrModelPack.Manga))
        assertNotSame(first, store.engine(OcrModelPack.Standard))
        assertEquals(3, engines.size)
    }

    @Test fun manifestPinsCommitsAndHashes() {
        for (file in OcrModelPack.entries.flatMap { OcrModelManifest.files(it).all }) {
            assertTrue(file.url, Regex("https://huggingface\\.co/[^/]+/[^/]+/resolve/[0-9a-f]{40}/.+\\.onnx").matches(file.url))
            assertTrue(Regex("[0-9a-f]{64}").matches(file.sha256))
        }
        assertEquals(31_039_890, OcrModelManifest.files(OcrModelPack.Standard).bytes)
        assertFalse(OcrModelPack.Standard.engineIdentifier == OcrModelPack.Manga.engineIdentifier)
    }

    private suspend fun TestScope.installed(): OcrModelStore = store().also { store ->
        OcrModelPack.entries.forEach(store::download)
        advanceUntilIdle()
    }

    private fun TestScope.store() = OcrModelStore(
        directory = directory,
        transport = { url, offset ->
            val name = served.getValue(url)
            requests += name
            gate?.await()
            val bytes = contents.getValue(name).toByteArray().also { if (corrupt) it[0] = 'x'.code.toByte() }
            val body: InputStream = bytes.inputStream(offset.toInt(), bytes.size - offset.toInt())
            SasayakiDownloadResponse(body, bytes.size - offset, offset, bytes.size.toLong())
        },
        scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler)),
        ioDispatcher = StandardTestDispatcher(testScheduler),
        packFiles = { if (it == OcrModelPack.Standard) standard else manga },
        createEngine = { pack, _, _ -> FakeEngine(pack.engineIdentifier).also { engines += it } },
    ).also { advanceUntilIdle() }

    private fun OcrModelStore.state(pack: OcrModelPack) = states.value.getValue(pack)

    private fun OcrModelState.Failed.resource() = ((message as UiText.Joined).parts.first() as UiText.Resource).id

    private fun file(name: String, content: String) = SasayakiModelFile(
        name, "https://example.org/$name", content.length.toLong(),
        MessageDigest.getInstance("SHA-256").digest(content.toByteArray()).joinToString("") { "%02x".format(it) },
    )

    private class FakeEngine(override val identifier: String) : OcrEngine {
        var releases = 0
        override suspend fun recognize(bitmap: Bitmap): List<OcrLine> = emptyList()
        override suspend fun release() { releases++ }
    }
}
