// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.adaptive

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.BoxWithConstraintsScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.emptyFlow
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.window.layout.FoldingFeature
import androidx.window.layout.WindowInfoTracker
import androidx.window.layout.WindowLayoutInfo
import androidx.window.layout.WindowMetricsCalculator

/**
 * The current [WindowModel], provided once by the activity shell ([rememberWindowModel]). Null outside the app
 * shell (previews, tests): consumers fall back to their constraints.
 */
val LocalWindowModel = compositionLocalOf<WindowModel?> { null }

/**
 * Observes Jetpack WindowManager for this activity: window metrics (re-read on every configuration change, which
 * MainActivity handles itself for fold/unfold/resize) and the FoldingFeature stream (posture changes do not change
 * the configuration, so they arrive only through [WindowInfoTracker]).
 */
@Composable
fun rememberWindowModel(): WindowModel {
    val context = LocalContext.current
    val activity = remember(context) { context.findHostActivity() }
    val configuration = LocalConfiguration.current
    val density = LocalDensity.current.density
    val layoutFlow = remember(activity) {
        activity?.let { WindowInfoTracker.getOrCreate(it).windowLayoutInfo(it) } ?: emptyFlow()
    }
    val layoutInfo by layoutFlow.collectAsStateWithLifecycle(initialValue = null as WindowLayoutInfo?)
    val bounds = remember(configuration, activity) {
        activity?.let { WindowMetricsCalculator.getOrCreate().computeCurrentWindowMetrics(it).bounds }
    }
    val widthDp = bounds?.let { it.width() / density } ?: configuration.screenWidthDp.toFloat()
    val heightDp = bounds?.let { it.height() / density } ?: configuration.screenHeightDp.toFloat()
    val fold = layoutInfo?.displayFeatures?.filterIsInstance<FoldingFeature>()?.firstOrNull()
    return WindowModel(
        widthDp = widthDp,
        heightDp = heightDp,
        hinge = fold?.let {
            WindowModels.hinge(
                leftPx = it.bounds.left, topPx = it.bounds.top, rightPx = it.bounds.right, bottomPx = it.bounds.bottom,
                density = density,
                horizontal = it.orientation == FoldingFeature.Orientation.HORIZONTAL,
                halfOpened = it.state == FoldingFeature.State.HALF_OPENED,
                separating = it.isSeparating,
                fullOcclusion = it.occlusionType == FoldingFeature.OcclusionType.FULL,
            )
        },
        fontScale = configuration.fontScale,
        inMultiWindow = activity?.isInMultiWindowMode == true,
    )
}

/** Pure conversion of a FoldingFeature's raw values (pixels) into the dp model. */
object WindowModels {
    fun hinge(
        leftPx: Int,
        topPx: Int,
        rightPx: Int,
        bottomPx: Int,
        density: Float,
        horizontal: Boolean,
        halfOpened: Boolean,
        separating: Boolean,
        fullOcclusion: Boolean,
    ): Hinge = Hinge(
        bounds = RectDp(leftPx / density, topPx / density, rightPx / density, bottomPx / density),
        orientation = if (horizontal) HingeOrientation.HORIZONTAL else HingeOrientation.VERTICAL,
        halfOpened = halfOpened,
        separating = separating,
        occluding = fullOcclusion,
    )
}

/** Size, posture and hinge of a sub-area of the window (for example the Photos destination beside the rail). */
data class AreaInfo(val widthDp: Float, val heightDp: Float, val posture: Posture, val localHinge: Hinge?)

/**
 * Measures its own position in the window and hands its content the hinge in local coordinates, so pane splits
 * line up with the physical fold even with a navigation rail or insets in front of the area.
 */
@Composable
fun HingeAwareArea(modifier: Modifier = Modifier, content: @Composable BoxWithConstraintsScope.(AreaInfo) -> Unit) {
    val window = LocalWindowModel.current
    val density = LocalDensity.current.density
    var origin by remember { mutableStateOf(Offset.Zero) }
    BoxWithConstraints(modifier.onGloballyPositioned { origin = it.positionInWindow() }) {
        val w = maxWidth.value
        val h = maxHeight.value
        val local = window?.hinge?.localTo(origin.x / density, origin.y / density, w, h)
        content(AreaInfo(w, h, window?.posture ?: Posture.FLAT, local))
    }
}

internal tailrec fun Context.findHostActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findHostActivity()
    else -> null
}
