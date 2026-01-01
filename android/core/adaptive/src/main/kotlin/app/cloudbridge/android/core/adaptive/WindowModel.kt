// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.adaptive

import kotlin.math.max
import kotlin.math.min

/**
 * Pure model of the window the app is drawn in. Everything here is plain Kotlin so layout decisions are unit-tested
 * on the JVM; [rememberWindowModel] fills it from Jetpack WindowManager on the device.
 *
 * Coordinates and sizes are in dp. Hinge bounds are in window coordinates (origin at the window's top-left).
 */

/** Width buckets (Material 3 window size classes, plus LARGE for desktop/DeX windows). */
enum class WidthClass { COMPACT, MEDIUM, EXPANDED, LARGE }

/** Height buckets (Material 3 window size classes). */
enum class HeightClass { COMPACT, MEDIUM, EXPANDED }

/**
 * Device posture as the layout cares about it.
 * - [FLAT]: no fold, a fold opened flat, or a fold the window does not cross.
 * - [TABLETOP]: half-opened with a horizontal hinge (the laptop shape): content above, controls below.
 * - [BOOK]: half-opened with a vertical hinge: two pages, one on each side.
 */
enum class Posture { FLAT, TABLETOP, BOOK }

enum class HingeOrientation { HORIZONTAL, VERTICAL }

data class RectDp(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val width: Float get() = right - left
    val height: Float get() = bottom - top

    /** Intersection with [other], or null when they do not overlap. */
    fun intersect(other: RectDp): RectDp? {
        val l = max(left, other.left)
        val t = max(top, other.top)
        val r = min(right, other.right)
        val b = min(bottom, other.bottom)
        return if (r < l || b < t) null else RectDp(l, t, r, b)
    }

    fun offset(dx: Float, dy: Float): RectDp = RectDp(left + dx, top + dy, right + dx, bottom + dy)
}

/**
 * A fold or hinge crossing the window (from WindowManager's FoldingFeature).
 * @param halfOpened FoldingFeature.State.HALF_OPENED.
 * @param separating FoldingFeature.isSeparating: content should not straddle it (half-opened, or a physical gap).
 * @param occluding FoldingFeature.OcclusionType.FULL: the hinge hides pixels under [bounds].
 */
data class Hinge(
    val bounds: RectDp,
    val orientation: HingeOrientation,
    val halfOpened: Boolean,
    val separating: Boolean,
    val occluding: Boolean,
) {
    /** Whether layouts must keep content off the hinge line. */
    val avoid: Boolean get() = separating || occluding || halfOpened
}

data class WindowModel(
    val widthDp: Float,
    val heightDp: Float,
    val hinge: Hinge? = null,
    /** User font scale (1.0 = default, 2.0 = 200%). */
    val fontScale: Float = 1f,
    /** True while the app shares the screen with another app (split-screen, pop-up, freeform). */
    val inMultiWindow: Boolean = false,
) {
    val widthClass: WidthClass get() = widthClassOf(widthDp)
    val heightClass: HeightClass get() = heightClassOf(heightDp)
    val posture: Posture get() = postureOf(hinge)

    companion object {
        const val MEDIUM_MIN_WIDTH = 600f
        const val EXPANDED_MIN_WIDTH = 840f
        const val LARGE_MIN_WIDTH = 1200f
        const val MEDIUM_MIN_HEIGHT = 480f
        const val EXPANDED_MIN_HEIGHT = 900f

        fun widthClassOf(widthDp: Float): WidthClass = when {
            widthDp >= LARGE_MIN_WIDTH -> WidthClass.LARGE
            widthDp >= EXPANDED_MIN_WIDTH -> WidthClass.EXPANDED
            widthDp >= MEDIUM_MIN_WIDTH -> WidthClass.MEDIUM
            else -> WidthClass.COMPACT
        }

        fun heightClassOf(heightDp: Float): HeightClass = when {
            heightDp >= EXPANDED_MIN_HEIGHT -> HeightClass.EXPANDED
            heightDp >= MEDIUM_MIN_HEIGHT -> HeightClass.MEDIUM
            else -> HeightClass.COMPACT
        }

        fun postureOf(hinge: Hinge?): Posture = when {
            hinge == null || !hinge.halfOpened -> Posture.FLAT
            hinge.orientation == HingeOrientation.HORIZONTAL -> Posture.TABLETOP
            else -> Posture.BOOK
        }
    }
}

/**
 * The hinge expressed in a child area's own coordinates, or null when it does not cross that area.
 * [originX]/[originY] are the area's position in the window; [width]/[height] its size (all dp).
 */
fun Hinge.localTo(originX: Float, originY: Float, width: Float, height: Float): Hinge? {
    val local = bounds.offset(-originX, -originY)
    val clipped = local.intersect(RectDp(0f, 0f, width, height)) ?: return null
    // A hinge that only touches the area's edge does not split it.
    val crosses = when (orientation) {
        HingeOrientation.VERTICAL -> clipped.left > 0f && clipped.right < width && clipped.height > 0f
        HingeOrientation.HORIZONTAL -> clipped.top > 0f && clipped.bottom < height && clipped.width > 0f
    }
    return if (crosses) copy(bounds = clipped) else null
}
