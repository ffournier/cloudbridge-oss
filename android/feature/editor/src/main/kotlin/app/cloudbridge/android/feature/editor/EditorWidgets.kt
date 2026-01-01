// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.editor

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import app.cloudbridge.android.core.edit.CropMath
import app.cloudbridge.android.core.edit.CropRect
import app.cloudbridge.android.core.edit.Histogram
import app.cloudbridge.android.core.edit.Ranges
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Crop rectangle over the whole straightened frame: dims the outside, draws a rule-of-thirds grid and handles, and
 * reports drags in normalised frame units. Which handle a drag moves is decided where the finger lands.
 */
@Composable
internal fun CropOverlay(
    crop: CropRect,
    onDrag: (CropMath.Handle, Float, Float) -> Unit,
    onDragEnd: () -> Unit,
    modifier: Modifier,
) {
    val current by rememberUpdatedState(crop)
    val drag by rememberUpdatedState(onDrag)
    val end by rememberUpdatedState(onDragEnd)
    var handle by remember { mutableStateOf<CropMath.Handle?>(null) }
    val touch = 28.dp
    Canvas(
        modifier.semantics { contentDescription = "Crop area" }.pointerInput(Unit) {
            val slop = touch.toPx()
            detectDragGestures(
                onDragStart = { p -> handle = hit(p, current, size.width.toFloat(), size.height.toFloat(), slop) },
                onDragEnd = { handle = null; end() },
                onDragCancel = { handle = null; end() },
                onDrag = { change, amount ->
                    val h = handle ?: return@detectDragGestures
                    change.consume()
                    drag(h, amount.x / size.width, amount.y / size.height)
                },
            )
        },
    ) {
        val l = crop.x * size.width
        val t = crop.y * size.height
        val r = crop.right * size.width
        val b = crop.bottom * size.height
        val dim = Color.Black.copy(alpha = 0.6f)
        drawRect(dim, Offset.Zero, Size(size.width, t))
        drawRect(dim, Offset(0f, b), Size(size.width, size.height - b))
        drawRect(dim, Offset(0f, t), Size(l, b - t))
        drawRect(dim, Offset(r, t), Size(size.width - r, b - t))
        val grid = Color.White.copy(alpha = 0.45f)
        for (i in 1..2) {
            val x = l + (r - l) * i / 3f
            val y = t + (b - t) * i / 3f
            drawLine(grid, Offset(x, t), Offset(x, b), strokeWidth = 1.dp.toPx())
            drawLine(grid, Offset(l, y), Offset(r, y), strokeWidth = 1.dp.toPx())
        }
        drawRect(Color.White, Offset(l, t), Size(r - l, b - t), style = Stroke(1.5.dp.toPx()))
        val len = 18.dp.toPx()
        val w = 4.dp.toPx()
        fun corner(x: Float, y: Float, dx: Float, dy: Float) {
            drawLine(Color.White, Offset(x, y), Offset(x + dx * len, y), strokeWidth = w)
            drawLine(Color.White, Offset(x, y), Offset(x, y + dy * len), strokeWidth = w)
        }
        corner(l, t, 1f, 1f)
        corner(r, t, -1f, 1f)
        corner(l, b, 1f, -1f)
        corner(r, b, -1f, -1f)
    }
}

/** Handle under [p] (pixels in the overlay), preferring corners, then edges, then the inside (move). */
internal fun hit(p: Offset, crop: CropRect, w: Float, h: Float, slop: Float): CropMath.Handle? {
    val l = crop.x * w
    val t = crop.y * h
    val r = crop.right * w
    val b = crop.bottom * h
    val nearL = abs(p.x - l) <= slop
    val nearR = abs(p.x - r) <= slop
    val nearT = abs(p.y - t) <= slop
    val nearB = abs(p.y - b) <= slop
    val withinX = p.x in (l - slop)..(r + slop)
    val withinY = p.y in (t - slop)..(b + slop)
    return when {
        nearL && nearT -> CropMath.Handle.TOP_LEFT
        nearR && nearT -> CropMath.Handle.TOP_RIGHT
        nearL && nearB -> CropMath.Handle.BOTTOM_LEFT
        nearR && nearB -> CropMath.Handle.BOTTOM_RIGHT
        nearL && withinY -> CropMath.Handle.LEFT
        nearR && withinY -> CropMath.Handle.RIGHT
        nearT && withinX -> CropMath.Handle.TOP
        nearB && withinX -> CropMath.Handle.BOTTOM
        p.x in l..r && p.y in t..b -> CropMath.Handle.MOVE
        else -> null
    }
}

