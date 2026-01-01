// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.adaptive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class WindowModelTest {
    @Test
    fun widthClassesFollowMaterialBreakpoints() {
        assertEquals(WidthClass.COMPACT, WindowModel.widthClassOf(599.9f))
        assertEquals(WidthClass.MEDIUM, WindowModel.widthClassOf(600f))
        assertEquals(WidthClass.MEDIUM, WindowModel.widthClassOf(839f))
        assertEquals(WidthClass.EXPANDED, WindowModel.widthClassOf(840f))
        assertEquals(WidthClass.LARGE, WindowModel.widthClassOf(1200f))
    }

    @Test
    fun heightClasses() {
        assertEquals(HeightClass.COMPACT, WindowModel.heightClassOf(479f))
        assertEquals(HeightClass.MEDIUM, WindowModel.heightClassOf(480f))
        assertEquals(HeightClass.EXPANDED, WindowModel.heightClassOf(900f))
    }

    @Test
    fun postureFromFoldingFeature() {
        assertEquals(Posture.FLAT, Devices.cover.posture)
        assertEquals(Posture.FLAT, Devices.innerFlat.posture)
        assertEquals(Posture.TABLETOP, Devices.tabletop.posture)
        assertEquals(Posture.BOOK, Devices.book.posture)
    }

    @Test
    fun deviceProfilesHaveExpectedClasses() {
        assertEquals(WidthClass.COMPACT, Devices.cover.widthClass)
        assertEquals(WidthClass.MEDIUM, Devices.innerFlat.widthClass)
        assertEquals(WidthClass.EXPANDED, Devices.innerLandscapeFlat.widthClass)
        assertEquals(WidthClass.LARGE, Devices.dex.widthClass)
        assertEquals(WidthClass.COMPACT, Devices.popUp.widthClass)
        assertEquals(HeightClass.MEDIUM, Devices.popUp.heightClass)
    }

    @Test
    fun hingeFromPixelsConvertsToDp() {
        val h = WindowModels.hinge(1000, 0, 1000, 2000, density = 2.5f, horizontal = false, halfOpened = true, separating = true, fullOcclusion = false)
        assertEquals(RectDp(400f, 0f, 400f, 800f), h.bounds)
        assertEquals(HingeOrientation.VERTICAL, h.orientation)
        assertEquals(Posture.BOOK, WindowModel.postureOf(h))
    }

    @Test
    fun hingeIsTranslatedIntoAChildArea() {
        // A rail 80 dp wide sits left of the Photos area; the fold at x=356 is at x=276 inside the area.
        val local = Devices.book.hinge!!.localTo(80f, 0f, 632f, 800f)
        assertNotNull(local)
        assertEquals(276f, local!!.bounds.left, 0.01f)
    }

    @Test
    fun hingeOutsideOrOnTheEdgeOfAnAreaDoesNotSplitIt() {
        val hinge = Devices.book.hinge!!
        // Area entirely right of the fold (split-screen on the right half).
        assertNull(hinge.localTo(356f, 0f, 356f, 800f))
        // Area entirely left of the fold.
        assertNull(hinge.localTo(0f, 0f, 356f, 800f))
    }

    @Test
    fun avoidFlagCoversHalfOpenedSeparatingAndOccludingHinges() {
        val base = Hinge(RectDp(0f, 0f, 0f, 10f), HingeOrientation.VERTICAL, halfOpened = false, separating = false, occluding = false)
        assertEquals(false, base.avoid)
        assertEquals(true, base.copy(separating = true).avoid)
        assertEquals(true, base.copy(occluding = true).avoid)
        assertEquals(true, base.copy(halfOpened = true).avoid)
    }
}
