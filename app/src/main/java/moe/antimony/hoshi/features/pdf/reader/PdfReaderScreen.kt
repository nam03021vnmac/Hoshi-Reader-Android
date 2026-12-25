package moe.antimony.hoshi.features.pdf.reader

import android.view.KeyEvent
import android.view.WindowManager
import android.webkit.WebView
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import moe.antimony.hoshi.LocalHoshiUiDependencies
import moe.antimony.hoshi.R
import moe.antimony.hoshi.content.ContentLanguageProfile
import moe.antimony.hoshi.epub.BookEntry
import moe.antimony.hoshi.features.anki.AnkiOperationErrorDialog
import moe.antimony.hoshi.features.anki.AnkiViewModel
import moe.antimony.hoshi.features.audio.AudioSettings
import moe.antimony.hoshi.features.audio.WordAudioPlayer
import moe.antimony.hoshi.features.audio.withLocalizedSourceNames
import moe.antimony.hoshi.features.dictionary.DictionarySettings
import moe.antimony.hoshi.features.dictionary.LookupPopupItem
import moe.antimony.hoshi.features.dictionary.clearPopupSelectionHighlights
import moe.antimony.hoshi.features.dictionary.createLookupPopupItem
import moe.antimony.hoshi.features.dictionary.lookupOptions
import moe.antimony.hoshi.features.dictionary.withLookupPopupVisualOptions
import moe.antimony.hoshi.features.display.DisplaySettingsSheet
import moe.antimony.hoshi.features.pdf.engine.PdfOpenException
import moe.antimony.hoshi.features.pdf.text
import moe.antimony.hoshi.features.pdf.text.PdfRecognizerMissingException
import moe.antimony.hoshi.features.reader.PopupTermNavigationDirection
import moe.antimony.hoshi.features.reader.PreloadReaderLookupPopupFrame
import moe.antimony.hoshi.features.reader.ReaderBottomChrome
import moe.antimony.hoshi.features.reader.ReaderBottomSafeProgress
import moe.antimony.hoshi.features.reader.ReaderChromeState
import moe.antimony.hoshi.features.reader.ReaderHardwareKeyAction
import moe.antimony.hoshi.features.reader.ReaderLookupPopupBridgeCallbacks
import moe.antimony.hoshi.features.reader.ReaderLookupPopupBridgeMessage
import moe.antimony.hoshi.features.reader.ReaderLookupPopupHost
import moe.antimony.hoshi.features.reader.ReaderLookupPopupIframeSync
import moe.antimony.hoshi.features.reader.ReaderLookupPopupSession
import moe.antimony.hoshi.features.reader.ReaderLookupPopupViewport
import moe.antimony.hoshi.features.reader.ReaderNavigationDirection
import moe.antimony.hoshi.features.reader.ReaderPageProgress
import moe.antimony.hoshi.features.reader.ReaderProgressCount
import moe.antimony.hoshi.features.reader.ReaderSasayakiBottomPlaybackControls
import moe.antimony.hoshi.features.reader.ReaderScreenAwake
import moe.antimony.hoshi.features.reader.ReaderSelectionData
import moe.antimony.hoshi.features.reader.ReaderSelectionRect
import moe.antimony.hoshi.features.reader.ReaderSettings
import moe.antimony.hoshi.features.reader.ReaderStatisticsChromeState
import moe.antimony.hoshi.features.reader.ReaderStatisticsSheet
import moe.antimony.hoshi.features.reader.ReaderTopInfo
import moe.antimony.hoshi.features.reader.ReaderViewMode
import moe.antimony.hoshi.features.reader.RefreshAnkiPopupDuplicates
import moe.antimony.hoshi.features.reader.findActivity
import moe.antimony.hoshi.features.reader.readerBottomChromeControlsHeight
import moe.antimony.hoshi.features.reader.readerBottomChromeMetrics
import moe.antimony.hoshi.features.reader.readerBottomSafeProgressText
import moe.antimony.hoshi.features.reader.readerChromeColors
import moe.antimony.hoshi.features.reader.readerChromeLayout
import moe.antimony.hoshi.features.reader.readerChromeVisibility
import moe.antimony.hoshi.features.reader.readerHardwareKeyEventForKeyEvent
import moe.antimony.hoshi.features.reader.readerLookupPopupFramePayloads
import moe.antimony.hoshi.features.reader.readerLookupPopupOptions
import moe.antimony.hoshi.features.reader.readerProgressDisplay
import moe.antimony.hoshi.features.reader.readerShowsProgressInTopInfo
import moe.antimony.hoshi.features.reader.readerSystemBarVisibility
import moe.antimony.hoshi.features.reader.readerTopChromeInfoHeight
import moe.antimony.hoshi.features.reader.readerTopChromeMetrics
import moe.antimony.hoshi.features.reader.readerTopCutoutPadding
import moe.antimony.hoshi.features.reader.readerTopInfoOverlayPaddingDp
import moe.antimony.hoshi.features.reader.rememberReaderLookupPopupFrame
import moe.antimony.hoshi.features.reader.rememberStableStatusBarPadding
import moe.antimony.hoshi.features.reader.usesDarkInterface
import moe.antimony.hoshi.features.reader.usesDarkSystemBarIcons
import moe.antimony.hoshi.navigation.ReaderOpenFailurePage
import moe.antimony.hoshi.ui.ErrorDetailsText
import moe.antimony.hoshi.ui.HoshiAlertDialog
import moe.antimony.hoshi.ui.asString
import moe.antimony.hoshi.ui.withErrorDetails
import moe.antimony.hoshi.ui.theme.LocalSystemDarkTheme

