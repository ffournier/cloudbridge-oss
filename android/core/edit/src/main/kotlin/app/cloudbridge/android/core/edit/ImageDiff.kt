// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.edit

import kotlin.math.abs

/**
 * Per-channel difference between two equally sized images, in 8-bit levels. Used by the golden tests and by the GPU
 * GPU parity check on the device.
 */
data class ImageDiff(val maxAbs: Int, val meanAbs: Double, val over: Int, val threshold: Int, val pixels: Int) {
    /** Share of channel samples whose difference exceeds [threshold]. */
    val overFraction: Double get() = over.toDouble() / (pixels * 3).coerceAtLeast(1)

    fun within(tolerance: Tolerance): Boolean =
        meanAbs <= tolerance.meanAbs && overFraction <= tolerance.maxOverFraction && maxAbs <= tolerance.hardMax

    override fun toString(): String =
        "max=$maxAbs mean=${"%.3f".format(meanAbs)} over$threshold=${"%.4f".format(overFraction)}"

    /**
     * Acceptance: a low mean, few samples above [threshold] levels (bilinear filtering and half-precision maths on the
     * GPU differ at hard edges), and never a gross error above [hardMax].
     */
    data class Tolerance(val meanAbs: Double, val threshold: Int, val maxOverFraction: Double, val hardMax: Int)

    companion object {
        /** The GPU preview vs CPU renderer contract (docs/EDITING.md §4). */
        val GPU_PREVIEW = Tolerance(meanAbs = 1.5, threshold = 6, maxOverFraction = 0.01, hardMax = 48)

        /** Golden images: the CPU renderer must reproduce them to rounding. */
        val GOLDEN = Tolerance(meanAbs = 0.05, threshold = 1, maxOverFraction = 0.0, hardMax = 1)

        fun of(a: RgbImage, b: RgbImage, threshold: Int = 6): ImageDiff {
            require(a.width == b.width && a.height == b.height) { "size mismatch ${a.width}x${a.height} vs ${b.width}x${b.height}" }
            var max = 0
            var sum = 0L
            var over = 0
            for (i in a.argb.indices) {
                val p = a.argb[i]
                val q = b.argb[i]
                for (shift in intArrayOf(16, 8, 0)) {
                    val d = abs((p shr shift and 0xFF) - (q shr shift and 0xFF))
                    if (d > max) max = d
                    if (d > threshold) over++
                    sum += d
                }
            }
            return ImageDiff(max, sum.toDouble() / (a.argb.size * 3), over, threshold, a.argb.size)
        }
    }
}
