// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.edit

/** 256-bin histograms of an image: per channel and luminance (Rec. 709 weights on encoded values). */
class Histogram(val red: IntArray, val green: IntArray, val blue: IntArray, val luma: IntArray) {
    val total: Long get() = red.sumOf { it.toLong() }

    /** Largest bin over all four histograms, ignoring the clipped end bins (they would flatten the display). */
    fun displayMax(): Int = maxOf(maxInner(red), maxInner(green), maxInner(blue), maxInner(luma)).coerceAtLeast(1)

    /** Share of pixels with at least one channel at 255 (clipped highlights) and at 0 (crushed shadows). */
    fun clipping(): Pair<Float, Float> {
        val n = total.coerceAtLeast(1).toFloat()
        return maxOf(red[255], green[255], blue[255]) / n to maxOf(red[0], green[0], blue[0]) / n
    }

    private fun maxInner(a: IntArray): Int {
        var m = 0
        for (i in 1 until 255) if (a[i] > m) m = a[i]
        return m
    }

    companion object {
        /** Histogram of every [step]-th pixel in both directions (a cheap estimate for live display). */
        fun of(image: RgbImage, step: Int = 1): Histogram {
            val r = IntArray(256)
            val g = IntArray(256)
            val b = IntArray(256)
            val l = IntArray(256)
            val s = step.coerceAtLeast(1)
            var y = 0
            while (y < image.height) {
                var x = 0
                while (x < image.width) {
                    val p = image.argb[y * image.width + x]
                    val pr = p shr 16 and 0xFF
                    val pg = p shr 8 and 0xFF
                    val pb = p and 0xFF
                    r[pr]++; g[pg]++; b[pb]++
                    l[(0.2126f * pr + 0.7152f * pg + 0.0722f * pb + 0.5f).toInt().coerceIn(0, 255)]++
                    x += s
                }
                y += s
            }
            return Histogram(r, g, b, l)
        }
    }
}
