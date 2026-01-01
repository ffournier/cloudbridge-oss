// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.edit

/**
 * AGSL source of the GPU preview (Android 13+ `RuntimeShader`) and the uniform values for a recipe. The shader
 * mirrors [ColorMath] and [CpuRenderer] statement by statement; keep them in step (the JVM test checks that the uniform
 * declarations and [GpuUniforms] agree, the device parity check compares pixels).
 *
 * Two passes, chained as child shaders:
 * - [COLOR]: geometry (affine map to the source, bilinear `image` child, clamp tile mode) + tone/colour + LUT.
 * - [SPATIAL]: 3×3 sharpen on the [COLOR] result (neighbours clamped to the output) + vignette.
 */
object AgslShaders {
    val COLOR: String = """
        uniform shader image;
        uniform shader lut;
        uniform float3 rowX;
        uniform float3 rowY;
        uniform float3 gain;
        uniform float blackPoint;
        uniform float whitePoint;
        uniform float shadows;
        uniform float highlights;
        uniform float contrast;
        uniform float saturation;
        uniform float vibrance;
        uniform float lutSize;
        uniform float lutStrength;

        float toLinear(float c) { return c <= 0.04045 ? c / 12.92 : pow((c + 0.055) / 1.055, 2.4); }
        float toSrgb(float c) { return c <= 0.0031308 ? c * 12.92 : 1.055 * pow(c, 1.0 / 2.4) - 0.055; }
        float luma(float3 c) { return dot(c, float3(${ColorParams.LUMA_R}, ${ColorParams.LUMA_G}, ${ColorParams.LUMA_B})); }

        float3 lutAt(float r, float g, float b) {
            return float3(lut.eval(float2(r + b * lutSize + 0.5, g + 0.5)).rgb);
        }

        float3 lutSample(float3 c) {
            float n1 = lutSize - 1.0;
            float3 f = clamp(c, 0.0, 1.0) * n1;
            float3 i0 = min(floor(f), float3(lutSize - 2.0));
            float3 t = f - i0;
            float3 c000 = lutAt(i0.r, i0.g, i0.b);
            float3 c100 = lutAt(i0.r + 1.0, i0.g, i0.b);
            float3 c010 = lutAt(i0.r, i0.g + 1.0, i0.b);
            float3 c110 = lutAt(i0.r + 1.0, i0.g + 1.0, i0.b);
            float3 c001 = lutAt(i0.r, i0.g, i0.b + 1.0);
            float3 c101 = lutAt(i0.r + 1.0, i0.g, i0.b + 1.0);
            float3 c011 = lutAt(i0.r, i0.g + 1.0, i0.b + 1.0);
            float3 c111 = lutAt(i0.r + 1.0, i0.g + 1.0, i0.b + 1.0);
            float3 c00 = mix(c000, c100, t.r);
            float3 c10 = mix(c010, c110, t.r);
            float3 c01 = mix(c001, c101, t.r);
            float3 c11 = mix(c011, c111, t.r);
            return mix(mix(c00, c10, t.g), mix(c01, c11, t.g), t.b);
        }

        half4 main(float2 p) {
            float3 q = float3(p, 1.0);
            float2 s = float2(dot(rowX, q), dot(rowY, q));
            float3 c = float3(image.eval(s).rgb);

            c = float3(toSrgb(clamp(toLinear(c.r) * gain.r, 0.0, 1.0)),
                       toSrgb(clamp(toLinear(c.g) * gain.g, 0.0, 1.0)),
                       toSrgb(clamp(toLinear(c.b) * gain.b, 0.0, 1.0)));

            c = clamp((c - blackPoint) / (whitePoint - blackPoint), 0.0, 1.0);

            float l = luma(c);
            float tone = ${ColorParams.TONE_STRENGTH} *
                (shadows * (1.0 - smoothstep(0.0, 0.5, l)) + highlights * smoothstep(0.5, 1.0, l));
            c = clamp(c + tone, 0.0, 1.0);

            if (contrast >= 0.0) {
                c = mix(c, c * c * (3.0 - 2.0 * c), contrast);
            } else {
                c = mix(c, float3(0.5), -0.5 * contrast);
            }

            float l2 = luma(c);
            float sat = max(max(c.r, c.g), c.b) - min(min(c.r, c.g), c.b);
            float k = 1.0 + saturation + vibrance * (1.0 - sat);
            c = clamp(l2 + (c - l2) * k, 0.0, 1.0);

            if (lutStrength > 0.0) {
                c = mix(c, lutSample(c), lutStrength);
            }
            return half4(half3(c), 1.0);
        }
    """.trimIndent()

