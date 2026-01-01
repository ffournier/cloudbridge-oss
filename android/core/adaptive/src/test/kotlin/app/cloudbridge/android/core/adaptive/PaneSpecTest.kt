// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.adaptive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PaneSpecTest {
    private fun spec(m: WindowModel, library: Boolean? = null, selected: Boolean = false) =
        PaneSpecs.photos(Devices.input(m, library, selected))

    @Test
    fun coverDisplayIsSinglePane() {
        assertEquals(PhotosPaneSpec.Single(showViewer = false), spec(Devices.cover))
        assertEquals(PhotosPaneSpec.Single(showViewer = true), spec(Devices.cover, selected = true))
    }

    @Test
    fun splitScreenAndPopUpAreSinglePane() {
        assertTrue(spec(Devices.splitScreenHalf, selected = true) is PhotosPaneSpec.Single)
        assertTrue(spec(Devices.popUp) is PhotosPaneSpec.Single)
    }

    @Test
    fun innerDisplayShowsGridAndViewerSideBySide() {
        val s = spec(Devices.innerFlat, selected = true) as PhotosPaneSpec.Columns
        assertNull(s.library)
        assertNotNull(s.detail)
        assertTrue(s.grid.size >= PaneSpecs.GRID_MIN)
        assertTrue(s.detail!!.size >= PaneSpecs.DETAIL_MIN)
        // A flat fold (not separating) does not force the split onto the hinge.
        assertEquals(false, s.hingeAligned)
    }

    @Test
    fun innerDisplayOpensTheLibraryAsThirdPaneOnRequest() {
        val s = spec(Devices.innerFlat, library = true) as PhotosPaneSpec.Columns
        assertNotNull(s.library)
        assertNull("medium width: collections + grid while browsing", s.detail)
    }

    @Test
    fun expandedWidthsShowThreePanesByDefault() {
        for (m in listOf(Devices.innerLandscapeFlat, Devices.tablet, Devices.dex)) {
            val s = spec(m, selected = true) as PhotosPaneSpec.Columns
            assertNotNull("library on ${m.widthDp}", s.library)
            assertNotNull(s.detail)
            assertEquals(m.widthDp, s.detail!!.end, 0.01f)
        }
    }

    @Test
    fun userCanCollapseTheLibraryOnExpandedWidths() {
        val s = spec(Devices.dex, library = false, selected = true) as PhotosPaneSpec.Columns
        assertNull(s.library)
    }

    @Test
    fun bookPostureSplitsExactlyOnTheHinge() {
        val s = spec(Devices.book, selected = true) as PhotosPaneSpec.Columns
        assertTrue(s.hingeAligned)
        assertEquals(356f, s.grid.end, 0.01f)
        assertEquals(356f, s.detail!!.start, 0.01f)
    }

    @Test
    fun occludingHingeGapIsLeftEmpty() {
        val hinge = Hinge(RectDp(340f, 0f, 372f, 800f), HingeOrientation.VERTICAL, halfOpened = false, separating = true, occluding = true)
        val s = PaneSpecs.photos(PhotosPaneInput(712f, 800f, Posture.FLAT, hinge, null, hasSelection = true)) as PhotosPaneSpec.Columns
        assertEquals(340f, s.grid.end, 0.01f)
        assertEquals(372f, s.detail!!.start, 0.01f)
    }

    @Test
    fun tabletopPutsThePhotoAboveTheHingeAndControlsBelow() {
        val s = spec(Devices.tabletop, selected = true) as PhotosPaneSpec.Tabletop
        assertEquals(0f, s.stage.start, 0f)
        assertEquals(320f, s.stage.end, 0.01f)
        assertEquals(320f, s.deck.start, 0.01f)
        assertEquals(640f, s.deck.end, 0.01f)
    }

    @Test
    fun tabletopWithoutAPhotoKeepsTheNormalLayout() {
        assertTrue(spec(Devices.tabletop) is PhotosPaneSpec.Columns)
    }

    @Test
    fun tabletopTooShortFallsBackToColumns() {
        val h = Hinge(RectDp(0f, 120f, 890f, 120f), HingeOrientation.HORIZONTAL, halfOpened = true, separating = true, occluding = false)
        val s = PaneSpecs.photos(PhotosPaneInput(890f, 400f, Posture.TABLETOP, h, null, hasSelection = true))
        assertTrue(s is PhotosPaneSpec.Columns)
    }

    /**
     * No layout breaks: for a sweep of window sizes, postures, library choices and selection states, every pane fits
     * the area, panes do not overlap, minimum widths hold, and no pane straddles a separating hinge.
     */
    @Test
    fun noLayoutBreaksAcrossSizesAndPostures() {
        var checked = 0
        for (w in 280..2000 step 23) {
            for (h in 320..1400 step 61) {
                val wf = w.toFloat()
                val hf = h.toFloat()
                val hinges = listOf(
                    null,
                    Hinge(RectDp(wf / 2, 0f, wf / 2, hf), HingeOrientation.VERTICAL, halfOpened = true, separating = true, occluding = false),
                    Hinge(RectDp(wf / 2, 0f, wf / 2, hf), HingeOrientation.VERTICAL, halfOpened = false, separating = false, occluding = false),
                    Hinge(RectDp(0f, hf / 2, wf, hf / 2), HingeOrientation.HORIZONTAL, halfOpened = true, separating = true, occluding = false),
                )
                for (hinge in hinges) for (library in listOf(null, true, false)) for (selected in listOf(false, true)) {
                    val input = PhotosPaneInput(wf, hf, WindowModel.postureOf(hinge), hinge?.localTo(0f, 0f, wf, hf), library, selected)
                    assertFits(input, PaneSpecs.photos(input))
                    checked++
                }
            }
        }
        assertTrue(checked > 10_000)
    }

    private fun assertFits(input: PhotosPaneInput, spec: PhotosPaneSpec) {
        val eps = 0.01f
        val where = "w=${input.widthDp} h=${input.heightDp} posture=${input.posture} lib=${input.libraryRequested} sel=${input.hasSelection}"
        when (spec) {
            is PhotosPaneSpec.Single -> {
                assertEquals(where, input.hasSelection, spec.showViewer)
                val vertical = input.localHinge?.takeIf { it.avoid && it.orientation == HingeOrientation.VERTICAL }
                if (vertical == null) assertTrue("single pane only below medium: $where", input.widthDp < WindowModel.MEDIUM_MIN_WIDTH)
            }
            is PhotosPaneSpec.Columns -> {
                val panes = listOfNotNull(spec.library, spec.grid, spec.detail)
                panes.zipWithNext().forEach { (a, b) -> assertTrue("overlap: $where", a.end <= b.start + eps) }
                assertTrue("starts inside: $where", panes.first().start >= -eps)
                assertTrue("ends inside: $where", panes.last().end <= input.widthDp + eps)
                spec.library?.let { assertTrue("library min: $where", it.size >= PaneSpecs.LIBRARY_MIN - eps) }
                assertTrue("grid min: $where (${spec.grid.size})", spec.grid.size >= PaneSpecs.GRID_MIN - eps)
                spec.detail?.let {
                    val min = if (spec.hingeAligned) PaneSpecs.SIDE_MIN else PaneSpecs.DETAIL_MIN
                    assertTrue("detail min: $where (${it.size})", it.size >= min - eps)
                }
                if (input.hasSelection) assertNotNull("viewer visible with a selection: $where", spec.detail)
                val hinge = input.localHinge?.takeIf { it.avoid && it.orientation == HingeOrientation.VERTICAL }
                if (hinge != null && spec.hingeAligned) {
                    panes.forEach { p ->
                        val straddles = p.start < hinge.bounds.left - eps && p.end > hinge.bounds.right + eps
                        assertTrue("pane straddles hinge: $where", !straddles)
                    }
                }
            }
            is PhotosPaneSpec.Tabletop -> {
                assertTrue(where, input.hasSelection)
                assertTrue(where, spec.stage.size >= PaneSpecs.TABLETOP_STAGE_MIN)
                assertTrue(where, spec.deck.size >= PaneSpecs.TABLETOP_DECK_MIN)
                assertTrue(where, spec.stage.end <= spec.deck.start + eps)
                assertEquals(where, input.heightDp, spec.deck.end, eps)
            }
        }
    }

    @Test
    fun infoPlacement() {
        assertEquals(InfoPlacement.SIDE, InfoPlacement.of(700f, 800f))
        assertEquals(InfoPlacement.BOTTOM, InfoPlacement.of(430f, 800f))
        assertEquals(InfoPlacement.SHEET, InfoPlacement.of(430f, 500f))
        assertEquals(InfoPlacement.SHEET, InfoPlacement.of(300f, 900f))
    }

    @Test
    fun gridDensityKeepsCellsUsableWithoutChangingThePreference() {
        // Cover display, 8 columns preferred: 384 / 56 = 6 columns at most.
        assertEquals(6, GridDensity.columns(8, 384f))
        // Narrow pane in the three-pane layout.
        assertEquals(5, GridDensity.columns(8, 280f))
        // DeX-wide grid, 2 preferred: cells would be 600 dp; at least 1200/220 -> 6 columns.
        assertEquals(6, GridDensity.columns(2, 1200f))
        // Preference inside the range is kept.
        assertEquals(4, GridDensity.columns(4, 600f))
        // Unknown width (first frame) keeps the preference.
        assertEquals(4, GridDensity.columns(4, 0f))
        // Never outside the global range.
        for (w in 100..3000 step 50) for (p in 2..8) {
            val c = GridDensity.columns(p, w.toFloat())
            assertTrue(c in 2..8)
        }
    }
}
