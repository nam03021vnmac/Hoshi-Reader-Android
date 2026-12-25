package moe.antimony.hoshi.features.reader

import android.content.Intent
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.io.File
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
import moe.antimony.hoshi.features.dictionary.OpenDictionaryLookupAction
import moe.antimony.hoshi.ui.theme.HoshiReaderTheme
import org.json.JSONArray
import org.junit.Assert.assertTrue
import org.junit.Test

/** Lookups in the full EPUB reader, nested ones included. Uses a scratch book and a dictionary it removes. */
class ReaderLookupPopupDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private lateinit var web: HoshiReaderWebView
    private lateinit var activity: MainActivity

    @Test fun paginated() = exercise(ReaderSettings(verticalWriting = false))
    @Test fun vertical() = exercise(ReaderSettings(verticalWriting = true))
    @Test fun continuous() = exercise(ReaderSettings(verticalWriting = false, viewMode = ReaderViewMode.Continuous))

    private fun exercise(settings: ReaderSettings) {
        val root = File(context.cacheDir, "lookup-popup-${System.nanoTime()}").apply { mkdirs() }
        val html = "<!doctype html><html><head></head><body><p>春の夜月が窓を照らす</p></body></html>"
        val book = EpubBook("Lookup popup", chapters = listOf(EpubChapter("0", "0.html", "text/html", html)),
            resources = mapOf("0.html" to EpubResource("text/html", html.toByteArray())))
        ActivityScenario.launch<MainActivity>(Intent(context, MainActivity::class.java).setAction(OpenDictionaryLookupAction)).use { scenario ->
            scenario.onActivity { activity = it }
            val dictionaries = activity.uiDependencies.dictionaryRepository
            try {
                runBlocking { dictionaries.importDictionary(dictionary().inputStream()) }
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

                tap(textPoint("月"))
                await("popup") { openPopups() == 1 }
                await("entry") { point(textScript("朝日")) != null }
                SystemClock.sleep(500)
                tap(textPoint("朝日"))
                await("popup of a word in the popup") { openPopups() == 2 }

                // Twice, as a tap closes the popup in front first where they overlap the text
                val outside = checkNotNull(point("[innerWidth - 3, innerHeight - 3, innerWidth]"))
                tap(outside)
                SystemClock.sleep(600)
                if (openPopups() > 0) tap(outside)
                await("popups closed") { openPopups() == 0 }

                tap(textPoint("窓"))
                await("popup of another word") { openPopups() == 1 }
            } finally {
                scenario.onActivity { it.setContent {} }
                dictionaries.deleteDictionary(DictionaryType.Term, DICTIONARY)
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
            output.write(listOf("月", "窓", "朝日").joinToString(",", "[", "]") { """["$it","","","",0,["see 朝日"],1,""]""" }.toByteArray())
            output.closeEntry()
        }
    }.toByteArray()

    private fun find(view: View): HoshiReaderWebView? = view as? HoshiReaderWebView
        ?: (view as? ViewGroup)?.let { group -> (0 until group.childCount).firstNotNullOfOrNull { find(group.getChildAt(it)) } }

    /** Center of the first character of [text] in the page or, when it isn't there, in a popup. */
    private fun textScript(text: String) = """(() => {
        const search = (root, x, y) => {
            const all = root.querySelectorAll('*');
            for (const element of [root.body ?? root, ...all]) {
                for (const node of element.childNodes) {
                    const at = node.nodeType === 3 ? node.data.indexOf('$text') : -1;
                    if (at < 0) continue;
                    const range = (root.ownerDocument ?? root).createRange();
                    range.setStart(node, at); range.setEnd(node, at + 1);
                    const rect = range.getBoundingClientRect();
                    if (rect.width) return [x + rect.x + rect.width / 2, y + rect.y + rect.height / 2, innerWidth];
                }
                const inner = element.shadowRoot && search(element.shadowRoot, x, y);
                if (inner) return inner;
            }
            for (const frame of root.querySelectorAll('.hoshi-reader-popup-shell iframe')) {
                const rect = frame.getBoundingClientRect();
                const inner = frame.contentDocument && search(frame.contentDocument, rect.x, rect.y);
                if (inner) return inner;
            }
            return null;
        };
        return search(document, 0, 0);
    })()"""

    private fun textPoint(text: String) = checkNotNull(point(textScript(text))) { "$text isn't shown" }

    private fun point(script: String): Pair<Float, Float>? {
        val css = js(script).takeIf { it != "null" }?.let(::JSONArray) ?: return null
        return main {
            val location = IntArray(2).also(web::getLocationOnScreen)
            val scale = web.width / css.getDouble(2)
            location[0] + (css.getDouble(0) * scale).toFloat() to location[1] + (css.getDouble(1) * scale).toFloat()
        }
    }

    private fun openPopups() =
        js("[...document.querySelectorAll('.hoshi-reader-popup-shell')].filter(it => it.dataset.popupId).length").toInt()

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
            SystemClock.sleep(50)
        }
    }

    private fun <T> main(task: () -> T): T {
        var result: Result<T>? = null
        instrumentation.runOnMainSync { result = runCatching(task) }
        return checkNotNull(result).getOrThrow()
    }

    private fun js(script: String): String {
        val latch = CountDownLatch(1)
        var result = ""
        main { web.evaluateJavascript(script) { result = it.orEmpty(); latch.countDown() } }
        assertTrue(latch.await(3, TimeUnit.SECONDS))
        return result
    }

    private companion object {
        const val DICTIONARY = "Lookup popup fixture"
    }
}
