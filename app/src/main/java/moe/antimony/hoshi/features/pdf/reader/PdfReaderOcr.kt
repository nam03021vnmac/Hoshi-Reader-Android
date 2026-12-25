package moe.antimony.hoshi.features.pdf.reader

import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.os.PowerManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import moe.antimony.hoshi.features.pdf.ocr.OcrLine
import moe.antimony.hoshi.features.pdf.ocr.OcrModelPack
import moe.antimony.hoshi.features.pdf.ocr.OcrModelState
import moe.antimony.hoshi.features.pdf.ocr.OcrModelStore
import moe.antimony.hoshi.features.pdf.text.PdfInfo
import moe.antimony.hoshi.features.pdf.text.PdfOcrConfiguration
import moe.antimony.hoshi.features.pdf.text.PdfOcrMode
import moe.antimony.hoshi.features.pdf.text.PdfRecognizerMissingException
import moe.antimony.hoshi.features.pdf.text.PdfTextLayerProvider
import moe.antimony.hoshi.features.pdf.text.PdfTextRecognizer

/** Equal for the same pack, whose engine is only loaded when a page needs it. */
internal data class OcrPackRecognizer(private val store: OcrModelStore, private val pack: OcrModelPack) : PdfTextRecognizer {
    override val identifier: String get() = pack.engineIdentifier

    // There's no engine if the files turn out damaged, which the store reports in its states
    override suspend fun recognize(bitmap: Bitmap): List<OcrLine> =
        (store.engine(pack) ?: throw PdfRecognizerMissingException()).recognize(bitmap)
}

/** Manga books use the manga pack, everything else the standard one. */
internal val PdfInfo.ocrPack: OcrModelPack get() = ocrPack(isManga)

private fun ocrPack(isManga: Boolean) = if (isManga) OcrModelPack.Manga else OcrModelPack.Standard

/** What decides how pages are recognized, apart from the book's own choices. */
internal class PdfOcrModels(
    private val modes: Flow<PdfOcrMode>,
    private val states: Flow<Map<OcrModelPack, OcrModelState>>,
    private val recognizer: (OcrModelPack) -> PdfTextRecognizer,
) {
    /** Starts once it's known whether the pack is installed. */
    fun configurations(packs: Flow<OcrModelPack>): Flow<PdfOcrConfiguration> = combine(modes, states, packs) { mode, states, pack ->
        val state = states[pack] ?: OcrModelState.Checking
        if (state == OcrModelState.Checking) return@combine null
        PdfOcrConfiguration(
            mode = mode,
            recognizer = if (mode != PdfOcrMode.Off && state == OcrModelState.Installed) recognizer(pack) else null,
            engineIdentifier = pack.engineIdentifier,
        )
    }.filterNotNull().distinctUntilChanged()
}

internal data class PdfWholeBookProgress(val done: Int, val total: Int)

/** Text recognition in one open book: its choices, the missing model and the work the reader asks for. */
internal class PdfReaderOcr(
    private val textLayers: PdfTextLayerProvider,
    private val models: PdfOcrModels,
    private val scope: CoroutineScope,
    /** Holds back the whole book while the device is too hot. */
    private val waitUntilCool: suspend () -> Unit = {},
) {
    var isForced by mutableStateOf(textLayers.info.forceOCR)
        private set
    var isManga by mutableStateOf(textLayers.info.isManga)
        private set

    /** The model to offer for download. */
    var missingPack by mutableStateOf<OcrModelPack?>(null)
        private set

    /** The page being recognized again on request. */
    var repeatedPage by mutableStateOf<Int?>(null)
        private set
    var wholeBook by mutableStateOf<PdfWholeBookProgress?>(null)
        private set
    var error by mutableStateOf<Throwable?>(null)

    private val packs = MutableStateFlow(textLayers.info.ocrPack)
    private var offered = false
    private var wholeBookJob: Job? = null
    private var onChanged: () -> Unit = {}

    /** Told when recognizing the whole book starts and ends. */
    var onWholeBookRunning: (Boolean) -> Unit = {}

    /** Follows the settings and finished downloads. [onChanged] prepares the pages around the current one again. */
    fun start(onChanged: () -> Unit) {
        this.onChanged = onChanged
        scope.launch {
            models.configurations(packs).collect { configuration ->
                textLayers.configure(configuration)
                if (configuration.recognizer != null) missingPack = null
                onChanged()
            }
        }
    }

    fun force(value: Boolean) {
        isForced = value
        scope.launch {
            textLayers.updateInfo { it.copy(forceOCR = value) }
            onChanged()
            if (value) offerIfMissing()
        }
    }

    /** Pages recognized with the other pack are recognized again when they're needed. */
    fun useMangaModel(value: Boolean) {
        isManga = value
        packs.value = ocrPack(value)
        scope.launch {
            textLayers.updateInfo { it.copy(isManga = value) }
            if (value) offerIfMissing()
        }
    }

    private suspend fun offerIfMissing() {
        if (!isInstalled()) missingPack = packs.value
    }

    private suspend fun isInstalled() = models.configurations(packs).first().recognizer != null

    /** After a tap on a page that needs the model. Asked once per reading, returns whether it did. */
    fun offerModel(): Boolean {
        if (offered) return false
        offered = true
        missingPack = packs.value
        return true
    }

    fun dismissOffer() {
        missingPack = null
    }

    fun repeat(page: Int) {
        if (repeatedPage != null) return
        repeatedPage = page
        scope.launch {
            try {
                textLayers.rebuildWithOcr(page)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: PdfRecognizerMissingException) {
                missingPack = packs.value
            } catch (failure: Exception) {
                error = failure
            } finally {
                repeatedPage = null
            }
        }
    }

    /** Recognizes every page that has no usable text yet. */
    fun recognizeWholeBook() {
        if (wholeBook != null) return
        wholeBook = PdfWholeBookProgress(0, textLayers.info.pageCount)
        onWholeBookRunning(true)
        wholeBookJob = scope.launch {
            try {
                textLayers.recognizeAll(waitUntilCool) { done, total -> wholeBook = PdfWholeBookProgress(done, total) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: PdfRecognizerMissingException) {
                missingPack = packs.value
            } catch (failure: Exception) {
                error = failure
            } finally {
                wholeBook = null
                onWholeBookRunning(false)
            }
        }
    }

    fun stopWholeBook() {
        wholeBookJob?.cancel()
    }
}

/** Recognizing a whole book keeps the processor busy for minutes. */
internal suspend fun waitUntilCool(context: Context) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
    val power = context.getSystemService(PowerManager::class.java)
    while (power.currentThermalStatus >= PowerManager.THERMAL_STATUS_SEVERE) delay(COOLING_CHECK_MS)
}

private const val COOLING_CHECK_MS = 5_000L