@Composable
internal fun PdfReaderScreen(
    entry: BookEntry,
    readerSettings: ReaderSettings,
    contentLanguageProfile: ContentLanguageProfile,
    onReaderKeyEventHandlerChange: (((KeyEvent) -> Boolean)?) -> Unit,
    onClose: () -> Unit,
    loadingPage: @Composable (Color, Modifier) -> Unit,
    modifier: Modifier = Modifier,
    viewModel: PdfReaderViewModel = hiltViewModel(),
) {
    LaunchedEffect(viewModel) { viewModel.open(entry) }
    val state by viewModel.state.collectAsStateWithLifecycle()
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val error by viewModel.error.collectAsStateWithLifecycle()
    val background = Color(readerSettings.backgroundColor(LocalSystemDarkTheme.current))
    when (val current = state) {
        PdfReaderState.Loading -> loadingPage(background, modifier)
        is PdfReaderState.Failed -> {
            val reason = (current.error as? PdfOpenException)?.text?.asString()
            ReaderOpenFailurePage(if (reason != null) IllegalStateException(reason) else current.error, onClose, modifier)
        }
        is PdfReaderState.Ready -> {
            val pdfSettings = settings
            if (pdfSettings == null) loadingPage(background, modifier) else PdfReader(
                session = current.session,
                viewModel = viewModel,
                pdfSettings = pdfSettings,
                settings = readerSettings,
                contentLanguageProfile = contentLanguageProfile,
                onReaderKeyEventHandlerChange = onReaderKeyEventHandlerChange,
                onClose = {
                    viewModel.close()
                    onClose()
                },
                modifier = modifier,
            )
        }
    }
    error?.let {
        HoshiAlertDialog(
            onDismissRequest = viewModel::dismissError,
            title = { Text(stringResource(R.string.dialog_error_title)) },
            text = { ErrorDetailsText(stringResource(R.string.pdf_save_failed).withErrorDetails(it)) },
            confirmButton = { TextButton(onClick = viewModel::dismissError) { Text(stringResource(R.string.action_ok)) } },
        )
    }
}

private enum class PdfSheet { Contents, Settings, Statistics, Display }

/** A tap below this line shows the controls, higher up it only looks words up. */
private const val CONTROLS_TAP_HEIGHT_DP = 120

