// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.edit

/**
 * CloudBridge's own filter looks. Every look is defined here as a small colour function written for this
 * project and baked into a 33³ table at first use: no third-party LUT, photo or asset is involved. The definitions and
 * the tables they produce are dedicated to the public domain under CC0 1.0 (docs/EDITING.md §5).
 *
 * Ids are part of recipe v1: never rename or change an id's look. A changed look gets a new id.
 */
object BuiltInLuts {
    const val SIZE = 33

    class Look(val id: String, val label: String, internal val fn: (Float, Float, Float, FloatArray) -> Unit) {
        val lut: Lut3D by lazy { Lut3D.bake(SIZE, fn) }
    }

    val all: List<Look> = listOf(
        Look("cb.vivid", "Vivid") { r, g, b, o -> vivid(r, g, b, o) },
        Look("cb.golden", "Golden") { r, g, b, o -> golden(r, g, b, o) },
        Look("cb.nordic", "Nordic") { r, g, b, o -> nordic(r, g, b, o) },
        Look("cb.fade", "Fade") { r, g, b, o -> fade(r, g, b, o) },
        Look("cb.film", "Film") { r, g, b, o -> film(r, g, b, o) },
        Look("cb.teal-amber", "Teal & Amber") { r, g, b, o -> tealAmber(r, g, b, o) },
        Look("cb.mono", "Mono") { r, g, b, o -> mono(r, g, b, o) },
        Look("cb.noir", "Noir") { r, g, b, o -> noir(r, g, b, o) },
        Look("cb.sepia", "Sepia") { r, g, b, o -> sepia(r, g, b, o) },
    )

    fun byId(id: String): Look? = all.firstOrNull { it.id == id }

    // --- building blocks -------------------------------------------------------------------------------------------

    private fun luma(r: Float, g: Float, b: Float) = ColorMath.luma(r, g, b)

    private fun sCurve(x: Float, amount: Float): Float {
        val s = x * x * (3f - 2f * x)
        return x + (s - x) * amount
    }

    private fun saturate(r: Float, g: Float, b: Float, k: Float, o: FloatArray) {
        val l = luma(r, g, b)
        o[0] = l + (r - l) * k
        o[1] = l + (g - l) * k
        o[2] = l + (b - l) * k
    }

    /** Lifts the black point to [floor] and lowers the white point to [ceil] (a matte, faded print). */
    private fun matte(x: Float, floor: Float, ceil: Float) = floor + x * (ceil - floor)

    // --- looks -----------------------------------------------------------------------------------------------------

    private fun vivid(r: Float, g: Float, b: Float, o: FloatArray) {
        saturate(sCurve(r, 0.35f), sCurve(g, 0.35f), sCurve(b, 0.35f), 1.3f, o)
    }

    private fun golden(r: Float, g: Float, b: Float, o: FloatArray) {
        val l = luma(r, g, b)
        val warm = 0.06f * (1f - l) + 0.03f
        o[0] = matte(r + warm, 0.03f, 1f)
        o[1] = matte(g + warm * 0.45f, 0.02f, 0.99f)
        o[2] = matte(b - warm * 0.7f, 0.01f, 0.95f)
        saturate(sCurve(o[0], 0.15f), sCurve(o[1], 0.15f), sCurve(o[2], 0.15f), 1.08f, o)
    }

    private fun nordic(r: Float, g: Float, b: Float, o: FloatArray) {
        val l = luma(r, g, b)
        val shadowBlue = 0.05f * (1f - l)
        saturate(r, g, b, 0.82f, o)
        o[0] = matte(o[0] - 0.02f, 0.04f, 0.98f)
        o[1] = matte(o[1] + 0.005f, 0.05f, 0.99f)
        o[2] = matte(o[2] + shadowBlue + 0.02f, 0.07f, 1f)
    }

    private fun fade(r: Float, g: Float, b: Float, o: FloatArray) {
        saturate(r, g, b, 0.78f, o)
        o[0] = matte(o[0], 0.10f, 0.94f)
        o[1] = matte(o[1], 0.10f, 0.94f)
        o[2] = matte(o[2], 0.12f, 0.93f)
    }

    private fun film(r: Float, g: Float, b: Float, o: FloatArray) {
        // Gentle toe and shoulder, green-cyan shadows, warm highlights, slightly reduced saturation.
        val l = luma(r, g, b)
        val shadow = 1f - ColorMath.smoothstep(0f, 0.45f, l)
        val high = ColorMath.smoothstep(0.55f, 1f, l)
        val rr = sCurve(matte(r, 0.03f, 0.97f), 0.25f) - 0.02f * shadow + 0.035f * high
        val gg = sCurve(matte(g, 0.035f, 0.97f), 0.25f) + 0.015f * shadow + 0.01f * high
        val bb = sCurve(matte(b, 0.04f, 0.95f), 0.25f) + 0.01f * shadow - 0.03f * high
        saturate(rr, gg, bb, 0.9f, o)
    }

    private fun tealAmber(r: Float, g: Float, b: Float, o: FloatArray) {
        val l = luma(r, g, b)
        val shadow = 1f - ColorMath.smoothstep(0.05f, 0.6f, l)
        val high = ColorMath.smoothstep(0.4f, 0.95f, l)
        val rr = r - 0.07f * shadow + 0.08f * high
        val gg = g + 0.02f * shadow + 0.02f * high
        val bb = b + 0.06f * shadow - 0.08f * high
        saturate(sCurve(rr, 0.2f), sCurve(gg, 0.2f), sCurve(bb, 0.2f), 1.05f, o)
    }

    private fun mono(r: Float, g: Float, b: Float, o: FloatArray) {
        // Slightly red-weighted panchromatic response, neutral tone.
        val y = 0.30f * r + 0.59f * g + 0.11f * b
        val v = sCurve(y, 0.1f)
        o[0] = v; o[1] = v; o[2] = v
    }

    private fun noir(r: Float, g: Float, b: Float, o: FloatArray) {
        val y = 0.36f * r + 0.56f * g + 0.08f * b
        val v = sCurve(sCurve(matte(y, -0.04f, 1.04f).coerceIn(0f, 1f), 0.8f), 0.4f)
        o[0] = v; o[1] = v; o[2] = v
    }

    private fun sepia(r: Float, g: Float, b: Float, o: FloatArray) {
        val y = sCurve(0.30f * r + 0.59f * g + 0.11f * b, 0.15f)
        o[0] = matte(y * 1.07f + 0.02f, 0.04f, 1f)
        o[1] = matte(y * 0.95f + 0.01f, 0.03f, 0.97f)
        o[2] = matte(y * 0.78f, 0.02f, 0.88f)
    }
}
