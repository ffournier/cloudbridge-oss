// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.edit

import java.util.Locale
import kotlin.math.floor

/**
 * A 3D colour lookup table of [size]³ entries on encoded sRGB values. Entry (r, g, b) is at
 * `((b * size + g) * size + r) * 3` (red varies fastest, the `.cube` order).
 */
class Lut3D(val size: Int, val data: FloatArray) {
    init {
        require(size in 2..65) { "LUT size out of range" }
        require(data.size == size * size * size * 3) { "LUT data size mismatch" }
    }

    /**
     * Trilinear lookup of ([r], [g], [b]) into [out] at [offset]. Mirrors the 8-tap fetch of the AGSL `lut()` function
     * so the GPU preview matches.
     */
    fun sample(r: Float, g: Float, b: Float, out: FloatArray, offset: Int) {
        val n1 = (size - 1).toFloat()
        val fr = r.coerceIn(0f, 1f) * n1
        val fg = g.coerceIn(0f, 1f) * n1
        val fb = b.coerceIn(0f, 1f) * n1
        val r0 = minOf(floor(fr).toInt(), size - 2)
        val g0 = minOf(floor(fg).toInt(), size - 2)
        val b0 = minOf(floor(fb).toInt(), size - 2)
        val tr = fr - r0
        val tg = fg - g0
        val tb = fb - b0
        for (ch in 0 until 3) {
            val c000 = at(r0, g0, b0, ch)
            val c100 = at(r0 + 1, g0, b0, ch)
            val c010 = at(r0, g0 + 1, b0, ch)
            val c110 = at(r0 + 1, g0 + 1, b0, ch)
            val c001 = at(r0, g0, b0 + 1, ch)
            val c101 = at(r0 + 1, g0, b0 + 1, ch)
            val c011 = at(r0, g0 + 1, b0 + 1, ch)
            val c111 = at(r0 + 1, g0 + 1, b0 + 1, ch)
            val c00 = c000 + (c100 - c000) * tr
            val c10 = c010 + (c110 - c010) * tr
            val c01 = c001 + (c101 - c001) * tr
            val c11 = c011 + (c111 - c011) * tr
            val c0 = c00 + (c10 - c00) * tg
            val c1 = c01 + (c11 - c01) * tg
            out[offset + ch] = c0 + (c1 - c0) * tb
        }
    }

    private fun at(r: Int, g: Int, b: Int, ch: Int): Float = data[((b * size + g) * size + r) * 3 + ch]

    /**
     * The table as a 2D atlas of `size² × size` ARGB pixels for the GPU: pixel (x = r + b·size, y = g). Values are
     * rounded to 8 bits per channel.
     */
    fun toAtlasArgb(): IntArray {
        val w = size * size
        val out = IntArray(w * size)
        for (b in 0 until size) for (g in 0 until size) for (r in 0 until size) {
            val i = ((b * size + g) * size + r) * 3
            out[g * w + r + b * size] = argb(data[i], data[i + 1], data[i + 2])
        }
        return out
    }

    /** Adobe/Resolve `.cube` text (the format the CC0 LUTs are published in, docs/EDITING.md §5). */
    fun toCube(title: String): String = buildString {
        append("# CloudBridge in-house LUT. CC0 1.0 Universal (public domain dedication).\n")
        append("TITLE \"").append(title.replace("\"", "")).append("\"\n")
        append("LUT_3D_SIZE ").append(size).append('\n')
        for (i in 0 until size * size * size) {
            append(String.format(Locale.ROOT, "%.6f %.6f %.6f\n", data[i * 3], data[i * 3 + 1], data[i * 3 + 2]))
        }
    }

    companion object {
        /** Bakes [fn] (encoded sRGB in → out, 0..1) into a table of [size]³. */
        fun bake(size: Int, fn: (r: Float, g: Float, b: Float, out: FloatArray) -> Unit): Lut3D {
            val data = FloatArray(size * size * size * 3)
            val tmp = FloatArray(3)
            val n1 = (size - 1).toFloat()
            for (b in 0 until size) for (g in 0 until size) for (r in 0 until size) {
                fn(r / n1, g / n1, b / n1, tmp)
                val i = ((b * size + g) * size + r) * 3
                data[i] = tmp[0].coerceIn(0f, 1f)
                data[i + 1] = tmp[1].coerceIn(0f, 1f)
                data[i + 2] = tmp[2].coerceIn(0f, 1f)
            }
            return Lut3D(size, data)
        }

        /** Parses `.cube` text (3D tables only; DOMAIN_MIN/MAX must be the default 0..1). */
        fun parseCube(text: String): Lut3D {
            var size = -1
            val values = ArrayList<Float>()
            text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }.forEach { line ->
                val parts = line.split(Regex("\\s+"))
                when {
                    parts[0] == "LUT_3D_SIZE" -> size = parts[1].toInt()
                    parts[0] == "TITLE" -> Unit
                    parts[0] == "DOMAIN_MIN" -> require(parts.drop(1).all { it.toFloat() == 0f }) { "unsupported domain" }
                    parts[0] == "DOMAIN_MAX" -> require(parts.drop(1).all { it.toFloat() == 1f }) { "unsupported domain" }
                    parts[0] == "LUT_1D_SIZE" -> throw IllegalArgumentException("1D LUTs are not supported")
                    else -> {
                        require(parts.size == 3) { "malformed LUT line" }
                        parts.forEach { values += it.toFloat() }
                    }
                }
            }
            require(size > 0) { "missing LUT_3D_SIZE" }
            return Lut3D(size, values.toFloatArray())
        }

        fun argb(r: Float, g: Float, b: Float): Int =
            (0xFF shl 24) or (quantize(r) shl 16) or (quantize(g) shl 8) or quantize(b)

        fun quantize(v: Float): Int = (v.coerceIn(0f, 1f) * 255f + 0.5f).toInt()
    }
}
