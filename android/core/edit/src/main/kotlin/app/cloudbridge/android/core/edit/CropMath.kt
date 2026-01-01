// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.edit

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Crop rules used by the crop tool. All rectangles are normalised to the oriented frame ([FrameSize]). The invariant
 * the editor maintains: every corner of the crop lies inside the straightened picture, so a saved edit never shows
 * the clamped border.
 */
object CropMath {
    enum class Handle { TOP_LEFT, TOP_RIGHT, BOTTOM_LEFT, BOTTOM_RIGHT, LEFT, TOP, RIGHT, BOTTOM, MOVE }

    /** True when every corner of [crop] maps inside the picture straightened by [straightenDeg]. */
    fun fits(crop: CropRect, straightenDeg: Float, frame: FrameSize): Boolean {
        if (crop.x < -EPS || crop.y < -EPS || crop.right > 1f + EPS || crop.bottom > 1f + EPS) return false
        val w = frame.width.toDouble()
        val h = frame.height.toDouble()
        val t = Math.toRadians(-straightenDeg.toDouble())
        val cs = cos(t)
        val sn = sin(t)
        val cx = w / 2
        val cy = h / 2
        val corners = arrayOf(
            crop.x to crop.y, crop.right to crop.y, crop.x to crop.bottom, crop.right to crop.bottom,
        )
        val tol = 1e-3 * maxOf(w, h)
        for ((nx, ny) in corners) {
            val px = nx * w - cx
            val py = ny * h - cy
            val qx = cs * px - sn * py + cx
            val qy = sn * px + cs * py + cy
            if (qx < -tol || qy < -tol || qx > w + tol || qy > h + tol) return false
        }
        return true
    }

    /**
     * Largest version of [crop], scaled about its own centre (and, if necessary, moved towards the frame centre), that
     * fits the picture straightened by [straightenDeg]. The aspect ratio of [crop] is preserved.
     */
    fun constrain(crop: CropRect, straightenDeg: Float, frame: FrameSize): CropRect {
        val c = crop.normalized()
        if (fits(c, straightenDeg, frame)) return c
        val scaled = shrinkToFit(c, straightenDeg, frame)
        if (scaled != null && scaled.w >= MIN_AFTER_SHRINK && scaled.h >= MIN_AFTER_SHRINK) return scaled
        // The centre itself is near or outside the rotated picture: recentre, then shrink.
        val centred = CropRect(0.5f - c.w / 2f, 0.5f - c.h / 2f, c.w, c.h).normalized()
        return shrinkToFit(centred, straightenDeg, frame) ?: centred
    }

    private fun shrinkToFit(c: CropRect, straightenDeg: Float, frame: FrameSize): CropRect? {
        var lo = 0.0
        var hi = 1.0
        var best: CropRect? = null
        repeat(40) {
            val s = (lo + hi) / 2
            val candidate = scaleAbout(c, s.toFloat())
            if (fits(candidate, straightenDeg, frame)) {
                best = candidate
                lo = s
            } else {
                hi = s
            }
        }
        return best
    }

    private fun scaleAbout(c: CropRect, s: Float): CropRect {
        val w = c.w * s
        val h = c.h * s
        return CropRect(c.centerX - w / 2f, c.centerY - h / 2f, w, h)
    }

    /**
     * Largest rectangle with pixel aspect [ratio] (width / height) centred on [within]'s centre and inside it, then
     * constrained to the straightened picture. A null ratio returns [within] unchanged (constrained).
     */
    fun withAspect(within: CropRect, ratio: Float?, straightenDeg: Float, frame: FrameSize): CropRect {
        if (ratio == null || ratio <= 0f) return constrain(within, straightenDeg, frame)
        val fw = frame.width.toFloat()
        val fh = frame.height.toFloat()
        val pxW = within.w * fw
        val pxH = within.h * fh
        val (w, h) = if (pxW / pxH > ratio) (pxH * ratio) to pxH else pxW to (pxW / ratio)
        val nw = w / fw
        val nh = h / fh
        val rect = CropRect(within.centerX - nw / 2f, within.centerY - nh / 2f, nw, nh).normalized()
        return constrain(rect, straightenDeg, frame)
    }

