package moe.antimony.hoshi.features.pdf.reader

import android.graphics.RectF
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import moe.antimony.hoshi.R
import moe.antimony.hoshi.features.bookshelf.BookCoverAspectRatio

/** The box a cover is cut out with. It keeps the shape of the covers on the shelf and stays on screen. */
internal data class PdfCoverBox(val centerX: Float, val centerY: Float, val width: Float, val viewWidth: Float, val viewHeight: Float) {
    val height: Float get() = width / BookCoverAspectRatio
    val rect: Rect get() = Rect(centerX - width / 2, centerY - height / 2, centerX + width / 2, centerY + height / 2)

    fun moved(dx: Float, dy: Float) = copy(centerX = centerX + dx, centerY = centerY + dy).clamped()

    /** Follows a corner that's dragged outwards by [dx], [dy] while the opposite corner stays. */
    fun resized(corner: Corner, dx: Float, dy: Float, minimum: Float): PdfCoverBox {
        val outward = (dx * corner.x + dy * corner.y * BookCoverAspectRatio) / 2
        val anchorX = centerX - corner.x * width / 2
        val anchorY = centerY - corner.y * height / 2
        val roomX = if (corner.x > 0) viewWidth - anchorX else anchorX
        val roomY = if (corner.y > 0) viewHeight - anchorY else anchorY
        val largest = minOf(roomX, roomY * BookCoverAspectRatio)
        val target = (width + outward).coerceIn(minOf(minimum, largest), largest)
        return copy(
            centerX = anchorX + corner.x * target / 2,
            centerY = anchorY + corner.y * target / BookCoverAspectRatio / 2,
            width = target,
        )
    }

    private fun clamped() = copy(
        centerX = centerX.coerceIn(width / 2, viewWidth - width / 2),
        centerY = centerY.coerceIn(height / 2, viewHeight - height / 2),
    )

    enum class Corner(val x: Int, val y: Int) { TopLeft(-1, -1), TopRight(1, -1), BottomLeft(-1, 1), BottomRight(1, 1) }

    companion object {
        fun initial(viewWidth: Float, viewHeight: Float): PdfCoverBox {
            val width = minOf(viewWidth, viewHeight * BookCoverAspectRatio) * 0.6f
            return PdfCoverBox(viewWidth / 2, viewHeight / 2, width, viewWidth, viewHeight)
        }
    }
}

@Composable
internal fun PdfCoverCropOverlay(onCancel: () -> Unit, onConfirm: (RectF) -> Unit, modifier: Modifier = Modifier) {
    BackHandler(onBack = onCancel)
    BoxWithConstraints(modifier.fillMaxSize()) {
        val density = LocalDensity.current
        val viewWidth = constraints.maxWidth.toFloat()
        val viewHeight = constraints.maxHeight.toFloat()
        var box by remember(viewWidth, viewHeight) { mutableStateOf(PdfCoverBox.initial(viewWidth, viewHeight)) }
        val handle = with(density) { 32.dp.toPx() }
        val minimum = with(density) { 60.dp.toPx() }
        Canvas(
            Modifier.fillMaxSize()
                .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
                .pointerInput(viewWidth, viewHeight) {
                    var corner: PdfCoverBox.Corner? = null
                    var moving = false
                    detectDragGestures(
                        onDragStart = { start ->
                            corner = PdfCoverBox.Corner.entries.minByOrNull { (start - box.corner(it)).getDistance() }
                                ?.takeIf { (start - box.corner(it)).getDistance() < handle }
                            moving = corner == null && box.rect.contains(start)
                        },
                    ) { change, drag ->
                        change.consume()
                        corner?.let { box = box.resized(it, drag.x, drag.y, minimum) }
                            ?: if (moving) box = box.moved(drag.x, drag.y) else Unit
                    }
                },
        ) {
            val rect = box.rect
            drawRect(Color.Black.copy(alpha = 0.55f))
            drawRect(Color.Black, rect.topLeft, rect.size, blendMode = BlendMode.Clear)
            drawRect(Color.White, rect.topLeft, rect.size, style = Stroke(2.dp.toPx()))
            PdfCoverBox.Corner.entries.forEach {
                val side = 16.dp.toPx()
                drawRoundRect(Color.White, box.corner(it) - Offset(side / 2, side / 2), Size(side, side), CornerRadius(4.dp.toPx()))
            }
        }
        Box(Modifier.fillMaxSize().safeDrawingPadding().padding(16.dp)) {
            Surface(Modifier.align(Alignment.TopCenter), shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surface) {
                Text(stringResource(R.string.pdf_cover_hint), Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
            }
            Row(Modifier.align(Alignment.BottomCenter), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                FilledTonalButton(onClick = onCancel) { Text(stringResource(R.string.action_cancel)) }
                Button(onClick = { box.rect.let { onConfirm(RectF(it.left, it.top, it.right, it.bottom)) } }) {
                    Text(stringResource(R.string.pdf_cover_use))
                }
            }
        }
    }
}

private fun PdfCoverBox.corner(corner: PdfCoverBox.Corner) = Offset(centerX + corner.x * width / 2, centerY + corner.y * height / 2)
