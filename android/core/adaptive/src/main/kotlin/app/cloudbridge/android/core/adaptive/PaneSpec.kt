// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.adaptive

import kotlin.math.ceil
import kotlin.math.floor

/**
 * Pane layout of the Photos destination, decided from the space it actually has (not the whole window: the
 * navigation rail takes part of it) and from the hinge expressed in that area's coordinates.
 *
 * Layouts (docs/UX_FOLD.md):
 * - [PhotosPaneSpec.Single]: one pane at a time (cover display, phones, narrow split-screen, pop-up windows).
 * - [PhotosPaneSpec.Columns]: library / grid / viewer side by side (inner display, tablets, DeX). The library
 *   pane is optional; with a vertical half-opened hinge (book posture) the split sits exactly on the hinge.
 * - [PhotosPaneSpec.Tabletop]: half-opened with a horizontal hinge and a photo open: the photo stage above the
 *   hinge, the control deck (filmstrip, details, actions) below it.
 */
sealed interface PhotosPaneSpec {
    data class Single(val showViewer: Boolean) : PhotosPaneSpec

    data class Columns(
        val library: Span?,
        val grid: Span,
        val detail: Span?,
        /** True when the grid/detail boundary follows a separating hinge (book posture). */
        val hingeAligned: Boolean,
    ) : PhotosPaneSpec

    data class Tabletop(val stage: Span, val deck: Span) : PhotosPaneSpec
}

/** A slice of the area along one axis, in dp. */
data class Span(val start: Float, val size: Float) {
    val end: Float get() = start + size
}

data class PhotosPaneInput(
    val widthDp: Float,
    val heightDp: Float,
    val posture: Posture,
    /** Hinge in the Photos area's own coordinates ([Hinge.localTo]), or null. */
    val localHinge: Hinge?,
    /** User's library-pane choice: null = layout default, true = open, false = collapsed. */
    val libraryRequested: Boolean?,
    val hasSelection: Boolean,
)

object PaneSpecs {
    const val LIBRARY_MIN = 240f
    const val LIBRARY_MAX = 300f
    const val GRID_MIN = 280f
    const val DETAIL_MIN = 320f
    const val SIDE_MIN = 280f
    const val TABLETOP_STAGE_MIN = 160f
    const val TABLETOP_DECK_MIN = 140f

    fun photos(input: PhotosPaneInput): PhotosPaneSpec {
        val w = input.widthDp
        val h = input.heightDp
        val hinge = input.localHinge?.takeIf { it.avoid }

        // Tabletop: only while a photo is open; the grid is a scrolling surface and simply spans the window.
        if (input.posture == Posture.TABLETOP && input.hasSelection && hinge?.orientation == HingeOrientation.HORIZONTAL) {
            val stage = hinge.bounds.top
            val deckStart = hinge.bounds.bottom
            if (stage >= TABLETOP_STAGE_MIN && h - deckStart >= TABLETOP_DECK_MIN) {
                return PhotosPaneSpec.Tabletop(Span(0f, stage), Span(deckStart, h - deckStart))
            }
        }

        // A vertical separating hinge: split on it whenever both sides are usable, never straddle it.
        if (hinge?.orientation == HingeOrientation.VERTICAL) {
            val leftW = hinge.bounds.left
            val rightStart = hinge.bounds.right
            val rightW = w - rightStart
            if (leftW >= SIDE_MIN && rightW >= SIDE_MIN) {
                val wantsLibrary = input.libraryRequested == true && leftW >= LIBRARY_MIN + GRID_MIN
                val library = if (wantsLibrary) Span(0f, libraryWidth(leftW - GRID_MIN)) else null
                val gridStart = library?.end ?: 0f
                return PhotosPaneSpec.Columns(
                    library = library,
                    grid = Span(gridStart, leftW - gridStart),
                    detail = Span(rightStart, rightW),
                    hingeAligned = true,
                )
            }
        }

        if (w < WindowModel.MEDIUM_MIN_WIDTH) return PhotosPaneSpec.Single(showViewer = input.hasSelection)

        val libraryOpen = input.libraryRequested ?: (w >= WindowModel.EXPANDED_MIN_WIDTH)
        if (libraryOpen) {
            val lib = libraryWidth(w * 0.24f)
            val rest = w - lib
            if (rest >= GRID_MIN + DETAIL_MIN) {
                val grid = gridWidth(rest)
                return PhotosPaneSpec.Columns(Span(0f, lib), Span(lib, grid), Span(lib + grid, rest - grid), hingeAligned = false)
            }
            // Medium width: collections and grid while browsing; opening a photo collapses the library (see
            // PaneState.onOpenPhoto), so the viewer is never squeezed below DETAIL_MIN.
            if (!input.hasSelection && rest >= GRID_MIN) {
                return PhotosPaneSpec.Columns(Span(0f, lib), Span(lib, rest), detail = null, hingeAligned = false)
            }
        }
        val grid = gridWidth(w)
        return PhotosPaneSpec.Columns(null, Span(0f, grid), Span(grid, w - grid), hingeAligned = false)
    }

    /** Whether opening a photo should collapse the library pane so the viewer fits. */
    fun libraryBlocksViewer(widthDp: Float): Boolean =
        widthDp - libraryWidth(widthDp * 0.24f) < GRID_MIN + DETAIL_MIN

    private fun libraryWidth(available: Float): Float = available.coerceIn(LIBRARY_MIN, LIBRARY_MAX)

    /** The grid takes about 40% of a two-pane split; the photo gets the rest. */
    private fun gridWidth(total: Float): Float =
        (total * 0.4f).coerceIn(GRID_MIN, (total - DETAIL_MIN).coerceAtLeast(GRID_MIN))
}

/** Where the details (info) panel goes inside the viewer pane. */
enum class InfoPlacement {
    /** No room for an inline panel: the viewer's own bottom sheet is used. */
    SHEET,

    /** A column at the end of the viewer pane. */
    SIDE,

    /** A panel under the photo. */
    BOTTOM,
    ;

    companion object {
        const val SIDE_PANEL_WIDTH = 320f
        const val SIDE_MIN_PHOTO = 360f
        const val BOTTOM_MIN_HEIGHT = 560f

        fun of(detailWidthDp: Float, detailHeightDp: Float): InfoPlacement = when {
            detailWidthDp >= SIDE_PANEL_WIDTH + SIDE_MIN_PHOTO -> SIDE
            detailHeightDp >= BOTTOM_MIN_HEIGHT && detailWidthDp >= PaneSpecs.DETAIL_MIN -> BOTTOM
            else -> SHEET
        }
    }
}

object GridDensity {
    const val MIN_CELL = 56f
    const val MAX_CELL = 220f

    /**
     * Columns actually drawn for the user's preferred count in a grid [gridWidthDp] wide: cells never smaller than
     * [MIN_CELL] (cover display, narrow panes) nor larger than [MAX_CELL] (DeX, wide panes). The preference itself is
     * not changed, so unfolding restores the user's density.
     */
    fun columns(preferred: Int, gridWidthDp: Float, min: Int = 2, max: Int = 8): Int {
        if (gridWidthDp <= 0f) return preferred.coerceIn(min, max)
        val most = floor(gridWidthDp / MIN_CELL).toInt().coerceIn(min, max)
        val least = ceil(gridWidthDp / MAX_CELL).toInt().coerceIn(min, most)
        return preferred.coerceIn(least, most)
    }
}
