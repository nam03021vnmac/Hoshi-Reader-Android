package moe.antimony.hoshi.features.pdf.reader

import android.graphics.Bitmap
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import moe.antimony.hoshi.features.pdf.ocr.OcrModelPack
import moe.antimony.hoshi.features.pdf.ocr.OcrModelState
import moe.antimony.hoshi.features.pdf.text.PdfInfo
import moe.antimony.hoshi.features.pdf.text.PdfOcrMode
import moe.antimony.hoshi.features.pdf.text.PdfPageTextSource
import moe.antimony.hoshi.features.pdf.text.PdfRect
import moe.antimony.hoshi.features.pdf.text.PdfTextLayer
import moe.antimony.hoshi.features.pdf.text.PdfTextLayerProvider
import moe.antimony.hoshi.features.pdf.text.PdfTextLayerStore
import moe.antimony.hoshi.features.pdf.text.PdfTextRecognizer
import moe.antimony.hoshi.features.pdf.text.PdfTextSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class PdfReaderOcrTest {
    @get:Rule val temporary = TemporaryFolder()

    /** A scanned book of four pages. */
    private inner class Fixture(test: TestScope, vararg installed: OcrModelPack) {
        private val dispatcher = StandardTestDispatcher(test.testScheduler)
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val states = MutableStateFlow(OcrModelPack.entries.associateWith { if (it in installed) OcrModelState.Installed else missing })
        val recognized = mutableListOf<Pair<Int, String>>()
        var gate: CompletableDeferred<Unit>? = null
        var failure: Exception? = null
        var changes = 0
        val textLayers = PdfTextLayerProvider(scope, object : PdfPageTextSource {
            override suspend fun embeddedText(pageIndex: Int): PdfTextLayer? = null
            override suspend fun pageBounds(pageIndex: Int) = PdfRect(0f, 0f, 400f, 600f)
            override suspend fun recognize(pageIndex: Int, recognizer: PdfTextRecognizer): PdfTextLayer {
                gate?.await()
                failure?.let { throw it }
                recognized += pageIndex to recognizer.identifier
                return PdfTextLayer(pageIndex = pageIndex, source = PdfTextSource.Ocr, engine = recognizer.identifier, lines = emptyList())
            }
        }, PdfTextLayerStore(temporary.root), dispatcher, PdfInfo(4))
        private val models = PdfOcrModels(MutableStateFlow(PdfOcrMode.Auto), states) { pack -> Recognizer(pack.engineIdentifier) }
        val ocr = PdfReaderOcr(textLayers, models, scope).also { it.start { changes++ } }
    }

    private data class Recognizer(override val identifier: String) : PdfTextRecognizer {
        override suspend fun recognize(bitmap: Bitmap) = error("The source fakes it")
    }

    private val missing = OcrModelState.NotInstalled(31)
    private val standard = OcrModelPack.Standard.engineIdentifier
    private val manga = OcrModelPack.Manga.engineIdentifier

    @Test fun aMissingModelIsOfferedOnceAndUsedWhenItArrives() = runTest {
        val fixture = Fixture(this)
        advanceUntilIdle()
        assertNull("Nothing asks before it's needed", fixture.ocr.missingPack)
        assertTrue(fixture.ocr.offerModel())
        assertEquals(OcrModelPack.Standard, fixture.ocr.missingPack)
        fixture.states.value += OcrModelPack.Standard to OcrModelState.Downloading(0.5f)
        advanceUntilIdle()
        assertNotNull(fixture.ocr.missingPack)
        val changes = fixture.changes
        fixture.states.value += OcrModelPack.Standard to OcrModelState.Installed
        advanceUntilIdle()
        assertNull(fixture.ocr.missingPack)
        assertEquals(changes + 1, fixture.changes)
        assertEquals(standard, fixture.textLayers.layer(0).engine)
        assertFalse(fixture.ocr.offerModel())
        fixture.scope.cancel()
    }

    @Test fun mangaBooksUseTheirOwnModelAndRecognizeAgain() = runTest {
        val fixture = Fixture(this, OcrModelPack.Standard)
        advanceUntilIdle()
        fixture.textLayers.layer(0)
        fixture.ocr.useMangaModel(true)
        advanceUntilIdle()
        assertEquals(OcrModelPack.Manga, fixture.ocr.missingPack)
        assertTrue(PdfTextLayerStore(temporary.root).loadInfo()!!.isManga)
        assertEquals("The other model's result is kept until then", standard, fixture.textLayers.layer(0).engine)
        fixture.states.value += OcrModelPack.Manga to OcrModelState.Installed
        advanceUntilIdle()
        assertEquals(manga, fixture.textLayers.layer(0).engine)
        assertEquals(listOf(0 to standard, 0 to manga), fixture.recognized)
        fixture.scope.cancel()
    }

    @Test fun theWholeBookReportsProgressStopsAndResumes() = runTest {
        val fixture = Fixture(this, OcrModelPack.Standard)
        advanceUntilIdle()
        fixture.textLayers.layer(0)
        fixture.gate = CompletableDeferred()
        fixture.ocr.recognizeWholeBook()
        advanceUntilIdle()
        assertEquals(PdfWholeBookProgress(1, 4), fixture.ocr.wholeBook)
        fixture.ocr.stopWholeBook()
        advanceUntilIdle()
        assertNull(fixture.ocr.wholeBook)
        fixture.gate = null
        fixture.ocr.recognizeWholeBook()
        advanceUntilIdle()
        assertNull(fixture.ocr.wholeBook)
        assertEquals(listOf(0, 1, 2, 3), fixture.recognized.map { it.first })
        fixture.scope.cancel()
    }

    @Test fun requestsWithoutAModelOfferItAndFailuresAreReported() = runTest {
        val fixture = Fixture(this)
        advanceUntilIdle()
        fixture.ocr.recognizeWholeBook()
        advanceUntilIdle()
        assertNotNull(fixture.ocr.missingPack)
        fixture.ocr.dismissOffer()
        fixture.ocr.repeat(1)
        advanceUntilIdle()
        assertNotNull(fixture.ocr.missingPack)
        fixture.states.value += OcrModelPack.Standard to OcrModelState.Installed
        advanceUntilIdle()
        fixture.failure = IOException("broken")
        fixture.ocr.repeat(1)
        advanceUntilIdle()
        assertEquals("broken", fixture.ocr.error?.message)
        assertNull(fixture.ocr.repeatedPage)
        fixture.scope.cancel()
    }
}
