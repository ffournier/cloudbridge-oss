// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.edit

import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Shader-ready parameters derived from [Adjustments] (docs/EDITING.md §3). The CPU renderer and the AGSL preview read
 * the same values, so a slider maps to exactly one set of numbers on both.
 */
data class ColorParams(
    /** Linear-light per-channel gain: white balance × exposure. */
    val gainR: Float,
    val gainG: Float,
    val gainB: Float,
    /** Levels: black point and white point on the encoded (sRGB) scale. */
    val blackPoint: Float,
    val whitePoint: Float,
    val shadows: Float,
    val highlights: Float,
    val contrast: Float,
    val saturation: Float,
    val vibrance: Float,
    val sharpen: Float,
    val vignette: Float,
) {
    companion object {
        fun from(a: Adjustments): ColorParams {
            val n = a.normalized()
            val t = n.temperature / 100f
            val g = n.tint / 100f
            var r = 2f.pow(WB_STRENGTH * t)
            var gg = 2f.pow(-TINT_STRENGTH * g)
            var b = 2f.pow(-WB_STRENGTH * t)
            // White balance must not change brightness: normalise the gains to unit luminance.
            val lum = LUMA_R * r + LUMA_G * gg + LUMA_B * b
            r /= lum; gg /= lum; b /= lum
            val ev = 2f.pow(n.exposure)
            return ColorParams(
                gainR = r * ev,
                gainG = gg * ev,
                gainB = b * ev,
                blackPoint = -LEVELS_STRENGTH * n.blacks / 100f,
                whitePoint = 1f - LEVELS_STRENGTH * n.whites / 100f,
                shadows = n.shadows / 100f,
                highlights = n.highlights / 100f,
                contrast = n.contrast / 100f,
                saturation = n.saturation / 100f,
                vibrance = n.vibrance / 100f,
                sharpen = n.sharpen / 100f,
                vignette = n.vignette / 100f,
            )
        }

        const val WB_STRENGTH = 0.4f
        const val TINT_STRENGTH = 0.3f
        const val LEVELS_STRENGTH = 0.15f
        const val TONE_STRENGTH = 0.25f
        const val SHARPEN_STRENGTH = 1.5f
        const val VIGNETTE_STRENGTH = 0.8f
        const val LUMA_R = 0.2126f
        const val LUMA_G = 0.7152f
        const val LUMA_B = 0.0722f
    }
}

/**
 * The per-pixel colour pipeline, written to mirror `AgslShaders.COLOR_FUNCTIONS` line by line. Values are encoded
 * sRGB in 0..1. Order: decode → gain (white balance, exposure) → clip → encode → levels → shadows/highlights →
 * contrast → vibrance/saturation → LUT (in [CpuRenderer]) → sharpen → vignette (spatial, in [CpuRenderer]).
 */
object ColorMath {
    fun srgbToLinear(c: Float): Float = if (c <= 0.04045f) c / 12.92f else ((c + 0.055f) / 1.055f).pow(2.4f)

    fun linearToSrgb(c: Float): Float = if (c <= 0.0031308f) c * 12.92f else 1.055f * c.pow(1f / 2.4f) - 0.055f

    fun smoothstep(e0: Float, e1: Float, x: Float): Float {
        val t = ((x - e0) / (e1 - e0)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    private fun mix(a: Float, b: Float, t: Float): Float = a + (b - a) * t

    private fun clamp01(v: Float): Float = v.coerceIn(0f, 1f)

    fun luma(r: Float, g: Float, b: Float): Float =
        ColorParams.LUMA_R * r + ColorParams.LUMA_G * g + ColorParams.LUMA_B * b

    /** Applies the tonal and colour stages to [rgb] (3 floats from [offset]) in place. */
    fun apply(p: ColorParams, rgb: FloatArray, offset: Int) {
        // 1. Linear-light gains, clipped to the displayable range, back to encoded sRGB.
        var r = linearToSrgb(clamp01(srgbToLinear(rgb[offset]) * p.gainR))
        var g = linearToSrgb(clamp01(srgbToLinear(rgb[offset + 1]) * p.gainG))
        var b = linearToSrgb(clamp01(srgbToLinear(rgb[offset + 2]) * p.gainB))

        // 2. Levels (blacks / whites).
        val span = p.whitePoint - p.blackPoint
        r = clamp01((r - p.blackPoint) / span)
        g = clamp01((g - p.blackPoint) / span)
        b = clamp01((b - p.blackPoint) / span)

        // 3. Shadows / highlights: luminance-masked lift or pull.
        val l = luma(r, g, b)
        val tone = ColorParams.TONE_STRENGTH *
            (p.shadows * (1f - smoothstep(0f, 0.5f, l)) + p.highlights * smoothstep(0.5f, 1f, l))
        r = clamp01(r + tone)
        g = clamp01(g + tone)
        b = clamp01(b + tone)

        // 4. Contrast: towards a smoothstep S-curve (positive) or towards mid-grey (negative).
        if (p.contrast >= 0f) {
            r = mix(r, r * r * (3f - 2f * r), p.contrast)
            g = mix(g, g * g * (3f - 2f * g), p.contrast)
            b = mix(b, b * b * (3f - 2f * b), p.contrast)
        } else {
            val k = -0.5f * p.contrast
            r = mix(r, 0.5f, k)
            g = mix(g, 0.5f, k)
            b = mix(b, 0.5f, k)
        }

        // 5. Vibrance (protects already-saturated colours) and saturation.
        val l2 = luma(r, g, b)
        val sat = maxOf(r, g, b) - minOf(r, g, b)
        val k = 1f + p.saturation + p.vibrance * (1f - sat)
        rgb[offset] = clamp01(l2 + (r - l2) * k)
        rgb[offset + 1] = clamp01(l2 + (g - l2) * k)
        rgb[offset + 2] = clamp01(l2 + (b - l2) * k)
    }

    /** Vignette gain at output pixel centre (px, py) for an output of [w] × [h]. */
    fun vignetteGain(p: ColorParams, px: Float, py: Float, w: Float, h: Float): Float {
        if (p.vignette == 0f) return 1f
        val dx = (px / w - 0.5f) * 2f
        val dy = (py / h - 0.5f) * 2f
        val d = sqrt(dx * dx + dy * dy) / SQRT2
        return 1f + p.vignette * ColorParams.VIGNETTE_STRENGTH * smoothstep(0.3f, 1f, d)
    }

    private const val SQRT2 = 1.4142135f
}
