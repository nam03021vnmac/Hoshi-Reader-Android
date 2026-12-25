package moe.antimony.hoshi.features.pdf.reader

import android.graphics.Bitmap
import android.graphics.Rect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.isActive
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import moe.antimony.hoshi.epub.BookEntry
import moe.antimony.hoshi.epub.BookMetadata
import moe.antimony.hoshi.epub.ReadingSessions
import moe.antimony.hoshi.features.pdf.engine.PdfOutlineEntry
import moe.antimony.hoshi.features.pdf.engine.PdfPageSize
import moe.antimony.hoshi.features.pdf.text.PdfInfo
import moe.antimony.hoshi.features.pdf.text.PdfOcrMode
import moe.antimony.hoshi.features.pdf.text.PdfPageTextSource
import moe.antimony.hoshi.features.pdf.text.PdfRect
import moe.antimony.hoshi.features.pdf.text.PdfTestPage
import moe.antimony.hoshi.features.pdf.text.PdfTextLayer
import moe.antimony.hoshi.features.pdf.text.PdfTextLayerProvider
import moe.antimony.hoshi.features.pdf.text.PdfTextLayerStore
import moe.antimony.hoshi.features.pdf.text.PdfTextRecognizer
import moe.antimony.hoshi.features.reader.ReaderStatisticsClock
import moe.antimony.hoshi.features.reader.ReaderStatisticsTracker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class PdfReaderSessionTest {
    @get:Rule val temporary = TemporaryFolder()

    /** Pages of a vertical column with 10 characters. */
    private inner class Fixture(test: TestScope, page: Int = 0, tracked: Boolean = true) {
        val saves = mutableListOf<Pair<Int, ReadingSessions?>>()
        var documentClosed = false
        var gate: CompletableDeferred<Unit>? = null
        private val dispatcher = StandardTestDispatcher(test.testScheduler)
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val source = object : PdfPageTextSource {
            override suspend fun embeddedText(pageIndex: Int): PdfTextLayer {
                gate?.await()
                return PdfTestPage().vertical("吾輩は猫である。名前", right = 380f, top = 560f).layer().copy(pageIndex = pageIndex)
            }
            override suspend fun pageBounds(pageIndex: Int) = PdfRect(0f, 0f, 400f, 600f)
            override suspend fun recognize(pageIndex: Int, recognizer: PdfTextRecognizer) = error("There's no recognizer")
        }
        private val textLayers = PdfTextLayerProvider(scope, source, PdfTextLayerStore(temporary.root), dispatcher, PdfInfo(20))
        private val models = PdfOcrModels(flowOf(PdfOcrMode.Off), flowOf(emptyMap())) { error("There's no recognizer") }
        val session = PdfReaderSession(
            initialEntry = BookEntry(temporary.root, BookMetadata(id = "a", title = "Book", lastAccess = 0.0, pdf = "a.pdf")),
            document = object : PdfReaderDocument {
                override val pageCount = 20
                override fun render(tile: PdfTile, bitmap: Bitmap, region: Rect) = true
                override fun outline() = listOf(PdfOutlineEntry("One", 0, 0))
                override fun close() { documentClosed = true }
            },
            sizes = List(20) { PdfPageSize(400f, 600f) },
            textLayers = textLayers,
            ocr = PdfReaderOcr(textLayers, models, scope),
            upscaling = PdfReaderUpscaling(enabled = false, 20, scope, open = { _, _ -> error("It's off") }) {},
            initialPage = page,
            tracker = if (tracked) ReaderStatisticsTracker(emptyMap(), clock = object : ReaderStatisticsClock {
                override fun currentTimeMillis() = 1_700_000_000_000 + test.testScheduler.currentTime
            }) else null,
            saver = { index, statistics -> saves += index to statistics },
            scope = scope,
            dispatcher = dispatcher,
        )
    }

    private fun characters(fixture: Fixture) = fixture.session.statistics!!.session.charactersRead

    // Middle of 猫, the fourth character
    private val cat = PdfPageTap(0, 370f, 490f)

    private suspend fun PdfReaderSession.scan(tap: PdfPageTap) = scan(tap, 16, scanNonJapaneseText = true, language = "ja")

    @Test fun turnedPagesCountAndJumpsDoNot() = runTest {
        val fixture = Fixture(this)
        val session = fixture.session
        session.start(PdfStatisticsOptions(autostartOnOpen = true), prefetch = 2)
        advanceTimeBy(1_000)
        session.pageChanged(1, jumped = false)
        advanceTimeBy(1_000)
        assertEquals(10, characters(fixture))
        session.pageChanged(3, jumped = false)
        advanceTimeBy(1_000)
        assertEquals("Fast scrolling skips reports", 30, characters(fixture))
        session.pageChanged(2, jumped = false)
        advanceTimeBy(1_000)
        assertEquals("Going back takes them away", 20, characters(fixture))
        session.pageChanged(4, jumped = true)
        session.pageChanged(15, jumped = false)
        advanceTimeBy(1_000)
        assertEquals(20, characters(fixture))
        assertTrue(fixture.session.statistics!!.session.readingTime >= 4)
        fixture.scope.coroutineContext[Job]!!.cancel()
    }

    @Test fun trackingStartsWithTheFirstTurnedPageWhenSetUpSo() = runTest {
        val fixture = Fixture(this)
        fixture.session.start(PdfStatisticsOptions(autostartOnPageTurn = true), prefetch = 1)
        runCurrent()
        assertFalse(fixture.session.statistics!!.isTracking)
        fixture.session.pageChanged(9, jumped = true)
        assertFalse(fixture.session.statistics!!.isTracking)
        fixture.session.pageChanged(10, jumped = false)
        assertTrue(fixture.session.statistics!!.isTracking)
        assertEquals(0, characters(fixture))
        // Leaving the app pauses it, and coming back goes on
        fixture.session.pause()
        assertFalse(fixture.session.statistics!!.isTracking)
        fixture.session.resume()
        assertTrue(fixture.session.statistics!!.isTracking)
        fixture.scope.coroutineContext[Job]!!.cancel()
    }

    @Test fun thePlaceIsSavedOnceTheReaderStaysOnAPage() = runTest {
        val fixture = Fixture(this, page = 99, tracked = false)
        assertEquals("A shorter file has replaced the book", 19, fixture.session.page)
        fixture.session.pageChanged(18, jumped = false)
        advanceTimeBy(300)
        fixture.session.pageChanged(17, jumped = false)
        advanceTimeBy(499)
        assertTrue(fixture.saves.isEmpty())
        advanceTimeBy(2)
        assertEquals(listOf<Pair<Int, ReadingSessions?>>(17 to null), fixture.saves)
        fixture.scope.coroutineContext[Job]!!.cancel()
    }

    @Test fun aTapSelectsAWordAndTheSameTapClearsIt() = runTest {
        val fixture = Fixture(this)
        val session = fixture.session
        val scan = session.scan(cat)!!
        assertEquals("猫である", scan.result.text)
        assertEquals(3, scan.result.clozeOffset)
        session.select(scan, 1)
        assertEquals(PdfHighlight(0, listOf(PdfRect(360f, 480f, 380f, 500f))), session.highlight)
        session.select(scan, 2)
        assertEquals(40f, session.highlight!!.rects.single().height, 0.01f)
        assertNull(session.scan(cat))
        assertNull(session.highlight)
        assertNotNull(session.scan(cat))
        assertNull(session.scan(PdfPageTap(0, 100f, 100f)))
        fixture.scope.coroutineContext[Job]!!.cancel()
    }

    @Test fun aLaterTapOrPageTurnReplacesAWaitingOne() = runTest {
        val fixture = Fixture(this)
        val session = fixture.session
        fixture.gate = CompletableDeferred()
        val first = async { runCatching { session.scan(cat) } }
        advanceTimeBy(200)
        assertTrue(session.isLoadingText)
        val second = async { runCatching { session.scan(cat) } }
        runCurrent()
        assertFalse(session.isLoadingText)
        fixture.gate!!.complete(Unit)
        runCurrent()
        assertTrue(first.await().exceptionOrNull() is CancellationException)
        assertNotNull(second.await().getOrThrow())

        fixture.gate = CompletableDeferred()
        val third = async { runCatching { session.scan(cat.copy(page = 5)) } }
        runCurrent()
        session.pageChanged(1, jumped = false)
        fixture.gate!!.complete(Unit)
        runCurrent()
        assertTrue(third.await().exceptionOrNull() is CancellationException)
        fixture.scope.coroutineContext[Job]!!.cancel()
    }

    @Test fun closingSavesStopsEverythingAndThenClosesTheDocument() = runTest {
        val fixture = Fixture(this)
        val session = fixture.session
        session.start(PdfStatisticsOptions(autostartOnOpen = true), prefetch = 5)
        runCurrent()
        session.pageChanged(1, jumped = false)
        advanceTimeBy(100)
        var release: (suspend () -> Unit)? = null
        session.close { release = it }
        assertEquals(1, fixture.saves.last().first)
        assertEquals(10, fixture.saves.last().second!!.values.single().value!!.charactersRead)
        assertFalse(fixture.scope.isActive)
        assertFalse(fixture.documentClosed)
        release!!()
        assertTrue(fixture.documentClosed)
        assertNotNull(PdfTextLayerStore(temporary.root).loadInfo())
        val saves = fixture.saves.size
        session.pageChanged(5, jumped = false)
        session.save()
        session.close { error("It's closed already") }
        assertEquals(saves, fixture.saves.size)
        assertEquals(1, session.page)
    }
}
