// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.designsystem

import android.content.Context
import android.provider.Settings
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize

/**
 * Motion tokens (docs/UX_FOLD.md §Motion). CloudBridge motion is "tide": photos move with weight and settle without
 * bounce; chrome fades rather than flies. Every spec goes through [MotionScheme] so reduced motion (system animator
 * scale 0, or the "Remove animations" accessibility setting) turns movement into instant cuts everywhere at once.
 */
object MotionTokens {
    // Durations (ms).
    const val SHORT = 120
    const val MEDIUM = 240
    const val LONG = 380
    const val EXTRA_LONG = 500

    // Material 3 emphasized easing family.
    val Emphasized: Easing = CubicBezierEasing(0.2f, 0f, 0f, 1f)
    val EmphasizedDecelerate: Easing = CubicBezierEasing(0.05f, 0.7f, 0.1f, 1f)
    val EmphasizedAccelerate: Easing = CubicBezierEasing(0.3f, 0f, 0.8f, 0.15f)
    val Standard: Easing = CubicBezierEasing(0.2f, 0f, 0f, 1f)

    /** No-bounce spring for spatial movement of photos (shared elements, pane resizes). */
    const val SPATIAL_DAMPING = Spring.DampingRatioNoBouncy
    const val SPATIAL_STIFFNESS = 380f

    /** Predictive back: how much the viewer shrinks at full gesture progress, and the corner it gains. */
    const val BACK_MIN_SCALE = 0.86f
    const val BACK_MAX_CORNER_DP = 28f
}

/** True when the user asked the system for no (or no non-essential) animation. */
fun isReducedMotion(animatorDurationScale: Float, transitionAnimationScale: Float): Boolean =
    animatorDurationScale == 0f || transitionAnimationScale == 0f

/** Reads the global animation scales (the "Remove animations" accessibility switch sets them to 0). */
fun systemReducedMotion(context: Context): Boolean {
    val resolver = context.contentResolver
    return isReducedMotion(
        Settings.Global.getFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f),
        Settings.Global.getFloat(resolver, Settings.Global.TRANSITION_ANIMATION_SCALE, 1f),
    )
}

/** Provided by [CloudBridgeTheme]; true disables shared elements, slides and scale effects. */
val LocalReducedMotion = compositionLocalOf { false }

/**
 * The system preference, re-read on every configuration change and whenever [refreshKey] changes (the shell passes
 * a counter bumped on each resume, so a change made in system settings applies when the user comes back).
 */
@Composable
fun rememberSystemReducedMotion(refreshKey: Any? = null): Boolean {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    return remember(context, configuration, refreshKey) { systemReducedMotion(context) }
}

/** Motion specs resolved for the current reduced-motion preference. */
class MotionScheme(val reduced: Boolean) {
    fun <T> spatial(): FiniteAnimationSpec<T> =
        if (reduced) snap() else spring(dampingRatio = MotionTokens.SPATIAL_DAMPING, stiffness = MotionTokens.SPATIAL_STIFFNESS)

    fun <T> effects(durationMs: Int = MotionTokens.MEDIUM): FiniteAnimationSpec<T> =
        if (reduced) snap() else tween(durationMs, easing = MotionTokens.Standard)

    fun <T> enter(durationMs: Int = MotionTokens.LONG): FiniteAnimationSpec<T> =
        if (reduced) snap() else tween(durationMs, easing = MotionTokens.EmphasizedDecelerate)

    fun <T> exit(durationMs: Int = MotionTokens.MEDIUM): FiniteAnimationSpec<T> =
        if (reduced) snap() else tween(durationMs, easing = MotionTokens.EmphasizedAccelerate)

    /** A pane (library, details) arriving from its edge. */
    fun paneEnter(fromStart: Boolean): EnterTransition =
        if (reduced) EnterTransition.None
        else fadeIn(enter()) + slideInHorizontally(enter<IntOffset>()) { w -> if (fromStart) -w / 6 else w / 6 }

    fun paneExit(toStart: Boolean): ExitTransition =
        if (reduced) ExitTransition.None
        else fadeOut(exit()) + slideOutHorizontally(exit<IntOffset>()) { w -> if (toStart) -w / 6 else w / 6 }

    /** Grid -> viewer on a single pane when no shared element is available. */
    fun viewerEnter(): EnterTransition =
        if (reduced) EnterTransition.None else fadeIn(enter()) + scaleIn(enter(), initialScale = 0.94f)

    fun viewerExit(): ExitTransition =
        if (reduced) ExitTransition.None else fadeOut(exit()) + scaleOut(exit(), targetScale = 0.94f)

    fun sizeSpec(): FiniteAnimationSpec<IntSize> = spatial()

    companion object {
        val Default = MotionScheme(reduced = false)
        val Reduced = MotionScheme(reduced = true)
    }
}

/** The motion scheme for the current composition. */
@Composable
fun motionScheme(): MotionScheme = if (LocalReducedMotion.current) MotionScheme.Reduced else MotionScheme.Default
