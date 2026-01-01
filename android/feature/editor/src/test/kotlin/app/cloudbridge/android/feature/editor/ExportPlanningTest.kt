// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.editor

import androidx.compose.ui.geometry.Offset
import app.cloudbridge.android.core.edit.CropMath
import app.cloudbridge.android.core.edit.CropRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime

class ExportPlanningTest {
    @Test fun `saved copies are named by time only, in the CloudBridge folders`() {
        val name = ExportPlanning.displayName(LocalDateTime.of(2026, 11, 27, 9, 5, 3), "jpg")
        assertEquals("CloudBridge_20261127_090503.jpg", name)
        assertEquals("Pictures/CloudBridge", ExportPlanning.PHOTO_RELATIVE_PATH)
        assertEquals("Movies/CloudBridge", ExportPlanning.VIDEO_RELATIVE_PATH)
        assertTrue(Regex("CloudBridge_\\d{8}_\\d{6}\\.mp4").matches(ExportPlanning.displayName(LocalDateTime.now(), "mp4")))
    }

    @Test fun `full resolution when the budget allows, scaled down otherwise`() {
        assertNull(ExportPlanning.decodeTarget(4032, 3024, 4032L * 3024 * 4))
        val t = ExportPlanning.decodeTarget(8000, 6000, 24_000_000L * 4)!!
        assertTrue(t.first.toLong() * t.second <= 24_000_000L)
        assertEquals(8000.0 / 6000.0, t.first.toDouble() / t.second, 0.01)
    }

    @Test fun `source budget is a share of free heap, capped`() {
        assertEquals(0L, ExportPlanning.sourceBudget(100, 200))
        assertEquals(45L * 1024 * 1024, ExportPlanning.sourceBudget(200L * 1024 * 1024, 100L * 1024 * 1024))
        assertEquals(400L * 1024 * 1024, ExportPlanning.sourceBudget(4L * 1024 * 1024 * 1024, 0))
    }

    @Test fun `framing check accepts the scaled preview and rejects a different aspect`() {
        assertTrue(ExportPlanning.sameFraming(1600, 1200, 4032, 3024))
        assertTrue("preview short side rounded", ExportPlanning.sameFraming(1600, 1199, 4032, 3024))
        assertTrue(ExportPlanning.sameFraming(1200, 1600, 3024, 4032))
        assertFalse("Apple crop to square", ExportPlanning.sameFraming(1600, 1600, 4032, 3024))
        assertFalse("rotated in Photos", ExportPlanning.sameFraming(1200, 1600, 4032, 3024))
        assertFalse(ExportPlanning.sameFraming(0, 1, 1, 1))
    }

    @Test fun `progress percent`() {
        assertEquals(0, ExportPlanning.percent(0, 100))
        assertEquals(1, ExportPlanning.percent(1, 300))
        assertEquals(100, ExportPlanning.percent(300, 300))
        assertEquals(0, ExportPlanning.percent(5, 0))
    }

    @Test fun `crop handle hit testing prefers corners, then edges, then move`() {
        val c = CropRect(0.25f, 0.25f, 0.5f, 0.5f) // 100..300 in a 400 × 400 overlay
        assertEquals(CropMath.Handle.TOP_LEFT, hit(Offset(105f, 95f), c, 400f, 400f, 20f))
        assertEquals(CropMath.Handle.BOTTOM_RIGHT, hit(Offset(310f, 299f), c, 400f, 400f, 20f))
        assertEquals(CropMath.Handle.TOP, hit(Offset(200f, 110f), c, 400f, 400f, 20f))
        assertEquals(CropMath.Handle.RIGHT, hit(Offset(290f, 200f), c, 400f, 400f, 20f))
        assertEquals(CropMath.Handle.MOVE, hit(Offset(200f, 200f), c, 400f, 400f, 20f))
        assertNull(hit(Offset(20f, 20f), c, 400f, 400f, 20f))
    }
}
