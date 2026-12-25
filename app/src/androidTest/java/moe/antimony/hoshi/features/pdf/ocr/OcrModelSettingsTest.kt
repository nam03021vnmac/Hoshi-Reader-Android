package moe.antimony.hoshi.features.pdf.ocr

import android.text.format.Formatter
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.platform.app.InstrumentationRegistry
import moe.antimony.hoshi.R
import moe.antimony.hoshi.ui.UiText
import moe.antimony.hoshi.ui.theme.HoshiReaderTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/** Uses fixed states and records actions, so no models are downloaded or deleted. */
class OcrModelSettingsTest {
    @get:Rule val compose = createComposeRule()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val actions = mutableListOf<String>()
    private var states by mutableStateOf(states(OcrModelState.Checking))

    @Test fun offersTheActionForEachState() {
        compose.setContent {
            HoshiReaderTheme {
                OcrModelSection(
                    states = states,
                    totalBytes = { 31_000_000 },
                    onDownload = { actions += "download ${it.id}" },
                    onCancel = { actions += "cancel ${it.id}" },
                    onDelete = { actions += "delete ${it.id}" },
                )
            }
        }
        val size = Formatter.formatShortFileSize(context, 21_000_000)

        states = states(OcrModelState.NotInstalled(21_000_000))
        text(R.string.ocr_model_not_installed_format, size).assertIsDisplayed()
        button(R.string.action_download).performClick()

        states = states(OcrModelState.Downloading(0.42f))
        text(R.string.ocr_model_downloading_format, 42).assertIsDisplayed()
        button(R.string.action_cancel).performClick()

        states = states(OcrModelState.Failed(UiText.Resource(R.string.ocr_model_damaged), 21_000_000))
        text(R.string.ocr_model_damaged).assertIsDisplayed()
        button(R.string.action_download).performClick()

        states = states(OcrModelState.Installed)
        button(R.string.action_delete).performClick()
        text(R.string.ocr_model_delete_title_format, context.getString(R.string.ocr_model_manga)).assertIsDisplayed()
        assertEquals(3, actions.size)
        text(R.string.action_delete).performClick()

        compose.runOnIdle {
            assertEquals(listOf("download", "cancel", "download", "delete").map { "$it ppocrv6-manga" }, actions)
        }
    }

    private fun states(manga: OcrModelState) =
        mapOf(OcrModelPack.Standard to OcrModelState.Checking, OcrModelPack.Manga to manga)

    private fun text(id: Int, vararg args: Any) = compose.onNodeWithText(context.getString(id, *args))
    private fun button(id: Int) = compose.onNodeWithContentDescription(context.getString(id))
}