    val SPATIAL: String = """
        uniform shader color;
        uniform float2 outSize;
        uniform float sharpen;
        uniform float vignette;

        half4 main(float2 p) {
            float3 c = float3(color.eval(p).rgb);
            if (sharpen > 0.0) {
                float3 m = float3(0.0);
                for (int dy = -1; dy <= 1; dy++) {
                    for (int dx = -1; dx <= 1; dx++) {
                        float2 q = clamp(p + float2(float(dx), float(dy)), float2(0.5), outSize - float2(0.5));
                        m += float3(color.eval(q).rgb);
                    }
                }
                c = clamp(c + sharpen * (c - m / 9.0), 0.0, 1.0);
            }
            if (vignette != 0.0) {
                float2 d2 = (p / outSize - 0.5) * 2.0;
                float d = length(d2) / 1.4142135;
                c = clamp(c * (1.0 + vignette * smoothstep(0.3, 1.0, d)), 0.0, 1.0);
            }
            return half4(half3(c), 1.0);
        }
    """.trimIndent()

    /** Child shader names, bound by the platform code. */
    val COLOR_CHILDREN = listOf("image", "lut")
    val SPATIAL_CHILDREN = listOf("color")
}

/** Uniform values for [AgslShaders] (name → 1–3 floats) for one recipe at one output size. */
object GpuUniforms {
    data class Set(val color: Map<String, FloatArray>, val spatial: Map<String, FloatArray>, val lut: Lut3D?)

    /** 2³ identity table bound when no filter is selected (the shader still needs a `lut` child). */
    val IDENTITY_LUT: Lut3D = Lut3D.bake(2) { r, g, b, o -> o[0] = r; o[1] = g; o[2] = b }

    fun of(recipe: Recipe, srcWidth: Int, srcHeight: Int, outWidth: Int, outHeight: Int): Set {
        val r = recipe.normalized()
        val plan = GeometryPlan(r.geometry, srcWidth, srcHeight)
        val map = plan.outputToSource(outWidth, outHeight)
        val p = ColorParams.from(r.adjust)
        val look = r.filter?.takeIf { it.strength > 0f }?.let { f -> BuiltInLuts.byId(f.id)?.let { it.lut to f.strength / 100f } }
        val lut = look?.first ?: IDENTITY_LUT
        val color = linkedMapOf(
            "rowX" to map.rowX(),
            "rowY" to map.rowY(),
            "gain" to floatArrayOf(p.gainR, p.gainG, p.gainB),
            "blackPoint" to floatArrayOf(p.blackPoint),
            "whitePoint" to floatArrayOf(p.whitePoint),
            "shadows" to floatArrayOf(p.shadows),
            "highlights" to floatArrayOf(p.highlights),
            "contrast" to floatArrayOf(p.contrast),
            "saturation" to floatArrayOf(p.saturation),
            "vibrance" to floatArrayOf(p.vibrance),
            "lutSize" to floatArrayOf(lut.size.toFloat()),
            "lutStrength" to floatArrayOf(look?.second ?: 0f),
        )
        val spatial = linkedMapOf(
            "outSize" to floatArrayOf(outWidth.toFloat(), outHeight.toFloat()),
            "sharpen" to floatArrayOf(p.sharpen * ColorParams.SHARPEN_STRENGTH),
            "vignette" to floatArrayOf(p.vignette * ColorParams.VIGNETTE_STRENGTH),
        )
        return Set(color, spatial, look?.first)
    }
}
