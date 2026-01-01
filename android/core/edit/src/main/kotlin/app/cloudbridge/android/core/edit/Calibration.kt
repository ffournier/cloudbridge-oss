// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.edit

import kotlin.math.abs

/**
 * Generated calibration chart and recipes for the GPU-vs-CPU parity check. Generated, never a photo, so the
 * check can run on the device without touching the library.
 */
object Calibration {
    /** Hue × brightness field, a grey ramp, fine stripes (sharpen) and a corner marker (orientation). */
    fun chart(w: Int = 256, h: Int = 192): RgbImage {
        val img = RgbImage(w, h)
        val field = h * 3 / 5
        val rampEnd = h * 4 / 5
        for (y in 0 until h) for (x in 0 until w) {
            img.argb[y * w + x] = when {
                y < field -> hsv(x.toFloat() / w, 0.9f, 1f - 0.85f * y / field)
                y < rampEnd -> grey(x * 255 / (w - 1))
                else -> if ((x / 2) % 2 == 0) grey(60) else grey(190)
            }
        }
        for (y in 2..9) for (x in 2..9) img.argb[y * w + x] = grey(255)
        return img
    }

    /** Recipes covering every stage of the pipeline. */
    val recipes: List<Pair<String, Recipe>> = listOf(
        "identity" to Recipe.IDENTITY,
        "geometry" to Recipe(geometry = Geometry(rotate90 = 90, flipH = true, straighten = 8f,
            crop = CropMath.constrain(CropRect(0.1f, 0.05f, 0.8f, 0.9f), 8f, FrameSize(192, 256)))),
        "tone" to Recipe(adjust = Adjustments(exposure = 0.8f, contrast = 45f, highlights = -60f, shadows = 50f, whites = 20f, blacks = -25f)),
        "colour" to Recipe(adjust = Adjustments(temperature = 40f, tint = -20f, vibrance = 50f, saturation = -20f)),
        "filter" to Recipe(filter = Filter("cb.teal-amber", 85f)),
        "detail" to Recipe(adjust = Adjustments(sharpen = 80f, vignette = -70f)),
        "combined" to Recipe(
            geometry = Geometry(rotate90 = 270, straighten = -5f, crop = CropMath.constrain(CropRect(0.05f, 0.1f, 0.85f, 0.8f), -5f, FrameSize(192, 256))),
            adjust = Adjustments(exposure = -0.4f, contrast = 20f, shadows = 30f, temperature = -15f, vibrance = 25f, sharpen = 40f, vignette = -30f),
            filter = Filter("cb.film", 60f),
        ),
    )

    private fun grey(v: Int): Int = (0xFF shl 24) or (v shl 16) or (v shl 8) or v

    private fun hsv(h: Float, s: Float, v: Float): Int {
        val c = v * s
        val hp = (h * 6f) % 6f
        val x = c * (1 - abs(hp % 2 - 1))
        val (r, g, b) = when (hp.toInt()) {
            0 -> Triple(c, x, 0f)
            1 -> Triple(x, c, 0f)
            2 -> Triple(0f, c, x)
            3 -> Triple(0f, x, c)
            4 -> Triple(x, 0f, c)
            else -> Triple(c, 0f, x)
        }
        val m = v - c
        return Lut3D.argb(r + m, g + m, b + m)
    }
}
