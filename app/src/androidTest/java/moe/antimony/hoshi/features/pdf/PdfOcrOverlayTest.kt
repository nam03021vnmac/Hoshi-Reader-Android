package moe.antimony.hoshi.features.pdf

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.click
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import moe.antimony.hoshi.R
import moe.antimony.hoshi.features.pdf.ocr.OcrModelPack
import moe.antimony.hoshi.features.pdf.ocr.OcrModelState
import moe.antimony.hoshi.features.pdf.reader.PdfOcrModelDialog
import moe.antimony.hoshi.features.pdf.reader.PdfOcrProgress
import moe.antimony.hoshi.features.pdf.reader.PdfWholeBookProgress
import moe.antimony.hoshi.ui.UiText
import moe.antimony.hoshi.ui.theme.HoshiReaderTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/** Uses fixed states and records actions, so no model is downloaded. */
class PdfOcrOverlayTest {
    @get:Rule val compose = createComposeRule()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val actions = mutableListOf<String>()

    @Test fun theModelIsOnlyDownloadedOnRequest() {
        var state by mutableStateOf<OcrModelState>(OcrModelState.NotInstalled(31_000_000))
        compose.setContent {
            HoshiReaderTheme {
                PdfOcrModelDialog(
                    OcrModelPack.Standard, state, 31_000_000,
                    onDownload = { actions += "download" }, onCancel = { actions += "cancel" }, onDismiss = { actions += "dismiss" },
                )
            }
        }
        text(R.string.pdf_ocr_model_needed).assertIsDisplayed()
        text(R.string.pdf_ocr_model_later).performClick()
        text(R.string.action_download).performClick()
        state = OcrModelState.Downloading(0.42f)
        text(R.string.ocr_model_downloading_format, 42).assertIsDisplayed()
        text(R.string.pdf_ocr_model_hide).performClick()
        text(R.string.action_cancel).performClick()
        state = OcrModelState.Failed(UiText.Resource(R.string.ocr_model_download_failed), 31_000_000)
        text(R.string.ocr_model_download_failed).assertIsDisplayed()
        text(R.string.settings_retry).performClick()
        compose.runOnIdle { assertEquals(listOf("dismiss", "download", "dismiss", "cancel", "download"), actions) }
    }

    @Test fun progressLeavesTouchesToThePageExceptForItsButton() {
        compose.setContent {
            HoshiReaderTheme {
                Box(Modifier.size(300.dp)) {
                    Box(Modifier.size(300.dp).clickable { actions += "page" })
                    PdfOcrProgress(PdfWholeBookProgress(3, 20), isRecognizingPage = true, isUpscalingPage = false, onStopWholeBook = { actions += "stop" })
                }
            }
        }
        text(R.string.pdf_ocr_whole_book_progress, 3, 20).assertIsDisplayed()
        text(R.string.pdf_ocr_recognizing).performTouchInput { click() }
        compose.onNodeWithContentDescription(context.getString(R.string.pdf_ocr_whole_book_stop)).performClick()
        compose.runOnIdle { assertEquals(listOf("page", "stop"), actions) }
    }

    private fun text(id: Int, vararg args: Any) = compose.onNodeWithText(context.getString(id, *args))
}