    /**
     * Moves a crop [handle] by (dx, dy) (normalised frame units). With [ratio] set, corner drags keep the pixel aspect
     * and edge drags are ignored for the locked dimension. The result is always valid ([fits]); a drag that would leave
     * the picture stops at the last valid position.
     */
    fun drag(
        crop: CropRect,
        handle: Handle,
        dx: Float,
        dy: Float,
        ratio: Float?,
        straightenDeg: Float,
        frame: FrameSize,
    ): CropRect {
        // Never larger than the current crop, so the bounds below are always ordered.
        val minW = min(minSide(frame.width), crop.w)
        val minH = min(minSide(frame.height), crop.h)
        var l = crop.x
        var t = crop.y
        var r = crop.right
        var b = crop.bottom
        when (handle) {
            Handle.MOVE -> {
                val nx = (crop.x + dx).coerceIn(0f, 1f - crop.w)
                val ny = (crop.y + dy).coerceIn(0f, 1f - crop.h)
                val moved = CropRect(nx, ny, crop.w, crop.h)
                return if (fits(moved, straightenDeg, frame)) moved else bisect(crop, moved, straightenDeg, frame)
            }
            Handle.TOP_LEFT -> { l += dx; t += dy }
            Handle.TOP_RIGHT -> { r += dx; t += dy }
            Handle.BOTTOM_LEFT -> { l += dx; b += dy }
            Handle.BOTTOM_RIGHT -> { r += dx; b += dy }
            Handle.LEFT -> if (ratio == null) l += dx
            Handle.RIGHT -> if (ratio == null) r += dx
            Handle.TOP -> if (ratio == null) t += dy
            Handle.BOTTOM -> if (ratio == null) b += dy
        }
        l = l.coerceIn(0f, crop.right - minW)
        r = r.coerceIn(crop.x + minW, 1f)
        t = t.coerceIn(0f, crop.bottom - minH)
        b = b.coerceIn(crop.y + minH, 1f)
        var next = CropRect(l, t, r - l, b - t)
        if (ratio != null && handle in CORNERS) next = lockAspect(next, crop, handle, ratio, frame)
        next = next.normalized()
        return if (fits(next, straightenDeg, frame)) next else bisect(crop, next, straightenDeg, frame)
    }

    /** Adjusts the dragged corner so that the pixel aspect equals [ratio], anchored at the opposite corner. */
    private fun lockAspect(next: CropRect, old: CropRect, handle: Handle, ratio: Float, frame: FrameSize): CropRect {
        val fw = frame.width.toFloat()
        val fh = frame.height.toFloat()
        var pxW = next.w * fw
        var pxH = next.h * fh
        // Follow the larger relative change, derive the other side.
        if (abs(next.w - old.w) / old.w >= abs(next.h - old.h) / old.h) pxH = pxW / ratio else pxW = pxH * ratio
        val anchorX = if (handle == Handle.TOP_LEFT || handle == Handle.BOTTOM_LEFT) old.right else old.x
        val anchorY = if (handle == Handle.TOP_LEFT || handle == Handle.TOP_RIGHT) old.bottom else old.y
        // Keep inside the frame: shrink both sides together if needed.
        val maxW = if (anchorX == old.right) anchorX * fw else (1f - anchorX) * fw
        val maxH = if (anchorY == old.bottom) anchorY * fh else (1f - anchorY) * fh
        val k = min(1f, min(maxW / pxW, maxH / pxH))
        pxW *= k
        pxH *= k
        val w = pxW / fw
        val h = pxH / fh
        val x = if (anchorX == old.right) anchorX - w else anchorX
        val y = if (anchorY == old.bottom) anchorY - h else anchorY
        return CropRect(x, y, w, h)
    }

    /** Last valid rectangle on the straight path from [valid] to [target]. */
    private fun bisect(valid: CropRect, target: CropRect, straightenDeg: Float, frame: FrameSize): CropRect {
        var lo = 0f
        var hi = 1f
        var best = valid
        repeat(24) {
            val m = (lo + hi) / 2f
            val c = CropRect(
                valid.x + (target.x - valid.x) * m,
                valid.y + (target.y - valid.y) * m,
                valid.w + (target.w - valid.w) * m,
                valid.h + (target.h - valid.h) * m,
            )
            if (fits(c, straightenDeg, frame)) { best = c; lo = m } else hi = m
        }
        return best
    }

    /** At least 32 px or 1%, whichever is larger, so a crop is always visible and grabbable. */
    private fun minSide(px: Int): Float = maxOf(CropRect.MIN_SIZE, min(1f, 32f / px))

    private val CORNERS = setOf(Handle.TOP_LEFT, Handle.TOP_RIGHT, Handle.BOTTOM_LEFT, Handle.BOTTOM_RIGHT)
    private const val EPS = 1e-4f
    private const val MIN_AFTER_SHRINK = 0.05f
}
