package moe.antimony.hoshi.features.reader

import android.content.Context
import android.webkit.WebView
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import moe.antimony.hoshi.R
import moe.antimony.hoshi.content.ContentLanguageProfile
import moe.antimony.hoshi.dictionary.DictionaryRepository
import moe.antimony.hoshi.features.anki.AnkiPopupSettings
import moe.antimony.hoshi.features.anki.AnkiViewModel
import moe.antimony.hoshi.features.anki.withAnkiMiningContext
import moe.antimony.hoshi.features.audio.AudioRequestHandler
import moe.antimony.hoshi.features.audio.AudioSettings
import moe.antimony.hoshi.features.audio.WordAudioPlayer
import moe.antimony.hoshi.features.dictionary.DictionaryImageRequestHandler
import moe.antimony.hoshi.features.dictionary.DictionarySettings
import moe.antimony.hoshi.features.dictionary.LookupPopupAssets
import moe.antimony.hoshi.features.dictionary.LookupPopupHtml
import moe.antimony.hoshi.features.dictionary.LookupPopupItem
import moe.antimony.hoshi.features.dictionary.LookupPopupOptions
import moe.antimony.hoshi.features.dictionary.closeChildPopupsAndClearSelection
import moe.antimony.hoshi.features.dictionary.closeChildPopupsForScrolledParent
import moe.antimony.hoshi.features.dictionary.dismissPopupAt
import moe.antimony.hoshi.features.dictionary.lookupOptions
import moe.antimony.hoshi.features.dictionary.openPopupExternalLink

/** What a popup stack needs from the reader that shows it. */
internal class ReaderLookupPopupHost(
    val webView: () -> WebView?,
    val popups: () -> List<LookupPopupItem>,
    val setPopups: (List<LookupPopupItem>) -> Unit,
    val dismissRootPopup: () -> Unit,
    val lookupChildPopup: (ReaderSelectionData) -> Pair<LookupPopupItem, Int>?,
    val onAnkiError: (Throwable) -> Unit,
)

