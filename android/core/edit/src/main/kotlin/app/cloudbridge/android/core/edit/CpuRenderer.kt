// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.edit

import java.util.stream.IntStream
import kotlin.math.floor

/** Packed opaque ARGB image (Android `Bitmap.getPixels` layout). */
class RgbImage(val width: Int, val height: Int, val argb: IntArray = IntArray(width * height)) {
    init {
        require(width > 0 && height > 0) { "empty image" }
        require(argb.size == width * height) { "pixel buffer size mismatch" }
    }

    operator fun get(x: Int, y: Int): Int = argb[y * width + x]
}

class RenderCancelledException : RuntimeException("render cancelled")

/**
 * CPU reference renderer for recipe v1. This is the definition of what a recipe looks like: the GPU preview is
 * tested against it and "Save as copy" renders with it at full resolution.
 *
 * Stages per output pixel: geometry (bilinear sample of the source at [GeometryPlan.outputToSource], clamped to the
 * edge) → [ColorMath.apply] → LUT filter → sharpen (3×3 unsharp mask on the colour-stage result, output-pixel radius,
 * clamped at the output border) → vignette → 8-bit rounding.
 */
object CpuRenderer {
    private const val BAND = 64

    /** Renders the whole output into memory. Use [renderRows] for large outputs. */
    fun render(
        src: RgbImage,
        recipe: Recipe,
        outWidth: Int,
        outHeight: Int,
        parallel: Boolean = true,
        cancelled: () -> Boolean = { false },
    ): RgbImage {
        val out = RgbImage(outWidth, outHeight)
        renderRows(src, recipe, outWidth, outHeight, parallel, cancelled) { y0, rows, pixels ->
            System.arraycopy(pixels, 0, out.argb, y0 * outWidth, rows * outWidth)
        }
        return out
    }

    /** Convenience: full-resolution output of [recipe] for [src], scaled so the long edge is at most [maxLongEdge]. */
    fun renderFit(src: RgbImage, recipe: Recipe, maxLongEdge: Int, parallel: Boolean = true): RgbImage {
        val (w, h) = GeometryPlan(recipe.geometry, src.width, src.height).scaledSize(maxLongEdge)
        return render(src, recipe, w, h, parallel)
    }

    /**
     * Renders [outWidth] × [outHeight] in horizontal bands and hands each band to [sink] (`y0`, row count, packed
     * pixels). Bands may arrive out of order and concurrently when [parallel] is true; [sink] must be thread-safe.
     */
    fun renderRows(
        src: RgbImage,
        recipe: Recipe,
        outWidth: Int,
        outHeight: Int,
        parallel: Boolean = true,
        cancelled: () -> Boolean = { false },
        sink: (y0: Int, rows: Int, pixels: IntArray) -> Unit,
    ) {
        require(outWidth > 0 && outHeight > 0) { "empty output" }
        val r = recipe.normalized()
        val plan = GeometryPlan(r.geometry, src.width, src.height)
        val map = plan.outputToSource(outWidth, outHeight)
        val params = ColorParams.from(r.adjust)
        val look = r.filter?.let { f -> BuiltInLuts.byId(f.id)?.let { it.lut to f.strength / 100f } }?.takeIf { it.second > 0f }
        val ctx = Context(src, map, params, look?.first, look?.second ?: 0f, outWidth, outHeight)
        val bands = (outHeight + BAND - 1) / BAND
        val stream = IntStream.range(0, bands)
        (if (parallel) stream.parallel() else stream).forEach { band ->
            if (cancelled()) throw RenderCancelledException()
            val y0 = band * BAND
            val rows = minOf(BAND, outHeight - y0)
            sink(y0, rows, ctx.band(y0, rows))
        }
    }

