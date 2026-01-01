// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.edit

import app.cloudbridge.android.core.edit.CropMath.Handle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class CropMathTest {
    private val frame = FrameSize(4000, 3000)

    @Test fun `unrotated full crop fits as is`() {
        assertEquals(CropRect.FULL, CropMath.constrain(CropRect.FULL, 0f, frame))
    }

    @Test fun `straightening shrinks the full crop to the inscribed rectangle with the same aspect`() {
        for (deg in listOf(-30f, -10f, -1f, 2.5f, 15f, 45f)) {
            val c = CropMath.constrain(CropRect.FULL, deg, frame)
            assertTrue("$deg fits", CropMath.fits(c, deg, frame))
            assertEquals("$deg keeps aspect", 1f, c.w / c.h, 1e-3f)
            assertEquals("$deg centred x", 0.5f, c.centerX, 1e-4f)
            assertEquals("$deg centred y", 0.5f, c.centerY, 1e-4f)
            // Largest: 1% bigger no longer fits.
            val bigger = CropRect(c.centerX - c.w * 0.505f, c.centerY - c.h * 0.505f, c.w * 1.01f, c.h * 1.01f)
            assertTrue("$deg is maximal", !CropMath.fits(bigger, deg, frame))
        }
    }

    @Test fun `known inscribed size for a square frame at 45 degrees`() {
        // A square rotated by 45° contains a centred square of side 1/√2 of its own.
        val c = CropMath.constrain(CropRect.FULL, 45f, FrameSize(1000, 1000))
        assertEquals(1f / Math.sqrt(2.0).toFloat(), c.w, 2e-3f)
    }

    @Test fun `aspect presets produce the requested pixel ratio inside the current crop`() {
        AspectRatio.entries.filter { it.ratio != null }.forEach { preset ->
            val c = CropMath.withAspect(CropRect.FULL, preset.ratio, 0f, frame)
            assertEquals(preset.key, preset.ratio!!, c.w * frame.width / (c.h * frame.height), 1e-3f)
            assertTrue(c.w == 1f || c.h == 1f || kotlin.math.abs(c.w - 1f) < 1e-4f || kotlin.math.abs(c.h - 1f) < 1e-4f)
        }
        val original = CropMath.withAspect(CropRect(0f, 0f, 0.5f, 1f), AspectRatio.ORIGINAL.pixelRatio(4000, 3000), 0f, frame)
        assertEquals(4f / 3f, original.w * 4000 / (original.h * 3000), 1e-3f)
        assertEquals(null, AspectRatio.FREE.pixelRatio(4000, 3000))
    }

    @Test fun `random drags always leave a valid crop`() {
        val rnd = Random(42)
        var crop = CropMath.constrain(CropRect.FULL, 8f, frame)
        repeat(2000) {
            val handle = Handle.entries[rnd.nextInt(Handle.entries.size)]
            val ratio = if (rnd.nextBoolean()) null else 1.5f
            crop = CropMath.drag(crop, handle, rnd.nextFloat() * 0.4f - 0.2f, rnd.nextFloat() * 0.4f - 0.2f, ratio, 8f, frame)
            assertTrue("$handle → $crop", CropMath.fits(crop, 8f, frame))
            assertTrue(crop.w >= CropRect.MIN_SIZE && crop.h >= CropRect.MIN_SIZE)
        }
    }

    @Test fun `corner drag with a ratio keeps the ratio and the opposite corner`() {
        val c0 = CropMath.withAspect(CropRect(0.2f, 0.2f, 0.6f, 0.6f), 1f, 0f, frame)
        val dragged = CropMath.drag(c0, Handle.BOTTOM_RIGHT, -0.1f, -0.02f, 1f, 0f, frame)
        assertEquals(1f, dragged.w * 4000 / (dragged.h * 3000), 1e-3f)
        assertEquals(c0.x, dragged.x, 1e-5f)
        assertEquals(c0.y, dragged.y, 1e-5f)
    }

    @Test fun `move keeps the size and stops at the frame edge`() {
        val c = CropRect(0.1f, 0.1f, 0.5f, 0.5f)
        val moved = CropMath.drag(c, Handle.MOVE, 0.9f, -0.5f, null, 0f, frame)
        assertEquals(0.5f, moved.w, 1e-6f)
        assertEquals(0.5f, moved.x, 1e-6f)
        assertEquals(0f, moved.y, 1e-6f)
    }

    @Test fun `edge drags are ignored when the ratio is locked`() {
        val c = CropRect(0.1f, 0.1f, 0.5f, 0.5f)
        assertEquals(c, CropMath.drag(c, Handle.LEFT, 0.05f, 0f, 1f, 0f, frame))
        val free = CropMath.drag(c, Handle.LEFT, 0.05f, 0f, null, 0f, frame)
        assertEquals(0.15f, free.x, 1e-6f)
        assertEquals(0.45f, free.w, 1e-6f)
    }
}