@Composable
private fun PdfReader(
    session: PdfReaderSession,
    viewModel: PdfReaderViewModel,
    pdfSettings: PdfReaderSettings,
    settings: ReaderSettings,
    contentLanguageProfile: ContentLanguageProfile,
    onReaderKeyEventHandlerChange: (((KeyEvent) -> Boolean)?) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val view = LocalView.current
    val density = LocalDensity.current
    val dependencies = LocalHoshiUiDependencies.current
    val scope = rememberCoroutineScope()
    val systemDark = LocalSystemDarkTheme.current
    val darkMode = settings.usesDarkInterface(systemDark)
    // Progress is counted in pages, characters are only known for pages whose text has been read
    val chromeSettings = remember(settings) {
        settings.copy(progressCount = ReaderProgressCount.Pages, viewMode = ReaderViewMode.Paginated, showChapterProgress = false)
    }
    val background = Color(settings.backgroundColor(systemDark))
    val title = session.entry.displayTitle
    val coverFile by produceState<java.io.File?>(null, session.entry) {
        value = withContext(Dispatchers.IO) { dependencies.bookRepository.coverFile(session.entry) }
    }

    var sheet by rememberSaveable { mutableStateOf<PdfSheet?>(null) }
    var showMenu by remember { mutableStateOf(false) }
    var focusMode by rememberSaveable { mutableStateOf(true) }
    var choosingCover by rememberSaveable { mutableStateOf(false) }
    var coverNotice by remember { mutableStateOf<Int?>(null) }
    var ankiError by remember { mutableStateOf<Throwable?>(null) }
    var ankiWarning by remember { mutableStateOf<Throwable?>(null) }

    // Popups

    val dictionaryRepository = dependencies.dictionaryRepository
    val dictionarySettings by dependencies.dictionarySettingsRepository.settings.collectAsState(DictionarySettings())
    val audioSettings by dependencies.audioSettingsRepository.settings.collectAsState(AudioSettings())
    val dictionaryStyles by produceState(emptyMap<String, String>(), dictionaryRepository) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                dictionaryRepository.ensureLookupQueryReady()
                dictionaryRepository.dictionaryStyles()
            }.getOrDefault(emptyMap())
        }
    }
    val fontLibrary by dependencies.readerFontManager.libraryState.collectAsStateWithLifecycle()
    val ankiViewModel: AnkiViewModel = hiltViewModel()
    val ankiState by ankiViewModel.popupUiState.collectAsStateWithLifecycle()
    val popupSession = remember(session, ankiViewModel) { ReaderLookupPopupSession(context, dictionaryRepository, ankiViewModel) }
    var popups by remember(session) { mutableStateOf<List<LookupPopupItem>>(emptyList()) }
    var popupView by remember { mutableStateOf<WebView?>(null) }
    val popupFrame = rememberReaderLookupPopupFrame(
        settings = settings,
        dictionaryStyles = dictionaryStyles,
        dictionarySettings = dictionarySettings,
        audioSettings = audioSettings.withLocalizedSourceNames(),
        ankiSettings = ankiState.popupSettings,
        contentLanguageProfile = contentLanguageProfile,
        dictionaryRepository = dictionaryRepository,
        audioRequestHandler = dependencies.audioRequestHandler,
        fontManager = dependencies.readerFontManager,
        fontRevision = fontLibrary.revision,
    )
    RefreshAnkiPopupDuplicates(popupView, ankiViewModel, ankiState.popupSettings.useAnkiConnect)
    PreloadReaderLookupPopupFrame(popupView, popupFrame.url, pageRestoring = popupView == null)

    fun setPopups(next: List<LookupPopupItem>) {
        popupSession.retain(next.mapTo(mutableSetOf()) { it.id })
        popups = next
    }
    fun closePopups() {
        session.clearSelection()
        if (popups.isNotEmpty()) setPopups(emptyList())
    }
    fun lookup(selection: ReaderSelectionData, isRoot: Boolean, isVertical: Boolean) = createLookupPopupItem(
        selection = selection,
        dictionaryStyles = dictionaryStyles,
        lookup = { text, maxResults, scanLength -> dictionaryRepository.lookup(text, maxResults, scanLength, dictionarySettings.lookupOptions()) },
        options = readerLookupPopupOptions(
            settings = settings,
            dictionarySettings = dictionarySettings,
            audioSettings = audioSettings,
            darkMode = darkMode,
            documentTitle = title,
            coverPath = coverFile?.absolutePath,
            contentLanguageProfile = contentLanguageProfile,
            isVertical = isVertical,
            isFullWidth = isRoot && settings.popupFullWidth,
        ),
    )
    val popupHost = ReaderLookupPopupHost(
        webView = { popupView },
        popups = { popups },
        setPopups = ::setPopups,
        dismissRootPopup = {
            popups = clearPopupSelectionHighlights(popups)
            closePopups()
        },
        lookupChildPopup = { lookup(it, isRoot = false, isVertical = false) },
        onAnkiError = { ankiError = it },
    )
    val currentPopupHandler by rememberUpdatedState<(ReaderLookupPopupBridgeMessage) -> Unit> { message ->
        if (message is ReaderLookupPopupBridgeMessage.MineEntry) {
            val popup = popups.firstOrNull { it.id == message.popupId }
            val messageId = message.messageId
            if (popup != null && messageId != null) {
                ankiViewModel.mineEntryAsync(
                    message.formatId, message.payloadJson, popup.state.ankiContext,
                    onError = { ankiError = it }, onWarning = { ankiWarning = it },
                ) { mined -> popupSession.reply(popupHost, message.popupId, messageId, mined.toString()) }
            }
        } else {
            popupSession.handle(message, popupHost)
        }
    }
    DisposableEffect(popupSession) {
        popupSession.bridge.callbacks = ReaderLookupPopupBridgeCallbacks(onMessage = { currentPopupHandler(it) })
        onDispose { popupSession.bridge.callbacks = ReaderLookupPopupBridgeCallbacks() }
    }

    // Pages

    val renderer = remember(session) {
        PdfPageRenderer(session.scope, Dispatchers.IO.limitedParallelism(1)) { tile, bitmap, region ->
            session.upscaling.draw(tile, bitmap, region) || session.document.render(tile, bitmap, region)
        }
    }
    val layout = remember(session) { PdfReaderLayout(context, PdfPagesView(context, session.sizes, renderer)) }
    DisposableEffect(layout) {
        layout.onPopupHostChanged = { popupView = it }
        session.upscaling.onPageChanged = renderer::redraw
        onDispose {
            session.upscaling.onPageChanged = {}
            layout.release()
            renderer.close()
        }
    }
    var jumping by remember { mutableStateOf(false) }

    fun tappedNothing(viewY: Float) {
        val hadPopups = popups.isNotEmpty()
        closePopups()
        if (hadPopups) return
        if (!focusMode) {
            showMenu = false
            focusMode = true
        } else if (viewY > layout.pages.height - with(density) { CONTROLS_TAP_HEIGHT_DP.dp.toPx() }) {
            focusMode = false
        }
    }

    fun tapped(tap: PdfPageTap?, viewY: Float) {
        if (tap == null) {
            session.cancelPendingTap()
            tappedNothing(viewY)
            return
        }
        scope.launch {
            val scan = try {
                session.scan(
                    tap, maxOf(16, dictionarySettings.scanLength), dictionarySettings.scanNonJapaneseText,
                    contentLanguageProfile.dictionaryLanguageId,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: PdfRecognizerMissingException) {
                if (sheet == null && session.ocr.offerModel()) {
                    closePopups()
                    return@launch
                }
                null
            } catch (error: Exception) {
                closePopups()
                session.ocr.error = error
                return@launch
            }
            val rect = scan?.let { layout.pages.toView(it.page, it.result.firstGlyphRect) }
            val found = if (scan == null || rect == null) null else lookup(
                ReaderSelectionData(
                    text = scan.result.text,
                    sentence = scan.result.sentence,
                    rect = ReaderSelectionRect(
                        x = (rect.left / density.density).toDouble(), y = (rect.top / density.density).toDouble(),
                        width = (rect.width() / density.density).toDouble(), height = (rect.height() / density.density).toDouble(),
                    ),
                    normalizedOffset = null,
                    sentenceOffset = scan.result.clozeOffset,
                ),
                isRoot = true, isVertical = scan.result.isVertical,
            )
            if (scan == null || found == null) {
                tappedNothing(viewY)
                return@launch
            }
            WordAudioPlayer.get(context).stop()
            session.select(scan, found.second)
            setPopups(listOf(found.first))
            showMenu = false
            focusMode = true
        }
    }

    val currentTap by rememberUpdatedState(::tapped)
    val currentClosePopups by rememberUpdatedState(::closePopups)
    DisposableEffect(layout) {
        layout.pages.listener = object : PdfPagesListener {
            override fun onTap(page: PdfPageTap?, viewY: Float) = currentTap(page, viewY)
            override fun onPageChanged(page: Int) {
                currentClosePopups()
                session.pageChanged(page, jumped = jumping)
                showMenu = false
                focusMode = true
            }
            override fun onDisplaySizeChanged(longSide: Int) = session.upscaling.setDisplayLongSide(longSide)
            override fun onViewportMoved() {
                session.cancelPendingTap()
                currentClosePopups()
            }
        }
        onDispose { layout.pages.listener = null }
    }
    LaunchedEffect(layout, pdfSettings.pageMode, pdfSettings.rightToLeft) {
        layout.pages.configure(pdfSettings.pageMode, pdfSettings.rightToLeft, session.page)
    }

    fun jumpTo(page: Int) {
        sheet = null
        session.save()
        jumping = true
        layout.pages.goTo(page)
        jumping = false
    }

    // Statistics

    LaunchedEffect(session) {
        session.setStatisticsResetMinutes(settings.statisticsResetMinutes)
        session.start(PdfStatisticsOptions(settings.statisticsAutostartOnBookOpen, settings.statisticsAutostartOnPageTurn), pdfSettings.prefetchPages)
    }
    LaunchedEffect(session, pdfSettings.prefetchPages, settings.statisticsAutostartOnPageTurn, settings.statisticsResetMinutes) {
        session.prefetchPages = pdfSettings.prefetchPages
        session.statisticsOptions = session.statisticsOptions.copy(autostartOnPageTurn = settings.statisticsAutostartOnPageTurn)
        session.setStatisticsResetMinutes(settings.statisticsResetMinutes)
    }
    val statisticsPaused = sheet != null || choosingCover
    LaunchedEffect(session, statisticsPaused) { session.setStatisticsPaused(statisticsPaused) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(session, lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE -> session.pause()
                Lifecycle.Event.ON_RESUME -> session.resume()
                Lifecycle.Event.ON_START -> session.restart()
                Lifecycle.Event.ON_STOP -> {
                    renderer.trimMemory()
                    session.upscaling.trimMemory()
                    if (context.findActivity()?.isChangingConfigurations != true) session.stop()
                }
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            session.save()
        }
    }
    fun toggleTracking() {
        if (session.statistics?.isTracking == true) session.stopTracking() else session.startTracking()
    }

    // Input

    val currentKeyHandler by rememberUpdatedState<(KeyEvent) -> Boolean> { event ->
        val result = readerHardwareKeyEventForKeyEvent(
            keyCode = event.keyCode, action = event.action, repeatCount = event.repeatCount, settings = settings,
            sasayakiEnabled = false, hasSasayakiAudio = false, hasLookupPopup = popups.isNotEmpty(),
        )
        when (val action = result.action) {
            is ReaderHardwareKeyAction.ReaderNavigation ->
                if (sheet == null && !choosingCover) layout.pages.step(action.direction == ReaderNavigationDirection.Forward)
            is ReaderHardwareKeyAction.PopupTermNavigation -> popupView?.evaluateJavascript(
                "window.hoshiReaderPopupHost && window.hoshiReaderPopupHost.navigateTopTerm('" +
                    (if (action.direction == PopupTermNavigationDirection.Previous) "previous" else "next") + "')",
                null,
            )
            else -> Unit
        }
        result.consumed
    }
    DisposableEffect(onReaderKeyEventHandlerChange) {
        onReaderKeyEventHandlerChange { currentKeyHandler(it) }
        onDispose { onReaderKeyEventHandlerChange(null) }
    }
    BackHandler {
        when {
            showMenu -> showMenu = false
            popups.isNotEmpty() -> closePopups()
            focusMode && !settings.exitReaderOnFirstBack -> focusMode = false
            else -> onClose()
        }
    }
    val keepScreenOn = session.ocr.wholeBook != null ||
        ReaderScreenAwake.shouldKeepScreenOn(settings.keepScreenOnWhileReading, sasayakiIsPlaying = false, sasayakiAutoScroll = false)
    DisposableEffect(context, keepScreenOn) {
        val window = context.findActivity()?.window
        if (keepScreenOn) window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose { window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }
    val lightBarIcons = settings.usesDarkSystemBarIcons(systemDark)
    DisposableEffect(view, lightBarIcons) {
        val controller = context.findActivity()?.window?.let { WindowCompat.getInsetsController(it, view) }
        val previous = controller?.systemBarsBehavior
        controller?.isAppearanceLightStatusBars = lightBarIcons
        controller?.isAppearanceLightNavigationBars = lightBarIcons
        controller?.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        onDispose {
            if (previous != null) controller.systemBarsBehavior = previous
            controller?.show(WindowInsetsCompat.Type.systemBars())
        }
    }
    LaunchedEffect(view, focusMode) {
        val controller = context.findActivity()?.window?.let { WindowCompat.getInsetsController(it, view) } ?: return@LaunchedEffect
        val visibility = readerSystemBarVisibility(focusMode, isFullscreenImageVisible = false)
        if (visibility.showStatusBar) controller.show(WindowInsetsCompat.Type.statusBars()) else controller.hide(WindowInsetsCompat.Type.statusBars())
        if (visibility.showNavigationBar) {
            controller.show(WindowInsetsCompat.Type.navigationBars())
        } else {
            controller.hide(WindowInsetsCompat.Type.navigationBars())
        }
    }

    // Layout

    val progressDisplay = readerProgressDisplay(contentLanguageProfile)
    val chrome = ReaderChromeState(
        title = title,
        currentCharacter = session.page + 1,
        totalCharacters = session.pageCount,
        pageProgress = ReaderPageProgress(session.page + 1, session.pageCount, session.page + 1, session.pageCount),
        statistics = session.statistics?.session?.let { ReaderStatisticsChromeState(it.readingSpeed, it.readingTime) },
    )
    val colors = readerChromeColors(settings, systemDark)
    val topMetrics = readerTopChromeMetrics(settings.topSafeAreaDp)
    val bottomMetrics = readerBottomChromeMetrics(settings.bottomSafeAreaDp)
    val statusBar = rememberStableStatusBarPadding()
    val cutout = readerTopCutoutPadding()
    val chromeLayout = readerChromeLayout(chrome, chromeSettings, progressDisplay)
    val topPadding = readerTopInfoOverlayPaddingDp(maxOf(statusBar, cutout).value.roundToInt(), focusMode = false, settings).dp
    val visibility = readerChromeVisibility(
        focusMode, hasStatisticsToggle = settings.showStatisticsToggle, hasSasayakiToggle = false, hasBackJump = false, hasForwardJump = false,
    )
    // Progress at the bottom gets its own room. At the top it only shows with the controls, so that the page has the whole height
    val reservedBottom =
        if (readerBottomSafeProgressText(chrome, chromeSettings, focusMode = true, progressDisplay).isNotBlank()) bottomMetrics.bottomSafeAreaDp.dp else 0.dp

    val topHeight = topPadding + readerTopChromeInfoHeight(chromeSettings.showTitle, readerShowsProgressInTopInfo(chromeSettings))
    val bottomHeight = 16.dp + readerBottomChromeControlsHeight(chromeLayout, bottomMetrics, hasScrubber = false, settings.eInkMode) +
        bottomMetrics.bottomPaddingDp.dp + bottomMetrics.bottomSafeAreaDp.dp
    // The pages end above the bottom of the reader where something else has room of its own
    val belowPages = with(density) { reservedBottom.roundToPx() } + WindowInsets.displayCutout.getBottom(density)
    val chromeEdges = if (focusMode || choosingCover || settings.eInkMode) null else with(density) {
        PdfChromeEdges(
            (topHeight + CHROME_FADE_EXTENSION).roundToPx(), (bottomHeight + CHROME_FADE_EXTENSION).roundToPx() - belowPages, background.toArgb(),
        )
    }

    Box(modifier.background(background)) {
        BoxWithConstraints(
            Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom))
                .padding(bottom = reservedBottom),
        ) {
            val themedPopups = remember(popups, darkMode, settings.eInkMode, audioSettings, settings.popupScale) {
                popups.withLookupPopupVisualOptions(darkMode, settings.eInkMode, audioSettings, settings.popupScale)
            }
            val payloads = readerLookupPopupFramePayloads(
                popups = themedPopups,
                histories = popupSession.histories,
                viewport = ReaderLookupPopupViewport(maxWidth.value.toDouble(), maxHeight.value.toDouble()),
                sasayakiWasPaused = false,
                sasayakiIsPlaying = false,
                iframeUrl = popupFrame.url,
                rootSelectionHighlight = null,
            )
            val highlightColor = MaterialTheme.colorScheme.primary
            AndroidView(
                factory = { layout },
                modifier = Modifier.fillMaxSize(),
                update = {
                    it.popupFrames = payloads
                    it.installPopupHost(popupSession.bridge, popupFrame.resourceHandler)
                    it.pages.animate = !settings.eInkMode
                    it.pages.gesturesEnabled = !choosingCover
                    it.pages.underlineHighlight = settings.eInkMode
                    it.pages.highlightColor = if (settings.eInkMode) android.graphics.Color.BLACK else highlightColor.copy(alpha = 0.3f).toArgb()
                    it.pages.highlight = session.highlight
                    it.pages.chromeEdges = chromeEdges
                },
            )
            ReaderLookupPopupIframeSync(popupView, payloads, rootHighlight = null)
            if (choosingCover) PdfCoverCropOverlay(
                onCancel = { choosingCover = false },
                onConfirm = { box ->
                    choosingCover = false
                    val target = layout.pages.pageRegion(box)
                    scope.launch {
                        val saved = target != null && viewModel.setCover(session, target.first, target.second)
                        coverNotice = if (saved) R.string.pdf_cover_updated else R.string.pdf_cover_failed
                    }
                },
            )
        }
        if (!choosingCover) {
            // The page can have any color, so the controls stand on the reader's. It fades out like behind an EPUB's
            if (!focusMode) {
                PdfChromeBackdrop(background, topHeight, atTop = true, settings.eInkMode, Modifier.align(Alignment.TopCenter))
                PdfChromeBackdrop(background, bottomHeight, atTop = false, settings.eInkMode, Modifier.align(Alignment.BottomCenter))
            }
            ReaderTopInfo(
                state = chrome,
                settings = if (focusMode) chromeSettings.copy(alwaysShowProgress = false) else chromeSettings,
                progressDisplay = progressDisplay,
                colors = colors,
                onStatisticsToggle = if (settings.showStatisticsToggle) ::toggleTracking else null,
                statisticsTracking = session.statistics?.isTracking == true,
                onJumpBack = null,
                onJumpForward = null,
                onSasayakiToggle = null,
                sasayakiPlaying = false,
                visibility = visibility,
                metrics = topMetrics,
                modifier = Modifier.align(Alignment.TopCenter).padding(top = if (focusMode) 0.dp else topPadding).padding(horizontal = 15.dp),
            )
            if (focusMode && reservedBottom > 0.dp) ReaderBottomSafeProgress(
                state = chrome,
                settings = chromeSettings,
                progressDisplay = progressDisplay,
                colors = colors,
                metrics = bottomMetrics,
                focusMode = true,
                sasayakiPlaybackControls = ReaderSasayakiBottomPlaybackControls(visible = false, 0, 0, 0, 0),
                sasayakiPlaying = false,
                onTapSafeArea = { tappedNothing(Float.MAX_VALUE) },
                onSasayakiSkipBackward = {},
                onSasayakiTogglePlayback = {},
                onSasayakiSkipForward = {},
                onRestartSentence = {},
                modifier = Modifier.align(Alignment.BottomCenter),
            )
            ReaderBottomChrome(
                state = chrome,
                settings = chromeSettings,
                layout = chromeLayout,
                progressDisplay = progressDisplay,
                colors = colors,
                onClose = onClose,
                onMenu = { showMenu = !showMenu },
                menuExpanded = showMenu,
                onDismissMenu = { showMenu = false },
                onGoTo = {
                    showMenu = false
                    session.loadOutline()
                    sheet = PdfSheet.Contents
                },
                onDisplaySettings = {
                    showMenu = false
                    sheet = PdfSheet.Display
                },
                onReadingSettings = {
                    showMenu = false
                    sheet = PdfSheet.Settings
                },
                onStatistics = if (session.statistics != null) {
                    {
                        showMenu = false
                        sheet = PdfSheet.Statistics
                    }
                } else null,
                onSasayaki = null,
                onPdfCover = {
                    showMenu = false
                    closePopups()
                    focusMode = true
                    choosingCover = true
                },
                metrics = bottomMetrics,
                visible = visibility.showBottomChrome,
                modifier = Modifier.align(Alignment.BottomCenter),
            )
        }
        PdfOcrProgress(
            wholeBook = session.ocr.wholeBook,
            isRecognizingPage = session.isLoadingText || session.ocr.repeatedPage == session.page,
            isUpscalingPage = session.upscaling.isBusy,
            onStopWholeBook = session.ocr::stopWholeBook,
            modifier = Modifier.align(Alignment.TopCenter).padding(
                top = 12.dp + if (focusMode) cutout else topPadding + readerTopChromeInfoHeight(chromeSettings.showTitle, readerShowsProgressInTopInfo(chromeSettings)),
            ),
        )
        coverNotice?.let { notice ->
            LaunchedEffect(notice) {
                delay(1_500)
                coverNotice = null
            }
            Surface(
                Modifier.align(Alignment.Center), shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.inverseSurface,
            ) { Text(stringResource(notice), Modifier.padding(horizontal = 20.dp, vertical = 12.dp)) }
        }
    }

    when (sheet) {
        PdfSheet.Contents -> {
            LaunchedEffect(session) { session.loadOutline() }
            PdfContentsSheet(session.page, session.pageCount, session.outline, ::jumpTo) { sheet = null }
        }
        PdfSheet.Settings -> PdfSettingsSheet(
            settings = pdfSettings,
            onChange = viewModel::updateSettings,
            ocr = session.ocr,
            upscaling = session.upscaling,
            onRepeatPage = {
                sheet = null
                closePopups()
                session.ocr.repeat(session.page)
            },
            onForceOcr = {
                closePopups()
                session.ocr.force(it)
            },
            onUseMangaModel = {
                closePopups()
                session.ocr.useMangaModel(it)
            },
            onRecognizeWholeBook = {
                sheet = null
                session.ocr.recognizeWholeBook()
            },
            onDismiss = { sheet = null },
        )
        PdfSheet.Display -> DisplaySettingsSheet(onDismiss = { sheet = null })
        PdfSheet.Statistics -> session.statistics?.let { statistics ->
            ReaderStatisticsSheet(
                state = statistics,
                currentCharacter = 0,
                currentChapterEndCharacter = 0,
                totalCharacters = 0,
                progressDisplay = progressDisplay,
                onToggleTracking = ::toggleTracking,
                onDismiss = { sheet = null },
                note = stringResource(R.string.pdf_statistics_note),
            )
        }
        null -> Unit
    }
    session.ocr.missingPack?.let { PdfOcrModelDialog(it, session.ocr::dismissOffer) }
    session.ocr.error?.let {
        HoshiAlertDialog(
            onDismissRequest = { session.ocr.error = null },
            title = { Text(stringResource(R.string.dialog_error_title)) },
            text = { ErrorDetailsText(stringResource(R.string.pdf_ocr_failed).withErrorDetails(it)) },
            confirmButton = { TextButton(onClick = { session.ocr.error = null }) { Text(stringResource(R.string.action_ok)) } },
        )
    }
    AnkiOperationErrorDialog(ankiError) { ankiError = null }
    AnkiOperationErrorDialog(ankiWarning, R.string.anki_sync_failed) { ankiWarning = null }
}

/** The same fade as `reader.css` draws in an EPUB. E-ink screens show no gradients, so it's solid there. */
@Composable
private fun PdfChromeBackdrop(color: Color, depth: Dp, atTop: Boolean, solid: Boolean, modifier: Modifier) {
    val colors = listOf(color, color.copy(alpha = 0f))
    Box(
        if (solid) modifier.fillMaxWidth().height(depth).background(color)
        else modifier.fillMaxWidth().height(depth + CHROME_FADE_EXTENSION).background(Brush.verticalGradient(if (atTop) colors else colors.reversed())),
    )
}

private val CHROME_FADE_EXTENSION = 48.dp
