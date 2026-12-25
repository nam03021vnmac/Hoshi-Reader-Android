package moe.antimony.hoshi.features.reader

import android.app.Instrumentation
import android.graphics.Rect
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import moe.antimony.hoshi.content.ContentLanguageProfile
import moe.antimony.hoshi.epub.EpubBook
import moe.antimony.hoshi.epub.EpubChapter
import moe.antimony.hoshi.epub.EpubResource
import moe.antimony.hoshi.features.audio.AudioRequestHandler
import moe.antimony.hoshi.features.audio.LocalAudioRepository
import moe.antimony.hoshi.features.audio.RemoteWordAudioRepository
import moe.antimony.hoshi.features.dictionary.DictionaryImageRequestHandler
import moe.antimony.hoshi.features.dictionary.LookupPopupAssets
import moe.antimony.hoshi.ui.theme.HoshiReaderTheme
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Injected touchscreen taps on the production chapter WebView. The generated book lives in a scratch folder. */
class ReaderDoubleTapWebViewTest {
    @get:Rule val compose = createComposeRule()
    @get:Rule val temp = TemporaryFolder()
    private val instrumentation: Instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private lateinit var state: ReaderWebViewStateHolder
    private lateinit var web: HoshiReaderWebView
    private var enabled by mutableStateOf(true)

    private data class Event(val kind: String, val offset: Int, val time: Long)
    private val events = CopyOnWriteArrayList<Event>()
    private var lastUp = 0L

    @Test fun paginated() = check(ReaderSettings(verticalWriting = false))
    @Test fun paginatedVertical() = check(ReaderSettings(verticalWriting = true))
    @Test fun continuous() = check(ReaderSettings(verticalWriting = false, viewMode = ReaderViewMode.Continuous))
    @Test fun paragraph() = check(ReaderSettings(verticalWriting = false, paragraphMode = true))

    private fun check(settings: ReaderSettings) {
        open(settings)
        val cue = point(2)
        val plain = point(12)

        tap(cue)
        val single = await(1).last()
        assertEquals("lookup", single.kind)
        assertEquals(2, single.offset)
        assertTrue("Cue lookup waited ${single.time - lastUp} ms", single.time - lastUp >= 230)

        events.clear()
        clearSelection()
        tap(cue)
        SystemClock.sleep(90)
        tap(cue)
        assertEquals(listOf("seek" to 2), await(1).map { it.kind to it.offset })
        SystemClock.sleep(500)
        assertEquals("No lookup before or after the seek", listOf("seek"), events.map { it.kind })

        events.clear()
        clearSelection()
        tap(plain)
        val immediate = await(1).single()
        assertEquals("lookup", immediate.kind)
        assertTrue("Text without a cue waited ${immediate.time - lastUp} ms", immediate.time - lastUp < 200)

        SystemClock.sleep(400)
        events.clear()
        clearSelection()
        tap(cue)
        SystemClock.sleep(450)
        tap(cue)
        SystemClock.sleep(500)
        assertEquals("Slow taps stay single taps", 0, events.count { it.kind == "seek" })

        compose.runOnUiThread { enabled = false }
        compose.waitForIdle()
        events.clear()
        clearSelection()
        tap(cue)
        val disabled = await(1).single()
        assertEquals("lookup", disabled.kind)
        assertTrue("Disabled setting waited ${disabled.time - lastUp} ms", disabled.time - lastUp < 200)
    }

