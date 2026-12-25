package moe.antimony.hoshi.features.pdf.text

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import moe.antimony.hoshi.features.pdf.ocr.OcrGlyph
import moe.antimony.hoshi.features.pdf.ocr.OcrLine
import moe.antimony.hoshi.features.pdf.ocr.OcrRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class PdfTextLayerProviderTest {
    @get:Rule val temporary = TemporaryFolder()
    private val store by lazy { PdfTextLayerStore(temporary.root) }

    private class Source(private val embeddedPages: Set<Int> = emptySet()) : PdfPageTextSource {
        val recognized = mutableListOf<Int>()
        val read = mutableListOf<Int>()
        var gate: CompletableDeferred<Unit>? = null

        override suspend fun embeddedText(pageIndex: Int): PdfTextLayer? {
            read += pageIndex
            return if (pageIndex in embeddedPages) layer(pageIndex, PdfTextSource.Embedded, "pdfium") else null
        }

        override suspend fun pageBounds(pageIndex: Int) = PdfRect(0f, 0f, 200f, 200f)

        override suspend fun recognize(pageIndex: Int, recognizer: PdfTextRecognizer): PdfTextLayer {
            recognized += pageIndex
            gate?.await()
            return layer(pageIndex, PdfTextSource.Ocr, recognizer.identifier)
        }

        private fun layer(pageIndex: Int, source: PdfTextSource, engine: String) = PdfTextLayer(
            pageIndex = pageIndex, source = source, engine = engine,
            lines = listOf(PdfTextLine(false, glyphs = List(10) { PdfGlyph("字", PdfRect(it * 20f, 0f, it * 20f + 20, 20f)) })),
        )
    }

    private class Recognizer(override val identifier: String) : PdfTextRecognizer {
        override suspend fun recognize(bitmap: android.graphics.Bitmap) = error("The source fakes it")
    }

    private fun ocr(engine: String, installed: Boolean = true, mode: PdfOcrMode = PdfOcrMode.Auto) =
        PdfOcrConfiguration(mode, if (installed) Recognizer(engine) else null, engine)

    private fun TestScope.provider(source: Source, configuration: PdfOcrConfiguration, pages: Int = 20) = PdfTextLayerProvider(
        this, source, store, StandardTestDispatcher(testScheduler), store.loadInfo() ?: PdfInfo(pages), configuration,
    )

    @Test fun decidesPerPageAndCachesRecognizedPagesByEngine() = runTest {
        val source = Source(embeddedPages = setOf(0))
        val provider = provider(source, ocr("a"))
        assertEquals(PdfTextSource.Embedded, provider.layer(0).source)
        assertEquals("a", provider.layer(1).engine)
        assertEquals(listOf(1), source.recognized)
        assertNull(store.loadLayer(0))
        assertNotNull(store.loadLayer(1))
        provider.close()
        assertEquals(listOf(PdfTextSource.Embedded, PdfTextSource.Ocr), store.loadInfo()!!.pageSources.take(2))
        assertEquals(listOf(10, 10, null), store.loadInfo()!!.pageCharacterCounts.take(3))

        val reopened = provider(source, ocr("a"))
        reopened.layer(1)
        assertEquals(listOf(1), source.recognized)
        reopened.configure(ocr("b", installed = false))
        assertEquals("a", reopened.layer(1).engine)
        reopened.configure(ocr("b"))
        assertEquals("b", reopened.layer(1).engine)
        assertEquals(listOf(1, 1), source.recognized)
        reopened.close()
    }

    @Test fun concurrentRequestsShareOneBuildThatSurvivesACancelledCaller() = runTest {
        val source = Source().apply { gate = CompletableDeferred() }
        val provider = provider(source, ocr("a"))
        val first = async { provider.layer(2) }
        val others = List(3) { async { provider.layer(2) } }
        runCurrent()
        first.cancel()
        source.gate!!.complete(Unit)
        assertEquals(1, others.awaitAll().distinct().size)
        assertEquals(listOf(2), source.recognized)
        provider.close()
    }

    @Test fun withoutOcrPagesWithoutTextAreEmptyAndWithoutAModelTheyFail() = runTest {
        val provider = provider(Source(), PdfOcrConfiguration.Off)
        assertEquals(PdfTextSource.Empty, provider.layer(0).source)
        provider.configure(ocr("a", installed = false))
        assertTrue(runCatching { provider.layer(0) }.exceptionOrNull() is PdfRecognizerMissingException)
        assertTrue(runCatching { provider.rebuildWithOcr(0) }.exceptionOrNull() is PdfRecognizerMissingException)
        provider.close()
    }

    @Test fun pagesAreOnlyRecognizedOverTheirOwnTextWhenAsked() = runTest {
        val source = Source(embeddedPages = setOf(0, 1))
        val provider = provider(source, ocr("a"))
        provider.layer(0)
        assertEquals(PdfTextSource.Ocr, provider.rebuildWithOcr(0).source)
        assertEquals(setOf(0), store.loadInfo()!!.ocrPages)
        assertEquals(PdfTextSource.Embedded, provider.layer(1).source)
        provider.updateInfo { it.copy(forceOCR = true) }
        assertEquals(PdfTextSource.Ocr, provider.layer(1).source)
        provider.configure(PdfOcrConfiguration.Off)
        assertEquals(PdfTextSource.Embedded, provider.layer(0).source)
        provider.close()
    }

    @Test fun prefetchGoesForwardFirstAndMemoryIsBounded() = runTest {
        val source = Source()
        val provider = provider(source, ocr("a"))
        provider.prefetch(5, 2)
        advanceUntilIdle()
        assertEquals(listOf(5, 6, 4, 7, 3), source.recognized)
        provider.prefetch(0, 2, forward = false)
        advanceUntilIdle()
        assertEquals(listOf(0, 1, 2), source.recognized.drop(5))
        repeat(20) { provider.layer(it) }
        assertNull(provider.cachedLayer(0))
        assertNotNull(provider.cachedLayer(19))
        provider.close()
    }

    @Test fun pagesGoingByAreNotRecognized() = runTest {
        val source = Source()
        val provider = provider(source, ocr("a"))
        repeat(8) {
            provider.prefetch(it, 1)
            advanceTimeBy(100)
        }
        assertTrue(source.recognized.isEmpty())
        advanceUntilIdle()
        assertEquals(listOf(7, 8, 6), source.recognized)
        provider.close()
    }

    @Test fun aJumpDropsWorkOnThePagesLeftBehind() = runTest {
        val source = Source().apply { gate = CompletableDeferred() }
        val provider = provider(source, ocr("a"))
        provider.prefetch(0, 1)
        advanceTimeBy(400)
        assertEquals(listOf(0), source.recognized)
        provider.prefetch(15, 1)
        advanceTimeBy(400)
        assertEquals(listOf(0, 15), source.recognized)
        source.gate!!.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf(0, 15, 16, 14), source.recognized)
        assertNull(store.loadLayer(0))
        provider.close()
    }

    @Test fun aTurnedPageKeepsTheWorkAlreadyDoneForIt() = runTest {
        val source = Source()
        val provider = provider(source, ocr("a"))
        provider.layer(0)
        source.gate = CompletableDeferred()
        provider.prefetch(0, 1)
        advanceTimeBy(400)
        provider.prefetch(1, 1)
        advanceTimeBy(400)
        source.gate!!.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf(0, 1, 2), source.recognized)
        provider.close()
    }

    @Test fun aTappedPageInterruptsTheWholeBookWhichThenGoesOn() = runTest {
        val source = Source().apply { gate = CompletableDeferred() }
        val provider = provider(source, ocr("a"), pages = 4)
        val book = async { provider.recognizeAll { _, _ -> } }
        runCurrent()
        val tapped = async { provider.layer(3) }
        runCurrent()
        assertEquals(listOf(0, 3), source.recognized)
        source.gate!!.complete(Unit)
        assertEquals(3, tapped.await().pageIndex)
        book.await()
        assertEquals(listOf(0, 3, 0, 1, 2), source.recognized)
        provider.close()
    }

    @Test fun whileHeldOnlyTheCurrentAndTappedPagesAreRecognized() = runTest {
        val source = Source()
        val provider = provider(source, ocr("a"))
        val book = async { provider.recognizeAll { _, _ -> } }
        provider.holdPrefetch(true)
        provider.prefetch(5, 1)
        advanceUntilIdle()
        assertTrue(source.recognized.toString(), 5 in source.recognized && 6 !in source.recognized)
        provider.layer(8)
        val before = source.recognized.size
        advanceUntilIdle()
        assertEquals(before, source.recognized.size)
        provider.holdPrefetch(false)
        advanceUntilIdle()
        assertTrue(book.isCompleted && 6 in source.recognized)
        provider.close()
    }

    @Test fun thePageIsDroppedWhenNobodyWaitsForItAnymore() = runTest {
        val source = Source().apply { gate = CompletableDeferred() }
        val provider = provider(source, ocr("a"))
        val tapped = async { provider.layer(7) }
        runCurrent()
        tapped.cancel()
        runCurrent()
        source.gate!!.complete(Unit)
        advanceUntilIdle()
        assertNull(store.loadLayer(7))
        // The recognizer is free again
        assertEquals(8, provider.layer(8).pageIndex)
        provider.close()
    }

    @Test fun recognizedPixelsBecomePointsFromTheBottomLeftCorner() {
        val glyphs = "吾輩は".mapIndexed { index, character ->
            OcrGlyph(character.toString(), OcrRect(600.0, 100.0 + index * 40, 640.0, 140.0 + index * 40))
        }
        val line = OcrLine(OcrRect(600.0, 100.0, 640.0, 220.0), isVertical = true, text = "吾輩は", confidence = 0.9f, glyphs = glyphs)
        val layer = OcrTextLayerBuilder.layer(listOf(line), scale = 2f, pageHeight = 600f, pageIndex = 3, engine = "a")
        assertEquals(PdfTextSource.Ocr, layer.source)
        assertEquals(PdfRect(300f, 530f, 320f, 550f), layer.lines.single().glyphs.first().rect)
        assertEquals(PdfTextSource.Empty, OcrTextLayerBuilder.layer(emptyList<OcrLine>(), 2f, 600f, 3, "a").source)
    }

    @Test fun countingAlonePrefetchesNoRecognition() = runTest {
        val source = Source(embeddedPages = setOf(1))
        val provider = provider(source, ocr("a"))
        provider.prefetch(0, 0)
        advanceUntilIdle()
        provider.prefetch(1, 0)
        advanceUntilIdle()
        assertTrue(source.recognized.isEmpty())
        assertEquals(10, provider.characterCount(1))
        provider.close()
    }

    @Test fun closingStopsWorkAndSavesWhatIsKnown() = runTest {
        val source = Source(embeddedPages = setOf(0)).apply { gate = CompletableDeferred() }
        val provider = provider(source, ocr("a"))
        provider.layer(0)
        val waiting = async { runCatching { provider.layer(1) } }
        runCurrent()
        provider.close()
        assertTrue(waiting.await().isFailure)
        assertEquals(10, store.loadInfo()!!.pageCharacterCounts[0])
        assertNull(store.loadLayer(1))
        assertFalse(temporary.root.walk().any { it.name.endsWith(".tmp") })
    }

    @Test fun recognizingEverythingReportsProgressAndResumesFromTheCache() = runTest {
        val source = Source(embeddedPages = setOf(1))
        val progress = AtomicInteger()
        val provider = provider(source, ocr("a"), pages = 4)
        provider.layer(2)
        provider.recognizeAll { done, total ->
            assertEquals(4, total)
            assertEquals(progress.incrementAndGet(), done)
        }
        assertEquals(4, progress.get())
        assertEquals(listOf(2, 0, 3), source.recognized)
        provider.close()
    }

    @Test fun damagedOrOutdatedCacheFilesAreIgnored() {
        temporary.root.resolve("textlayer").mkdirs()
        temporary.root.resolve("textlayer/page-00000.json").writeText("{broken")
        temporary.root.resolve("textlayer/page-00001.json").writeText("""{"version":4,"pageIndex":1,"source":"ocr","engine":"ios","lines":[]}""")
        temporary.root.resolve("pdfinfo.json").writeText("""{"pageCount":2,"pageSources":[],"pageCharacterCounts":[]}""")
        assertNull(store.loadLayer(0))
        assertNull(store.loadLayer(1))
        assertNull(store.loadInfo())
    }
}
