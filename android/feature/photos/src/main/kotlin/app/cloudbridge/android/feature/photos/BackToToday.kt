// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.photos

/**
 * The grid's "Today" button: after a long scroll (or a jump to another month) one tap brings back the newest photos.
 *
 * Pure rules, kept out of Compose so they are unit-tested.
 */
internal object BackToToday {
    /** Grid items (photos and month headers) scrolled past before the button appears; a short flick never shows it. */
    const val SHOW_AFTER_ROWS = 10

    /**
     * Up to this many rows from the top the return is a plain animated scroll (those rows are still loaded). Further
     * down the list is restarted from the newest photo instead: Paging keeps only a window around the viewport, so a
     * scroll back would cross placeholders (docs: AssetPaging, "deep jumps never scroll into placeholders").
     */
    const val ANIMATE_ROWS = 6

    /**
     * Shown while a month jump is active (the list starts at that month, not today) or once the grid's first visible
     * item is more than [SHOW_AFTER_ROWS] rows down.
     */
    fun visible(firstVisibleIndex: Int, columns: Int, jumped: Boolean): Boolean =
        jumped || firstVisibleIndex > columns.coerceAtLeast(1) * SHOW_AFTER_ROWS

    /** True when the tap must restart the list at the top (jump active or far down) rather than animate there. */
    fun restartsList(firstVisibleIndex: Int, columns: Int, jumped: Boolean): Boolean =
        jumped || firstVisibleIndex > columns.coerceAtLeast(1) * ANIMATE_ROWS
}