    private fun open(settings: ReaderSettings) {
        // One sentence stays on one page in every mode. Without punctuation, raw and countable offsets agree.
        // The padding keeps touches clear of the status bar.
        val body = "<p style='padding-top:6em'>春の夜月が窓を照らす静かな朝だった</p>"
        val html = "<!doctype html><html><head></head><body>$body</body></html>"
        val book = EpubBook("Taps", chapters = listOf(EpubChapter("0", "0.html", "text/html", html)),
            resources = mapOf("0.html" to EpubResource("text/html", html.toByteArray())))
        val fonts = ReaderFontManager(temp.root)
        val popup = ReaderLookupPopupResourceHandler(context, LookupPopupAssets.load(context), fonts,
            AudioRequestHandler(LocalAudioRepository(temp.root),
                RemoteWordAudioRepository({ _, _ -> error("No network") }, Dispatchers.IO)),
            DictionaryImageRequestHandler { _, _ -> null }, { "" })
        val bridge = ReaderLookupPopupBridgeCallbackHolder()
        state = ReaderWebViewStateHolder(settings.copy(selectedFont = ReaderFontManager.publisherFont, fontSize = 24),
            ReaderChapterPosition(0, 0.0))
        fun record(kind: String, offset: Int) { events += Event(kind, offset, SystemClock.uptimeMillis()) }
        compose.setContent {
            HoshiReaderTheme {
                val epoch = state.webViewRestoreEpoch
                ChapterWebView(
                    pageSheet = rememberReaderPageSheet(),
                    book = book, chapterPosition = state.readerPosition.loadPosition, chapterFragment = null,
                    webViewViewportSize = state.webViewViewportSize,
                    onReaderViewportSizeChanged = { state.updateViewportSize(it) },
                    modifier = Modifier.fillMaxSize(),
                    onWebViewReady = { web = it as HoshiReaderWebView; web.keepScreenOn = true },
                    onRendererTerminated = { error("Renderer terminated") },
                    isWebViewRestoring = state.isWebViewRestoring, webViewRestoreEpoch = epoch,
                    isRestoreCurrent = { state.webViewRestoreEpoch == epoch },
                    onRestoreStarted = state::markWebViewRestoring, onRestoreCompleted = state::markWebViewRestored,
                    onSaveBookmark = {}, onContinuousPosition = { _, _, _ -> }, onInternalLink = {},
                    scanNonJapaneseText = true, selectionScanLength = 16,
                    contentLanguageProfile = ContentLanguageProfile.Japanese,
                    readerSettings = state.effectiveSettings, chapterHighlightsJson = null, previewHighlights = { null },
                    chapterSasayakiCuesJson = null, onNavigatePage = { _, _ -> false }, onPageCuesReady = {},
                    sasayakiTextColor = 0xff000000, sasayakiBackgroundColor = 0xffffffff,
                    onTextSelected = { selection, _ -> record("lookup", selection.normalizedOffset ?: -1) },
                    onClearLookupPopup = {}, onReaderTapOutside = { record("blank", -1) },
                    // The cue covers the first ten characters.
                    doubleTapSeek = {
                        ReaderDoubleTapSeek({ it.normalizedOffset < 10 }, { record("seek", it.normalizedOffset) }).takeIf { enabled }
                    },
                    onReaderInteraction = {}, onImageTapped = {}, onHighlightChanged = { _, _, _ -> },
                    readerPopupBridgeHolder = bridge, readerPopupResourceHandler = popup, readerPopupFrames = emptyList(),
                    fontManager = fonts, chromeBackdrop = { ReaderChromeBackdrop(0, 0, false) }, systemDark = false,
                )
            }
        }
        compose.waitUntil(10_000) { compose.runOnUiThread { ::web.isInitialized && !state.isWebViewRestoring && web.alpha == 1f } }
        compose.waitForIdle()
        SystemClock.sleep(300)
    }

    /** Screen position of a character center. */
    private fun point(offset: Int): Pair<Float, Float> {
        val css = JSONArray(js("""(() => {
            const walker = document.createTreeWalker(document.querySelector('p'), NodeFilter.SHOW_TEXT);
            const range = document.createRange();
            const node = walker.nextNode();
            range.setStart(node, $offset); range.setEnd(node, ${offset + 1});
            const rect = range.getBoundingClientRect();
            return [rect.x + rect.width / 2, rect.y + rect.height / 2, innerWidth];
        })()"""))
        return compose.runOnUiThread {
            val location = IntArray(2).also(web::getLocationOnScreen)
            val scale = web.width / css.getDouble(2)
            val x = location[0] + (css.getDouble(0) * scale).toFloat()
            val y = location[1] + (css.getDouble(1) * scale).toFloat()
            assertTrue(Rect().also(web::getGlobalVisibleRect).contains(x.toInt(), y.toInt()))
            x to y
        }
    }

    private fun tap(point: Pair<Float, Float>) {
        val down = SystemClock.uptimeMillis()
        inject(down, down, MotionEvent.ACTION_DOWN, point)
        SystemClock.sleep(40)
        lastUp = SystemClock.uptimeMillis()
        inject(down, lastUp, MotionEvent.ACTION_UP, point)
    }

    private fun inject(down: Long, time: Long, action: Int, point: Pair<Float, Float>) {
        val event = MotionEvent.obtain(down, time, action, 1,
            arrayOf(MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_FINGER }),
            arrayOf(MotionEvent.PointerCoords().apply { x = point.first; y = point.second; pressure = 1f; size = 1f }),
            0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
        try {
            assertTrue("Touch injected", instrumentation.uiAutomation.injectInputEvent(event, true))
        } finally { event.recycle() }
    }

    private fun clearSelection() = js("hoshiSelection.clearSelection()")

    private fun await(count: Int): List<Event> {
        val until = SystemClock.uptimeMillis() + 3_000
        while (events.size < count && SystemClock.uptimeMillis() < until) SystemClock.sleep(10)
        assertTrue("Expected $count events, got $events", events.size >= count)
        return events.toList()
    }

    private fun js(script: String): String {
        val latch = CountDownLatch(1)
        var result = ""
        compose.runOnUiThread { web.evaluateJavascript(script) { result = it.orEmpty(); latch.countDown() } }
        assertTrue(latch.await(3, TimeUnit.SECONDS))
        return result
    }
}
