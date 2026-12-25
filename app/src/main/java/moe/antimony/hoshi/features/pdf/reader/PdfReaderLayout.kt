package moe.antimony.hoshi.features.pdf.reader

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.view.MotionEvent
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.FrameLayout
import moe.antimony.hoshi.features.dictionary.LookupPopupIframeWebViewClient
import moe.antimony.hoshi.features.dictionary.lookupPopupIframeHostHtml
import moe.antimony.hoshi.features.reader.ReaderLookupPopupBridgeCallbackHolder
import moe.antimony.hoshi.features.reader.ReaderLookupPopupFramePayload
import moe.antimony.hoshi.features.reader.ReaderLookupPopupResourceHandler
import moe.antimony.hoshi.features.reader.ReaderLookupPopupWebBridge
import moe.antimony.hoshi.features.reader.readerLookupPopupTouchBlocksReaderGesture
import moe.antimony.hoshi.ui.theme.HoshiWebView
import moe.antimony.hoshi.webview.applyHoshiWebViewSecurityDefaults

/** The pages with the lookup popups above them. Touches beside the popups go to the pages. */
@SuppressLint("ViewConstructor")
internal class PdfReaderLayout(context: Context, val pages: PdfPagesView) : FrameLayout(context) {
    var popupFrames: List<ReaderLookupPopupFramePayload> = emptyList()

    /** Called with the web view once its page has loaded, and with null when it's gone. */
    var onPopupHostChanged: (WebView?) -> Unit = {}
    private var popupHost: WebView? = null
    private var bridge: ReaderLookupPopupBridgeCallbackHolder? = null
    private var resourceHandler: ReaderLookupPopupResourceHandler? = null
    private var released = false

    private val popupContainer = object : FrameLayout(context) {
        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
            val density = resources.displayMetrics.density
            if (event.actionMasked == MotionEvent.ACTION_DOWN &&
                !readerLookupPopupTouchBlocksReaderGesture(popupFrames, (event.x / density).toDouble(), (event.y / density).toDouble())
            ) return false
            return super.dispatchTouchEvent(event)
        }
    }

    init {
        addView(pages, matchParent())
        addView(popupContainer, matchParent())
    }

    fun installPopupHost(bridge: ReaderLookupPopupBridgeCallbackHolder, resourceHandler: ReaderLookupPopupResourceHandler) {
        if (released || bridge === this.bridge && resourceHandler === this.resourceHandler) return
        this.bridge = bridge
        this.resourceHandler = resourceHandler
        createPopupHost()
    }

    private fun createPopupHost() {
        removePopupHost()
        val bridge = bridge ?: return
        val resourceHandler = resourceHandler ?: return
        val host = HoshiWebView(context).apply {
            applyHoshiWebViewSecurityDefaults()
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            setBackgroundColor(Color.TRANSPARENT)
            ReaderLookupPopupWebBridge.install(this, bridge)
            webViewClient = LookupPopupIframeWebViewClient(
                resourceHandler,
                onRendererGone = { view ->
                    if (view === popupHost) createPopupHost()
                    true
                },
                onPageLoaded = { view, _ -> if (view === popupHost) onPopupHostChanged(view) },
            )
        }
        popupHost = host
        popupContainer.addView(host, matchParent())
        host.loadDataWithBaseURL(HOST_URL, lookupPopupIframeHostHtml(), "text/html", "UTF-8", null)
    }

    private fun removePopupHost() {
        val host = popupHost ?: return
        popupHost = null
        onPopupHostChanged(null)
        popupContainer.removeView(host)
        host.destroy()
    }

    fun release() {
        released = true
        removePopupHost()
    }

    private fun matchParent() = LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)

    private companion object {
        const val HOST_URL = "https://appassets.androidplatform.net/pdf/iframe-host.html"
    }
}