/** Popup behavior shared by the EPUB and PDF readers. Playback and mining differ, so each reader handles those. */
internal class ReaderLookupPopupSession(
    private val context: Context,
    private val dictionaryRepository: DictionaryRepository,
    private val ankiViewModel: AnkiViewModel,
) {
    val bridge = ReaderLookupPopupBridgeCallbackHolder()
    var histories by mutableStateOf<Map<String, ReaderPopupHistoryCounts>>(emptyMap())
        private set

    /** Forgets the history and pending redirects of popups that are gone. */
    fun retain(popupIds: Set<String>) {
        bridge.discardLookupRedirectsExcept(popupIds)
        histories = histories.filterKeys(popupIds::contains)
    }

    fun reply(host: ReaderLookupPopupHost, popupId: String, messageId: String, bodyJson: String) {
        host.webView()?.evaluateJavascript(
            """
                window.hoshiReaderPopupHost &&
                window.hoshiReaderPopupHost.resolveMessage(${readerJavaScriptStringLiteral(popupId)}, ${readerJavaScriptStringLiteral(messageId)}, $bodyJson)
            """.trimIndent(),
            null,
        )
    }

    private fun highlightSelection(host: ReaderLookupPopupHost, popupId: String, highlightCount: Int) {
        host.webView()?.evaluateJavascript(
            """
                window.hoshiReaderPopupHost &&
                window.hoshiReaderPopupHost.highlightSelection(${readerJavaScriptStringLiteral(popupId)}, $highlightCount)
            """.trimIndent(),
            null,
        )
    }

    private fun navigatedForward(popupId: String) {
        val current = histories[popupId] ?: ReaderPopupHistoryCounts()
        histories = histories + (popupId to current.copy(backCount = current.backCount + 1, forwardCount = 0))
    }

    /** Handles every message that isn't about playback or mining. */
    fun handle(message: ReaderLookupPopupBridgeMessage, host: ReaderLookupPopupHost) {
        fun popupById(popupId: String) = host.popups().firstOrNull { it.id == popupId }
        fun popupIndex(popupId: String) = host.popups().indexOfFirst { it.id == popupId }.takeIf { it >= 0 }
        when (message) {
            is ReaderLookupPopupBridgeMessage.OpenLink -> context.openPopupExternalLink(message.url)
            is ReaderLookupPopupBridgeMessage.TapOutside -> {
                val index = popupIndex(message.popupId) ?: return
                host.setPopups(closeChildPopupsAndClearSelection(host.popups(), index))
            }
            is ReaderLookupPopupBridgeMessage.SwipeDismiss -> {
                val index = popupIndex(message.popupId) ?: return
                if (index == 0) host.dismissRootPopup() else host.setPopups(dismissPopupAt(host.popups(), index))
            }
            is ReaderLookupPopupBridgeMessage.TextSelected -> {
                val index = popupIndex(message.popupId) ?: return
                val nextPopups = host.popups().take(index + 1)
                val lookup = host.lookupChildPopup(message.selection)
                if (lookup == null) {
                    highlightSelection(host, message.popupId, 0)
                    return
                }
                val (childPopup, highlightCount) = lookup
                host.setPopups(nextPopups + childPopup)
                highlightSelection(host, message.popupId, highlightCount)
            }
            is ReaderLookupPopupBridgeMessage.PlayWordAudio -> WordAudioPlayer.get(context).play(message.url, message.mode)
            is ReaderLookupPopupBridgeMessage.DuplicateCheck -> {
                val miningContext = popupById(message.popupId)?.state?.ankiContext ?: return
                ankiViewModel.duplicateStatesAsync(message.valuesByHandlebar.withAnkiMiningContext(miningContext)) { states ->
                    reply(host, message.popupId, message.messageId ?: return@duplicateStatesAsync, readerPopupAnkiDuplicatesJson(states))
                }
            }
            is ReaderLookupPopupBridgeMessage.ShowNotes -> {
                val miningContext = popupById(message.popupId)?.state?.ankiContext ?: return
                ankiViewModel.showNotesAsync(
                    message.formatId,
                    message.valuesByHandlebar.withAnkiMiningContext(miningContext),
                    onError = host.onAnkiError,
                ) { shown ->
                    reply(host, message.popupId, message.messageId ?: return@showNotesAsync, shown.toString())
                }
            }
            is ReaderLookupPopupBridgeMessage.LookupRedirect -> {
                val messageId = message.messageId ?: return
                val popup = popupById(message.popupId)
                if (popup?.resultKey != message.resultKey) {
                    reply(host, message.popupId, messageId, "null")
                    return
                }
                val results = dictionaryRepository.lookup(
                    message.query,
                    popup.state.dictionarySettings.maxResults,
                    popup.state.dictionarySettings.scanLength,
                    popup.state.dictionarySettings.lookupOptions(),
                )
                val first = results.firstOrNull()?.let(LookupPopupHtml::entryJsonString)
                val resultKey = nextLookupPopupResultKey()
                val response = bridge.prepareLookupRedirect(message, results.size, first, resultKey) {
                    if (popupById(popup.id)?.resultKey != popup.resultKey) return@prepareLookupRedirect
                    host.setPopups(
                        host.popups().map { existing ->
                            if (existing.id == message.popupId) {
                                existing.copy(
                                    resultKey = resultKey,
                                    redirectFirstEntryJson = first,
                                    state = existing.state.copy(results = results),
                                )
                            } else {
                                existing
                            }
                        },
                    )
                    navigatedForward(message.popupId)
                }
                reply(host, message.popupId, messageId, response)
            }
            is ReaderLookupPopupBridgeMessage.LookupRedirectCommitted -> bridge.commitLookupRedirect(message)
            is ReaderLookupPopupBridgeMessage.KanjiRedirect -> {
                val result = dictionaryRepository.lookupKanji(message.kanji)
                reply(
                    host,
                    message.popupId,
                    message.messageId ?: return,
                    if (result.entries.isEmpty()) "null" else LookupPopupHtml.kanjiJsonString(result),
                )
            }
            is ReaderLookupPopupBridgeMessage.KanjiRedirectCommitted -> {
                if (popupById(message.popupId)?.resultKey == message.resultKey) navigatedForward(message.popupId)
            }
            is ReaderLookupPopupBridgeMessage.GetEntry -> {
                val entryJson = popupById(message.popupId)?.takeIf { it.resultKey == message.resultKey }?.entryJson(message.index)
                reply(host, message.popupId, message.messageId ?: return, entryJson ?: "null")
            }
            is ReaderLookupPopupBridgeMessage.PopupScrolled -> {
                val index = popupIndex(message.popupId) ?: return
                host.setPopups(closeChildPopupsForScrolledParent(host.popups(), index))
            }
            is ReaderLookupPopupBridgeMessage.HistoryNavigated -> {
                if (popupById(message.popupId)?.resultKey == message.resultKey) histories = histories + (message.popupId to message.counts)
            }
            is ReaderLookupPopupBridgeMessage.ScrollState,
            is ReaderLookupPopupBridgeMessage.SourceHistoryRestored,
            is ReaderLookupPopupBridgeMessage.ContentReady,
            is ReaderLookupPopupBridgeMessage.MineEntry,
            is ReaderLookupPopupBridgeMessage.TtsReplaySentence,
            is ReaderLookupPopupBridgeMessage.TtsTogglePlayback,
            is ReaderLookupPopupBridgeMessage.TtsPlayForward,
            is ReaderLookupPopupBridgeMessage.SasayakiReplayCue,
            is ReaderLookupPopupBridgeMessage.SasayakiTogglePlayback,
            is ReaderLookupPopupBridgeMessage.SasayakiPlayForward,
            -> Unit
        }
    }
}

