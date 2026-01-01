// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.editor

import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.sqrt

/** Pure decisions behind "Save as copy"; unit-tested on the JVM. */
object ExportPlanning {
    /** Gallery folders of the saved copies. Nothing else is ever written to shared storage. */
    const val PHOTO_RELATIVE_PATH = "Pictures/CloudBridge"
    const val VIDEO_RELATIVE_PATH = "Movies/CloudBridge"
    const val JPEG_QUALITY = 95

    private val STAMP = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss", Locale.ROOT)

    /**
     * Display name of a saved copy: a timestamp only. It never contains the hub asset id or the original filename, so
     * the gallery entry cannot be linked back to the library item by name.
     */
    fun displayName(now: LocalDateTime, extension: String): String = "CloudBridge_${STAMP.format(now)}.$extension"

    /**
     * Longest-side target for decoding an original of [width] × [height] so that one ARGB copy of it uses at most
     * [budgetBytes] (the renderer keeps the source as an `IntArray`). Null means full resolution fits.
     */
    fun decodeTarget(width: Int, height: Int, budgetBytes: Long): Pair<Int, Int>? {
        val pixels = width.toLong() * height
        val maxPixels = budgetBytes / BYTES_PER_PIXEL
        if (pixels <= maxPixels) return null
        val s = sqrt(maxPixels.toDouble() / pixels)
        return max(1, (width * s).toInt()) to max(1, (height * s).toInt())
    }

    /**
     * Memory available for the decoded source: a share of what the Java heap can still grow by, capped so a huge
     * panorama cannot starve the app.
     */
    fun sourceBudget(maxHeap: Long, usedHeap: Long): Long =
        ((maxHeap - usedHeap).coerceAtLeast(0) * HEAP_SHARE).toLong().coerceAtMost(MAX_SOURCE_BYTES)

    /**
     * Whether the original has the same picture as the preview the user edited. The hub's preview shows the current
     * (possibly Apple-edited) version, the original is the unedited file, so a different
     * aspect ratio means the crop would land on different content.
     */
    fun sameFraming(previewW: Int, previewH: Int, originalW: Int, originalH: Int): Boolean {
        if (previewW <= 0 || previewH <= 0 || originalW <= 0 || originalH <= 0) return false
        val a = previewW.toDouble() / previewH
        val b = originalW.toDouble() / originalH
        // A 1600 px preview rounds its short side: allow the rounding of one preview pixel plus 0.5 %.
        val tolerance = 0.005 + 1.0 / minOf(previewW, previewH)
        return abs(a - b) / b <= tolerance
    }

    /** Integer progress 0..100 from rendered rows. */
    fun percent(done: Int, total: Int): Int = if (total <= 0) 0 else ceil(done * 100.0 / total).toInt().coerceIn(0, 100)

    const val BYTES_PER_PIXEL = 4L
    private const val HEAP_SHARE = 0.45
    /** 400 MB ≈ 100 MP: far above any phone or camera JPEG/HEIC the library is likely to hold. */
    private const val MAX_SOURCE_BYTES = 400L * 1024 * 1024
}
