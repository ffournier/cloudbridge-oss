// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.designsystem

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntSize

/**
 * Pinch and double-tap zoom. At 1x, single-finger drags are left to the parent pager so swiping between photos
 * works; once zoomed, drags pan the image.
 *
 * [saveState] keeps zoom and pan in saved instance state (fold/unfold, process death). Callers showing content that
 * must leave nothing behind (the private gallery) pass `false`.
 */
@Composable
fun ZoomableBox(
    modifier: Modifier = Modifier,
    maxScale: Float = 6f,
    saveState: Boolean = true,
    content: @Composable () -> Unit,
) {
    var scale by if (saveState) rememberSaveable { mutableFloatStateOf(1f) } else remember { mutableFloatStateOf(1f) }
    var offsetX by if (saveState) rememberSaveable { mutableFloatStateOf(0f) } else remember { mutableFloatStateOf(0f) }
    var offsetY by if (saveState) rememberSaveable { mutableFloatStateOf(0f) } else remember { mutableFloatStateOf(0f) }
    var size by remember { mutableStateOf(IntSize.Zero) }

    fun clamp(x: Float, y: Float, s: Float): Offset {
        val maxX = (size.width * (s - 1f)) / 2f
        val maxY = (size.height * (s - 1f)) / 2f
        return Offset(x.coerceIn(-maxX, maxX), y.coerceIn(-maxY, maxY))
    }

    Box(
        modifier
            .onSizeChanged { size = it }
            .pointerInput(Unit) {
                detectTapGestures(onDoubleTap = { tap ->
                    if (scale > 1f) {
                        scale = 1f; offsetX = 0f; offsetY = 0f
                    } else {
                        val target = 2.5f
                        val center = Offset(size.width / 2f, size.height / 2f)
                        val o = clamp((center.x - tap.x) * (target - 1f), (center.y - tap.y) * (target - 1f), target)
                        scale = target; offsetX = o.x; offsetY = o.y
                    }
                })
            }
            .pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    do {
                        val event = awaitPointerEvent()
                        val fingers = event.changes.count { it.pressed }
                        if (fingers >= 2 || scale > 1f) {
                            val newScale = (scale * event.calculateZoom()).coerceIn(1f, maxScale)
                            val pan = event.calculatePan()
                            val o = clamp(offsetX + pan.x, offsetY + pan.y, newScale)
                            scale = newScale; offsetX = o.x; offsetY = o.y
                            event.changes.forEach { if (it.positionChanged()) it.consume() }
                        }
                    } while (event.changes.any { it.pressed })
                }
            }
            .graphicsLayer {
                scaleX = scale; scaleY = scale
                translationX = offsetX; translationY = offsetY
            },
        contentAlignment = Alignment.Center,
    ) { content() }
}
