// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.edit

import kotlin.math.cos
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * 2D affine map `x' = a·x + b·y + c`, `y' = d·x + e·y + f`. Coordinates are continuous pixel coordinates: the centre of
 * pixel (i, j) is (i + 0.5, j + 0.5), the same convention AGSL uses for `main(float2)` and child `eval`.
 */
data class Affine(val a: Double, val b: Double, val c: Double, val d: Double, val e: Double, val f: Double) {
    fun mapX(x: Double, y: Double): Double = a * x + b * y + c
    fun mapY(x: Double, y: Double): Double = d * x + e * y + f

    /** `this ∘ other`: apply [other] first, then this. */
    operator fun times(other: Affine): Affine = Affine(
        a = a * other.a + b * other.d,
        b = a * other.b + b * other.e,
        c = a * other.c + b * other.f + c,
        d = d * other.a + e * other.d,
        e = d * other.b + e * other.e,
        f = d * other.c + e * other.f + f,
    )

    /** First row (a, b, c): `x' = dot(rowX, (x, y, 1))`. */
    fun rowX(): FloatArray = floatArrayOf(a.toFloat(), b.toFloat(), c.toFloat())

    /** Second row (d, e, f): `y' = dot(rowY, (x, y, 1))`. */
    fun rowY(): FloatArray = floatArrayOf(d.toFloat(), e.toFloat(), f.toFloat())

    companion object {
        val IDENTITY = Affine(1.0, 0.0, 0.0, 0.0, 1.0, 0.0)
        fun translate(tx: Double, ty: Double) = Affine(1.0, 0.0, tx, 0.0, 1.0, ty)
        fun scale(sx: Double, sy: Double) = Affine(sx, 0.0, 0.0, 0.0, sy, 0.0)

        /** Rotation by [radians]; with y pointing down a positive angle turns clockwise on screen. */
        fun rotate(radians: Double): Affine {
            val cs = cos(radians)
            val sn = sin(radians)
            return Affine(cs, -sn, 0.0, sn, cs, 0.0)
        }
    }
}

/** Size of the frame after the quarter-turn rotation (flips and straighten keep the frame size). */
data class FrameSize(val width: Int, val height: Int)

/**
 * Resolved geometry of a recipe for a source of [srcWidth] × [srcHeight]: the full-resolution output size and the
 * map from output pixels back to source pixels. Shared by the CPU renderer and the GPU preview, so both sample the
 * source at exactly the same positions.
 */
class GeometryPlan(val geometry: Geometry, val srcWidth: Int, val srcHeight: Int) {
    init {
        require(srcWidth > 0 && srcHeight > 0) { "empty source" }
    }

    private val quarter = Math.floorMod(geometry.rotate90 / 90, 4)

    /** Oriented frame (after the quarter-turn rotation). */
    val frame: FrameSize = if (quarter % 2 == 1) FrameSize(srcHeight, srcWidth) else FrameSize(srcWidth, srcHeight)

    private val crop = geometry.crop.normalized()

    /** Full-resolution output size. */
    val outWidth: Int = max(1, (crop.w * frame.width).roundToInt())
    val outHeight: Int = max(1, (crop.h * frame.height).roundToInt())

    /** Output size scaled so its longer side is at most [maxLongEdge] (never upscaled). */
    fun scaledSize(maxLongEdge: Int): Pair<Int, Int> {
        val long = max(outWidth, outHeight)
        if (long <= maxLongEdge) return outWidth to outHeight
        val s = maxLongEdge.toDouble() / long
        return max(1, (outWidth * s).roundToInt()) to max(1, (outHeight * s).roundToInt())
    }

    /** Oriented frame → source: undo the quarter turn. */
    private val orientedToSource: Affine = when (quarter) {
        0 -> Affine.IDENTITY
        // Forward 90° cw: (x, y) → (H − y, x). Inverse: (u, v) → (v, H − u).
        1 -> Affine(0.0, 1.0, 0.0, -1.0, 0.0, srcHeight.toDouble())
        // 180°: (u, v) → (W − u, H − v).
        2 -> Affine(-1.0, 0.0, srcWidth.toDouble(), 0.0, -1.0, srcHeight.toDouble())
        // Forward 270° cw: (x, y) → (y, W − x). Inverse: (u, v) → (W − v, u).
        else -> Affine(0.0, -1.0, srcWidth.toDouble(), 1.0, 0.0, 0.0)
    }

    /** Mirrored frame → oriented frame (a mirror is its own inverse). */
    private val unflip: Affine = Affine(
        if (geometry.flipH) -1.0 else 1.0, 0.0, if (geometry.flipH) frame.width.toDouble() else 0.0,
        0.0, if (geometry.flipV) -1.0 else 1.0, if (geometry.flipV) frame.height.toDouble() else 0.0,
    )

    /** Straightened canvas → mirrored frame: rotate by −θ about the frame centre. */
    private val unstraighten: Affine = run {
        val cx = frame.width / 2.0
        val cy = frame.height / 2.0
        Affine.translate(cx, cy) * Affine.rotate(Math.toRadians(-geometry.straighten.toDouble())) * Affine.translate(-cx, -cy)
    }

    /** Canvas (frame-sized, after straighten) → source. */
    val canvasToSource: Affine = orientedToSource * unflip * unstraighten

    /**
     * Output pixel coordinates of an image of [outW] × [outH] (the full crop, at any scale) → source coordinates.
     */
    fun outputToSource(outW: Int, outH: Int): Affine {
        val sx = crop.w.toDouble() * frame.width / outW
        val sy = crop.h.toDouble() * frame.height / outH
        val outToCanvas = Affine(sx, 0.0, crop.x * frame.width.toDouble(), 0.0, sy, crop.y * frame.height.toDouble())
        return canvasToSource * outToCanvas
    }
}
