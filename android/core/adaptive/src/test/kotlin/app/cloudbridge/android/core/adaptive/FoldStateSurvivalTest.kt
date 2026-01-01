// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.adaptive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * State survives fold, unfold, posture changes and resizes. The selection is owned by the feature ViewModel
 * (SavedStateHandle) and modelled here as `selected`; the pane choices are [PaneState]. After every transition the
 * state is also round-tripped through its saveable form, as rememberSaveable does on process death.
 */
class FoldStateSurvivalTest {
    private var state = PaneState()
    private var selected = false

    private fun layout(m: WindowModel): PhotosPaneSpec {
        state = PaneState.fromSaveable(state.toSaveable()) // process-death round trip at every step
        return PaneSpecs.photos(Devices.input(m, state.libraryRequested, selected))
    }

    private fun infoInline(spec: PhotosPaneSpec, heightDp: Float): Boolean = state.infoOpen && when (spec) {
        is PhotosPaneSpec.Tabletop -> true
        is PhotosPaneSpec.Columns -> spec.detail?.let { InfoPlacement.of(it.size, heightDp) != InfoPlacement.SHEET } ?: false
        is PhotosPaneSpec.Single -> false
    }

    @Test
    fun viewerAndDetailsSurviveFoldAndUnfold() {
        // Inner display: open a photo, show details.
        selected = true
        state = state.onOpenPhoto(Devices.innerFlat.widthDp)
        var spec = layout(Devices.innerFlat)
        assertNotNull((spec as PhotosPaneSpec.Columns).detail)
        state = state.toggleInfo()
        spec = layout(Devices.innerFlat)
        assertTrue(infoInline(spec, Devices.innerFlat.heightDp))
        assertEquals(BackTarget.CLOSE_INFO, PaneBack.target(spec, selected, infoInline(spec, Devices.innerFlat.heightDp)))

        // Fold: the cover display shows the same photo full screen; details fall back to the sheet.
        spec = layout(Devices.cover)
        assertEquals(PhotosPaneSpec.Single(showViewer = true), spec)
        assertEquals(false, infoInline(spec, Devices.cover.heightDp))
        assertEquals(BackTarget.CLOSE_VIEWER, PaneBack.target(spec, selected, infoInline(spec, Devices.cover.heightDp)))

        // Unfold: photo and inline details are back.
        spec = layout(Devices.innerFlat)
        assertTrue(spec is PhotosPaneSpec.Columns)
        assertTrue(state.infoOpen)
        assertTrue(infoInline(spec, Devices.innerFlat.heightDp))
    }

    @Test
    fun tabletopAndBackToFlat() {
        selected = true
        var spec = layout(Devices.tabletop)
        assertTrue(spec is PhotosPaneSpec.Tabletop)
        assertEquals(BackTarget.CLOSE_VIEWER, PaneBack.target(spec, selected, infoInline(spec, Devices.tabletop.heightDp)))
        state = state.toggleInfo()
        spec = layout(Devices.tabletop)
        assertEquals(BackTarget.CLOSE_INFO, PaneBack.target(spec, selected, infoInline(spec, Devices.tabletop.heightDp)))

        // Filmstrip jumps re-centre the viewer and survive the posture change.
        state = state.onExternalJump().onExternalJump()
        spec = layout(Devices.innerLandscapeFlat)
        assertTrue(spec is PhotosPaneSpec.Columns)
        assertEquals(2, state.viewerEpoch)
        assertTrue(state.infoOpen)
    }

    @Test
    fun libraryChoiceSurvivesResizes() {
        // Medium inner display: open the library while browsing.
        var spec = layout(Devices.innerFlat)
        state = state.toggleLibrary(currentlyShown = (spec as PhotosPaneSpec.Columns).library != null)
        spec = layout(Devices.innerFlat)
        assertNotNull((spec as PhotosPaneSpec.Columns).library)

        // Opening a photo on medium width collapses the library so the viewer fits.
        selected = true
        state = state.onOpenPhoto(Devices.innerFlat.widthDp)
        spec = layout(Devices.innerFlat)
        assertNull((spec as PhotosPaneSpec.Columns).library)
        assertNotNull(spec.detail)
        assertEquals(false, state.libraryRequested)

        // On an expanded window the explicit "collapsed" choice is respected.
        spec = layout(Devices.dex)
        assertNull((spec as PhotosPaneSpec.Columns).library)
    }

    @Test
    fun openingAPhotoOnExpandedWidthKeepsTheLibrary() {
        state = state.copy(libraryRequested = true)
        selected = true
        state = state.onOpenPhoto(Devices.dex.widthDp)
        val spec = layout(Devices.dex) as PhotosPaneSpec.Columns
        assertNotNull(spec.library)
        assertNotNull(spec.detail)
    }

    @Test
    fun selectionClearedByPurgeClosesEveryViewer() {
        selected = false // AssetPurger / revocation cleared the selection in the ViewModel
        for (m in Devices.all) {
            val spec = layout(m)
            assertTrue("no viewer content without a selection on ${m.widthDp}x${m.heightDp}", spec !is PhotosPaneSpec.Tabletop)
            if (spec is PhotosPaneSpec.Single) assertEquals(false, spec.showViewer)
            assertEquals(BackTarget.NONE, PaneBack.target(spec, selected, infoInline = true))
        }
    }

    @Test
    fun saveableFormIsStableForEveryValue() {
        for (lib in listOf(null, true, false)) for (info in listOf(true, false)) for (epoch in listOf(0, 7)) {
            val s = PaneState(lib, info, epoch)
            assertEquals(s, PaneState.fromSaveable(s.toSaveable()))
        }
        assertEquals(PaneState(), PaneState.fromSaveable(emptyList()))
    }
}