/** A popup over a page is placed by the page's writing direction, one over another popup always below or above it. */
internal fun readerLookupPopupOptions(
    settings: ReaderSettings,
    dictionarySettings: DictionarySettings,
    audioSettings: AudioSettings,
    darkMode: Boolean,
    documentTitle: String?,
    coverPath: String?,
    contentLanguageProfile: ContentLanguageProfile,
    isVertical: Boolean = false,
    isFullWidth: Boolean = false,
) = LookupPopupOptions(
    isVertical = isVertical,
    isFullWidth = isFullWidth,
    width = settings.popupWidth,
    height = settings.popupHeight,
    swipeToDismiss = settings.popupSwipeToDismiss,
    swipeThreshold = settings.popupSwipeThreshold,
    reducedMotionScrolling = settings.popupReducedMotionScrolling,
    reducedMotionScrollPercent = settings.popupReducedMotionScrollPercent,
    reducedMotionSwipeThreshold = settings.popupReducedMotionSwipeThreshold,
    popupScale = settings.popupScale,
    popupActionBar = settings.popupActionBar,
    dictionarySettings = dictionarySettings,
    darkMode = darkMode,
    eInkMode = settings.eInkMode,
    audioSettings = audioSettings,
    documentTitle = documentTitle,
    coverPath = coverPath,
    contentLanguageProfile = contentLanguageProfile,
)

internal class ReaderLookupPopupFrame(val url: String, val resourceHandler: ReaderLookupPopupResourceHandler)

/** The document popups render in, with the settings that change it. */
@Composable
internal fun rememberReaderLookupPopupFrame(
    settings: ReaderSettings,
    dictionaryStyles: Map<String, String>,
    dictionarySettings: DictionarySettings,
    audioSettings: AudioSettings,
    ankiSettings: AnkiPopupSettings,
    contentLanguageProfile: ContentLanguageProfile,
    dictionaryRepository: DictionaryRepository,
    audioRequestHandler: AudioRequestHandler,
    fontManager: ReaderFontManager,
    fontRevision: Any,
): ReaderLookupPopupFrame {
    val context = LocalContext.current
    val assets = remember(context) { LookupPopupAssets.load(context) }
    val noAudioFoundText = stringResource(R.string.audio_no_audio_found)
    val audioLoadingText = stringResource(R.string.loading)
    val document = remember(
        dictionaryStyles,
        dictionarySettings,
        settings.popupSwipeToDismiss,
        settings.popupSwipeThreshold,
        settings.popupReducedMotionScrolling,
        settings.popupReducedMotionScrollPercent,
        settings.popupReducedMotionSwipeThreshold,
        audioSettings,
        ankiSettings,
        fontManager,
        fontRevision,
        settings.popupScale,
        contentLanguageProfile,
        noAudioFoundText,
        audioLoadingText,
    ) {
        LookupPopupHtml.renderIframeDocument(
            assets = null,
            assetVersion = assets.hashCode(),
            dictionaryStyles = dictionaryStyles,
            settings = dictionarySettings,
            swipeToDismiss = settings.popupSwipeToDismiss,
            swipeThreshold = settings.popupSwipeThreshold,
            reducedMotionScrolling = settings.popupReducedMotionScrolling,
            reducedMotionScrollPercent = settings.popupReducedMotionScrollPercent,
            reducedMotionSwipeThreshold = settings.popupReducedMotionSwipeThreshold,
            audioSettings = audioSettings,
            noAudioFoundText = noAudioFoundText,
            audioLoadingText = audioLoadingText,
            ankiSettings = ankiSettings,
            fontFaceCss = fontManager.popupFontFaceCss(),
            popupScale = settings.popupScale,
            contentLanguageProfile = contentLanguageProfile,
        )
    }
    val currentDocument by rememberUpdatedState(document)
    val url = remember(document) { readerLookupPopupIframeUrl(document.hashCode()) }
    val resourceHandler = remember(context, assets, fontManager, dictionaryRepository) {
        ReaderLookupPopupResourceHandler(
            context = context.applicationContext,
            assets = assets,
            fontManager = fontManager,
            audioRequestHandler = audioRequestHandler,
            imageRequestHandler = DictionaryImageRequestHandler(dictionaryRepository::dictionaryMedia),
            iframeDocument = { currentDocument },
        )
    }
    return remember(url, resourceHandler) { ReaderLookupPopupFrame(url, resourceHandler) }
}

@Composable
internal fun PreloadReaderLookupPopupFrame(webView: WebView?, frameUrl: String, pageRestoring: Boolean) {
    LaunchedEffect(webView, frameUrl, pageRestoring) {
        if (pageRestoring) return@LaunchedEffect
        webView?.evaluateJavascript(
            """
                (function() {
                  var iframeUrl = ${readerJavaScriptStringLiteral(frameUrl)};
                  window.__hoshiReaderPopupIframeUrl = iframeUrl;
                  if (window.hoshiReaderPopupHost) {
                    window.hoshiReaderPopupHost.preloadIdleRootFrame(iframeUrl);
                  }
                })();
            """.trimIndent(),
            null,
        )
    }
}
