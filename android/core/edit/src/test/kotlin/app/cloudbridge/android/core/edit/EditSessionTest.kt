// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.edit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EditSessionTest {
    private val start = EditSession(4000, 3000)

    @Test fun `a slider drag is one undo step`() {
        var s = start
        for (v in 1..50) s = s.adjust(Adjustment.CONTRAST, v.toFloat(), preview = true)
        s = s.commit()
        assertEquals(50f, s.recipe.adjust.contrast)
        s = s.undo()
        assertEquals(0f, s.recipe.adjust.contrast)
        assertFalse(s.canUndo)
        assertTrue(s.canRedo)
    }

    @Test fun `values are clamped and reset returns the neutral value`() {
        var s = start.adjust(Adjustment.EXPOSURE, 99f)
        assertEquals(5f, s.recipe.adjust.exposure)
        s = s.resetAdjustment(Adjustment.EXPOSURE)
        assertTrue(s.recipe.isIdentity)
        assertFalse(s.isEdited)
    }

    @Test fun `straighten keeps an untouched crop maximal and a touched crop inside`() {
        var s = start.straighten(10f)
        val auto = s.recipe.geometry.crop
        assertTrue(CropMath.fits(auto, 10f, s.frame))
        // Back to 0 restores the full frame because the crop was never touched.
        s = s.straighten(0f)
        assertTrue(s.recipe.geometry.crop.isFull)
        // After a manual drag the crop is only constrained, never regrown.
        s = s.dragCrop(CropMath.Handle.TOP_LEFT, 0.2f, 0.2f, preview = false)
        val touched = s.recipe.geometry.crop
        s = s.straighten(3f)
        assertTrue(CropMath.fits(s.recipe.geometry.crop, 3f, s.frame))
        assertTrue(s.recipe.geometry.crop.w <= touched.w + 1e-6f)
    }

    @Test fun `aspect preset picks the largest crop of that ratio`() {
        val s = start.aspect(AspectRatio.SQUARE)
        val c = s.recipe.geometry.crop
        assertEquals("1:1", s.recipe.geometry.aspect)
        assertEquals(1f, c.w * 4000 / (c.h * 3000), 1e-3f)
        assertEquals(1f, c.h, 1e-5f)
        val drag = s.dragCrop(CropMath.Handle.BOTTOM_RIGHT, -0.1f, 0f, preview = false).recipe.geometry.crop
        assertEquals("ratio survives a corner drag", 1f, drag.w * 4000 / (drag.h * 3000), 1e-3f)
    }

    @Test fun `rotation swaps the frame and the aspect preset`() {
        val s = start.aspect(AspectRatio.R4_3).rotateClockwise()
        assertEquals(FrameSize(3000, 4000), s.frame)
        assertEquals("3:4", s.recipe.geometry.aspect)
        assertEquals(90, s.recipe.geometry.rotate90)
    }

    @Test fun `filters are validated`() {
        var s = start.filter("cb.noir", 40f)
        assertEquals(Filter("cb.noir", 40f), s.recipe.filter)
        s = s.filter("not-a-lut")
        assertNull(s.recipe.filter)
        s = s.filter("cb.mono").filter("cb.mono", 30f, preview = true).commit()
        assertEquals(30f, s.recipe.filter!!.strength)
    }

    @Test fun `reset geometry keeps colour, reset all clears everything`() {
        var s = start.adjust(Adjustment.SATURATION, 20f).rotateClockwise().straighten(5f)
        s = s.resetGeometry()
        assertTrue(s.recipe.geometry.isIdentity)
        assertEquals(20f, s.recipe.adjust.saturation)
        s = s.resetAll()
        assertTrue(s.recipe.isIdentity)
        assertTrue(s.canUndo)
    }

    @Test fun `every recipe the session produces is valid recipe v1`() {
        var s = start
        val steps: List<(EditSession) -> EditSession> = listOf(
            { it.adjust(Adjustment.HIGHLIGHTS, -60f) }, { it.straighten(-12f) }, { it.aspect(AspectRatio.R16_9) },
            { it.dragCrop(CropMath.Handle.MOVE, 0.3f, 0.3f, false) }, { it.rotateClockwise() }, { it.flipHorizontal() },
            { it.filter("cb.fade", 70f) }, { it.flipVertical() }, { it.straighten(30f) },
        )
        steps.forEach { step ->
            s = step(s)
            assertEquals(emptyList<String>(), RecipeCodec.validate(s.recipe))
            assertEquals(s.recipe, RecipeCodec.decode(RecipeCodec.encode(s.recipe)))
        }
    }
}
