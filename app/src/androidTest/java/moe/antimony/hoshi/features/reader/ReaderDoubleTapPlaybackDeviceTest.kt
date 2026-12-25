package moe.antimony.hoshi.features.reader

import android.content.Intent
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.activity.compose.setContent
import androidx.annotation.OptIn
import androidx.compose.runtime.CompositionLocalProvider
import androidx.media3.common.util.UnstableApi
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import moe.antimony.hoshi.LocalHoshiUiDependencies
import moe.antimony.hoshi.MainActivity
import moe.antimony.hoshi.dictionary.DictionaryType
import moe.antimony.hoshi.epub.EpubBook
import moe.antimony.hoshi.epub.EpubChapter
import moe.antimony.hoshi.epub.EpubResource
import moe.antimony.hoshi.epub.SasayakiMatch
import moe.antimony.hoshi.epub.SasayakiMatchData
import moe.antimony.hoshi.epub.SasayakiPlaybackData
import moe.antimony.hoshi.features.dictionary.OpenDictionaryLookupAction
import moe.antimony.hoshi.features.sasayaki.SasayakiPlaybackService
import moe.antimony.hoshi.ui.theme.HoshiReaderTheme
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The full reader with real popups and Media3 playback. Uses a scratch book, silent audio and a dictionary it removes. */
@OptIn(UnstableApi::class)
class ReaderDoubleTapPlaybackDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private lateinit var web: HoshiReaderWebView
    private lateinit var activity: MainActivity

    @Test fun paginated() = exercise(ReaderSettings(verticalWriting = false))
    @Test fun continuous() = exercise(ReaderSettings(verticalWriting = false, viewMode = ReaderViewMode.Continuous))

    private fun exercise(settings: ReaderSettings) {
        val root = File(context.cacheDir, "double-tap-${System.nanoTime()}").apply { mkdirs() }
        writeSilence(File(root, "Sasayaki/fixture.wav"), seconds = 60)
        val lines = listOf("春の夜月が窓を照らす", "静かな朝だった", "海辺の町へ行く")
        var start = 0
        val matches = lines.mapIndexed { index, text ->
            SasayakiMatch("c$index", index * 20.0, index * 20.0 + 19, text, 0, start, text.length).also { start += text.length }
        }
        // The popup under the first line must leave the third line uncovered.
        val html = "<!doctype html><html><head></head><body>" +
            lines.joinToString("") { "<p style='margin:0 0 38vh'>$it</p>" } + "</body></html>"
        val book = EpubBook("Double tap", chapters = listOf(EpubChapter("0", "0.html", "text/html", html)),
            resources = mapOf("0.html" to EpubResource("text/html", html.toByteArray())))
        val intent = Intent(context, MainActivity::class.java).setAction(OpenDictionaryLookupAction)
        ActivityScenario.launch<MainActivity>(intent).use { scenario ->
            scenario.onActivity { activity = it }
            val dependencies = activity.uiDependencies
            try {
                runBlocking {
                    dependencies.bookRepository.saveSasayakiMatch(root, SasayakiMatchData(matches, 0))
                    dependencies.bookRepository.saveSasayakiPlayback(root, SasayakiPlaybackData(0.0, audioFileName = "fixture.wav"))
                    dependencies.dictionaryRepository.importDictionary(dictionary().inputStream())
                }
                scenario.onActivity {
                    it.setContent {
                        CompositionLocalProvider(LocalHoshiUiDependencies provides it.uiDependencies) {
                            HoshiReaderTheme {
                                ReaderWebView(root.name, book, bookRoot = root, readerSettings = settings, onClose = {})
                            }
                        }
                    }
                }
                await("reader") {
                    main { find(activity.window.decorView)?.also { web = it }?.let { it.alpha == 1f && it.tag != null } == true }
                }
                SystemClock.sleep(1_500)
                // The host reuses one root shell. Its popup id is empty while it is idle.
                js("""window.shown = 0; new MutationObserver(list => list.forEach(m => {
                    if (!m.oldValue && m.target.dataset.popupId) window.shown++;
                })).observe(document.documentElement, {attributes: true, attributeOldValue: true,
                    attributeFilter: ['data-popup-id'], subtree: true})""")
                val session = dependencies.sasayakiPlaybackServiceRuntime
                fun position() = main { session.currentSession()?.player?.takeIf { it.isPlaying }?.currentPosition ?: -1L }

                doubleTap(point(1))
                await("playback from the second line") { position() in 20_000L..27_000L }
                SystemClock.sleep(600)
                assertEquals("No popup may flash", "0", js("window.shown"))

                tap(point(0))
                await("popup") { openPopups() == "1" }
                await("lookup pause") { position() == -1L }
                SystemClock.sleep(300)
                doubleTap(point(2))
                await("playback from the third line") { position() in 40_000L..47_000L }
                await("popup closed") { openPopups() == "0" }
                SystemClock.sleep(1_000)
                assertTrue("Playback stays at the new line: ${position()}", position() in 40_500L..50_000L)
                assertEquals("Only the single tap opened a popup", "1", js("window.shown"))
            } finally {
                scenario.onActivity { it.setContent {} }
                context.stopService(Intent(context, SasayakiPlaybackService::class.java))
                dependencies.dictionaryRepository.deleteDictionary(DictionaryType.Term, DICTIONARY)
                root.deleteRecursively()
            }
        }
    }

    private fun dictionary(): ByteArray = ByteArrayOutputStream().also { bytes ->
        ZipOutputStream(bytes).use { output ->
            output.putNextEntry(ZipEntry("index.json"))
            output.write("""{"title":"$DICTIONARY","revision":"1","format":3}""".toByteArray())
            output.closeEntry()
            output.putNextEntry(ZipEntry("term_bank_1.json"))
            output.write(listOf("月", "朝", "町", "窓", "照らす").joinToString(",", "[", "]") {
                """["$it","","","",0,["fixture"],1,""]"""
            }.toByteArray())
            output.closeEntry()
        }
    }.toByteArray()

    private fun writeSilence(file: File, seconds: Int) {
        val bytes = 16_000 * seconds * 2
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray()).putInt(36 + bytes).put("WAVEfmt ".toByteArray()).putInt(16)
        header.putShort(1).putShort(1).putInt(16_000).putInt(32_000).putShort(2).putShort(16)
        header.put("data".toByteArray()).putInt(bytes)
        file.parentFile!!.mkdirs()
        file.outputStream().use { it.write(header.array()); it.write(ByteArray(bytes)) }
    }

    private fun find(view: View): HoshiReaderWebView? = view as? HoshiReaderWebView
        ?: (view as? ViewGroup)?.let { group -> (0 until group.childCount).firstNotNullOfOrNull { find(group.getChildAt(it)) } }

    /** The dictionary word at the fourth character of each line. */
    private fun point(line: Int): Pair<Float, Float> {
        val css = JSONArray(js("""(() => {
            const range = document.createRange();
            const walker = document.createTreeWalker(document.querySelectorAll('p')[$line], NodeFilter.SHOW_TEXT);
            let node, remaining = 3;
            while ((node = walker.nextNode()) && remaining >= node.length) remaining -= node.length;
            range.setStart(node, remaining); range.setEnd(node, remaining + 1);
            const rect = range.getBoundingClientRect();
            return [rect.x + rect.width / 2, rect.y + rect.height / 2, innerWidth];
        })()"""))
        return main {
            val location = IntArray(2).also(web::getLocationOnScreen)
            val scale = web.width / css.getDouble(2)
            location[0] + (css.getDouble(0) * scale).toFloat() to location[1] + (css.getDouble(1) * scale).toFloat()
        }
    }

    private fun openPopups() = js("[...document.querySelectorAll('.hoshi-reader-popup-shell')].filter(it => it.dataset.popupId).length")

    private fun doubleTap(point: Pair<Float, Float>) {
        tap(point)
        SystemClock.sleep(90)
        tap(point)
    }

    private fun tap(point: Pair<Float, Float>) {
        val down = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, point.first, point.second, 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            try {
                assertTrue(instrumentation.uiAutomation.injectInputEvent(event, true))
            } finally { event.recycle() }
            if (action == MotionEvent.ACTION_DOWN) SystemClock.sleep(40)
        }
    }

    private fun await(label: String, check: () -> Boolean) {
        val until = SystemClock.uptimeMillis() + 12_000
        while (!check()) {
            assertTrue("Timed out waiting for $label", SystemClock.uptimeMillis() < until)
            SystemClock.sleep(25)
        }
    }

    private fun <T> main(task: () -> T): T {
        var result: Result<T>? = null
        instrumentation.runOnMainSync { result = runCatching(task) }
        return result!!.getOrThrow()
    }

    private fun js(script: String): String {
        val latch = CountDownLatch(1)
        var result = ""
        main { web.evaluateJavascript(script) { result = it.orEmpty(); latch.countDown() } }
        assertTrue(latch.await(3, TimeUnit.SECONDS))
        return result
    }

    private companion object {
        const val DICTIONARY = "Double tap fixture"
    }
}
