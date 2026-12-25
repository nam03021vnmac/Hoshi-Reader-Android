package moe.antimony.hoshi.features.pdf.reader

import android.graphics.BlendMode
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.Shader
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.core.graphics.withTranslation

/** Where the controls cover the pages, in pixels from the top and bottom of the view. */
internal data class PdfChromeEdges(val top: Int, val bottom: Int, val background: Int)

/**
 * Blurs the pages behind the controls as `reader.css` does in an EPUB: strongly near the edge of the screen, then
 * lightly, and not at all where the controls' background ends.
 */
@RequiresApi(Build.VERSION_CODES.S)
internal class PdfChromeBlur(private val density: Float) {
    private val content = RenderNode("pdf pages")
    private val bands = listOf(Band(atTop = true), Band(atTop = false))

    fun draw(canvas: Canvas, width: Int, height: Int, edges: PdfChromeEdges, drawContent: (Canvas) -> Unit) {
        content.record(width, height, drawContent)
        canvas.drawRenderNode(content)
        bands.forEach { it.draw(canvas, width, height, edges) }
    }

    fun release() {
        content.discardDisplayList()
        bands.forEach { it.release() }
    }

    private inner class Band(private val atTop: Boolean) {
        // The light one is below, it reaches further
        private val layers = listOf(Layer(FINE_BLUR_DP, 0.68f, 0.96f), Layer(WIDE_BLUR_DP, 0.32f, 0.68f))

        fun draw(canvas: Canvas, width: Int, height: Int, edges: PdfChromeEdges) {
            val depth = (if (atTop) edges.top else edges.bottom).coerceAtMost(height)
            if (depth <= 0) return
            val top = if (atTop) 0 else height - depth
            layers.forEach { it.draw(canvas, width, top, depth, atTop, edges.background) }
        }

        fun release() = layers.forEach { it.node.discardDisplayList() }
    }

    private inner class Layer(private val sigmaDp: Float, private val solidUntil: Float, private val clearFrom: Float) {
        val node = RenderNode("pdf controls blur")
        private var depth = 0

        fun draw(canvas: Canvas, width: Int, top: Int, depth: Int, atTop: Boolean, background: Int) {
            if (this.depth != depth) {
                this.depth = depth
                node.setRenderEffect(effect(depth.toFloat(), atTop))
            }
            node.record(width, depth) {
                it.drawColor(background)
                it.translate(0f, -top.toFloat())
                it.drawRenderNode(content)
            }
            canvas.withTranslation(y = top.toFloat()) { drawRenderNode(node) }
        }

        private fun effect(depth: Float, atTop: Boolean): RenderEffect {
            // CSS gives the standard deviation, Android turns a radius into one
            val radius = (sigmaDp * density - 0.5f) / 0.57735f
            val mask = LinearGradient(
                0f, if (atTop) 0f else depth, 0f, if (atTop) depth else 0f,
                intArrayOf(Color.BLACK, Color.TRANSPARENT), floatArrayOf(solidUntil, clearFrom), Shader.TileMode.CLAMP,
            )
            return RenderEffect.createBlendModeEffect(
                RenderEffect.createBlurEffect(radius, radius, Shader.TileMode.CLAMP), RenderEffect.createShaderEffect(mask), BlendMode.DST_IN,
            )
        }
    }

    private inline fun RenderNode.record(width: Int, height: Int, draw: (Canvas) -> Unit) {
        setPosition(0, 0, width, height)
        val canvas = beginRecording(width, height)
        try {
            draw(canvas)
        } finally {
            endRecording()
        }
    }

    private companion object {
        const val WIDE_BLUR_DP = 5f
        const val FINE_BLUR_DP = 1.5f
    }
}