    private class Context(
        val src: RgbImage,
        val map: Affine,
        val p: ColorParams,
        val lut: Lut3D?,
        val lutStrength: Float,
        val w: Int,
        val h: Int,
    ) {
        private val sharpen = p.sharpen > 0f

        fun band(y0: Int, rows: Int): IntArray {
            // Colour-stage rows, with one halo row above and below when sharpening.
            val halo = if (sharpen) 1 else 0
            val first = maxOf(0, y0 - halo)
            val last = minOf(h - 1, y0 + rows - 1 + halo)
            val stageRows = last - first + 1
            val stage = FloatArray(stageRows * w * 3)
            for (y in first..last) colorRow(y, stage, (y - first) * w * 3)
            val out = IntArray(rows * w)
            val px = FloatArray(3)
            val amount = p.sharpen * ColorParams.SHARPEN_STRENGTH
            for (y in y0 until y0 + rows) {
                val sy = y - first
                for (x in 0 until w) {
                    val i = (sy * w + x) * 3
                    var cr = stage[i]
                    var cg = stage[i + 1]
                    var cb = stage[i + 2]
                    if (sharpen) {
                        var mr = 0f; var mg = 0f; var mb = 0f
                        for (dy in -1..1) {
                            val yy = (y + dy).coerceIn(0, h - 1) - first
                            for (dx in -1..1) {
                                val xx = (x + dx).coerceIn(0, w - 1)
                                val j = (yy * w + xx) * 3
                                mr += stage[j]; mg += stage[j + 1]; mb += stage[j + 2]
                            }
                        }
                        cr = (cr + amount * (cr - mr / 9f)).coerceIn(0f, 1f)
                        cg = (cg + amount * (cg - mg / 9f)).coerceIn(0f, 1f)
                        cb = (cb + amount * (cb - mb / 9f)).coerceIn(0f, 1f)
                    }
                    val v = ColorMath.vignetteGain(p, x + 0.5f, y + 0.5f, w.toFloat(), h.toFloat())
                    px[0] = (cr * v).coerceIn(0f, 1f)
                    px[1] = (cg * v).coerceIn(0f, 1f)
                    px[2] = (cb * v).coerceIn(0f, 1f)
                    out[(y - y0) * w + x] = Lut3D.argb(px[0], px[1], px[2])
                }
            }
            return out
        }

        private val lutOut = ThreadLocal.withInitial { FloatArray(3) }

        private fun colorRow(y: Int, dst: FloatArray, base: Int) {
            val cy = y + 0.5
            val tmp = lutOut.get()
            for (x in 0 until w) {
                val cx = x + 0.5
                val sx = map.mapX(cx, cy)
                val sy = map.mapY(cx, cy)
                val o = base + x * 3
                sampleBilinear(sx, sy, dst, o)
                ColorMath.apply(p, dst, o)
                if (lut != null) {
                    lut.sample(dst[o], dst[o + 1], dst[o + 2], tmp, 0)
                    dst[o] += (tmp[0] - dst[o]) * lutStrength
                    dst[o + 1] += (tmp[1] - dst[o + 1]) * lutStrength
                    dst[o + 2] += (tmp[2] - dst[o + 2]) * lutStrength
                }
            }
        }

        /** Bilinear sample at continuous source coordinates (pixel centres at +0.5), clamped to the edge. */
        private fun sampleBilinear(sx: Double, sy: Double, dst: FloatArray, o: Int) {
            val fx = sx - 0.5
            val fy = sy - 0.5
            val x0f = floor(fx)
            val y0f = floor(fy)
            val tx = (fx - x0f).toFloat()
            val ty = (fy - y0f).toFloat()
            val maxX = src.width - 1
            val maxY = src.height - 1
            val x0 = x0f.toInt().coerceIn(0, maxX)
            val x1 = (x0f.toInt() + 1).coerceIn(0, maxX)
            val y0 = y0f.toInt().coerceIn(0, maxY)
            val y1 = (y0f.toInt() + 1).coerceIn(0, maxY)
            val a = src.argb
            val p00 = a[y0 * src.width + x0]
            val p10 = a[y0 * src.width + x1]
            val p01 = a[y1 * src.width + x0]
            val p11 = a[y1 * src.width + x1]
            for (ch in 0 until 3) {
                val shift = 16 - ch * 8
                val c00 = (p00 shr shift and 0xFF).toFloat()
                val c10 = (p10 shr shift and 0xFF).toFloat()
                val c01 = (p01 shr shift and 0xFF).toFloat()
                val c11 = (p11 shr shift and 0xFF).toFloat()
                val top = c00 + (c10 - c00) * tx
                val bottom = c01 + (c11 - c01) * tx
                dst[o + ch] = (top + (bottom - top) * ty) / 255f
            }
        }
    }
}