/**
 * Straighten dial: a ruler of degree ticks dragged sideways (fine control, 0.1° steps), double-tap to level. Snaps to
 * 0° when released within ±0.3°.
 */
@Composable
internal fun StraightenDial(degrees: Float, onChange: (Float) -> Unit, onDone: () -> Unit) {
    val value by rememberUpdatedState(degrees)
    val change by rememberUpdatedState(onChange)
    val done by rememberUpdatedState(onDone)
    var accum by remember { mutableFloatStateOf(0f) }
    val primary = MaterialTheme.colorScheme.primary
    val tick = MaterialTheme.colorScheme.onSurfaceVariant
    Box(
        Modifier.fillMaxWidth().height(48.dp).clip(RoundedCornerShape(8.dp)).background(MaterialTheme.colorScheme.surfaceContainerHighest)
            .semantics {
                contentDescription = "Straighten"
                stateDescription = String.format(Locale.ROOT, "%.1f degrees", degrees)
            }
            .pointerInput(Unit) {
                val pxPerDegree = 10.dp.toPx()
                detectHorizontalDragGestures(
                    onDragStart = { accum = value },
                    onDragEnd = {
                        if (abs(value) < 0.3f) change(0f)
                        done()
                    },
                    onDragCancel = { done() },
                    onHorizontalDrag = { c, dx ->
                        c.consume()
                        accum = Ranges.STRAIGHTEN.clamp(accum - dx / pxPerDegree)
                        change((accum * 10f).roundToInt() / 10f)
                    },
                )
            }
            .pointerInput(Unit) { detectTapGestures(onDoubleTap = { change(0f); done() }) },
    ) {
        Canvas(Modifier.fillMaxWidth().height(48.dp)) {
            val pxPerDegree = 10.dp.toPx()
            val cx = size.width / 2
            val start = (value - cx / pxPerDegree).toInt() - 1
            val endDeg = (value + cx / pxPerDegree).toInt() + 1
            for (d in start..endDeg) {
                if (d < -45 || d > 45) continue
                val x = cx + (d - value) * pxPerDegree
                val major = d % 5 == 0
                val hgt = if (major) size.height * 0.5f else size.height * 0.28f
                drawLine(tick.copy(alpha = if (major) 0.9f else 0.5f), Offset(x, (size.height - hgt) / 2), Offset(x, (size.height + hgt) / 2), strokeWidth = if (major) 2f else 1f)
            }
            drawLine(primary, Offset(cx, 4f), Offset(cx, size.height - 4f), strokeWidth = 3.dp.toPx())
        }
    }
}

/** Live histogram: luminance filled, red/green/blue as lines, on a translucent panel. */
@Composable
internal fun HistogramView(h: Histogram, modifier: Modifier) {
    Canvas(
        modifier.clip(RoundedCornerShape(6.dp)).background(Color.Black.copy(alpha = 0.55f))
            .semantics { contentDescription = "Histogram" },
    ) {
        val max = h.displayMax().toFloat()
        val w = size.width
        val ht = size.height
        fun y(count: Int) = ht - (count / max).coerceAtMost(1f) * ht * 0.95f
        val fill = Path().apply {
            moveTo(0f, ht)
            for (i in 0 until 256) lineTo(i / 255f * w, y(h.luma[i]))
            lineTo(w, ht)
            close()
        }
        drawPath(fill, Color.White.copy(alpha = 0.35f))
        listOf(h.red to Color(0xFFFF5252), h.green to Color(0xFF69F0AE), h.blue to Color(0xFF448AFF)).forEach { (bins, color) ->
            val path = Path().apply {
                moveTo(0f, y(bins[0]))
                for (i in 1 until 256) lineTo(i / 255f * w, y(bins[i]))
            }
            drawPath(path, color.copy(alpha = 0.85f), style = Stroke(1.dp.toPx()))
        }
    }
}
