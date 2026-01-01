// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.edit

import app.cloudbridge.android.core.edit.Synthetic.BLUE
import app.cloudbridge.android.core.edit.Synthetic.GREEN
import app.cloudbridge.android.core.edit.Synthetic.RED
import app.cloudbridge.android.core.edit.Synthetic.WHITE
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GeometryTest {
    private val src = Synthetic.corners(6, 4)

    private fun render(g: Geometry, image: RgbImage = src): RgbImage {
        val plan = GeometryPlan(g, image.width, image.height)
        return CpuRenderer.render(image, Recipe(geometry = g), plan.outWidth, plan.outHeight, parallel = false)
    }

    private fun corners(img: RgbImage) = listOf(img[0, 0], img[img.width - 1, 0], img[0, img.height - 1], img[img.width - 1, img.height - 1])

    @Test fun `identity reproduces the source exactly`() {
        val chart = Synthetic.chart()
        assertArrayEquals(chart.argb, render(Geometry(), chart).argb)
    }

    @Test fun `quarter turns move the corners clockwise and swap the frame`() {
        val r90 = render(Geometry(rotate90 = 90))
        assertEquals(4, r90.width); assertEquals(6, r90.height)
        // Clockwise: top-left goes to top-right, bottom-left to top-left.
        assertEquals(listOf(BLUE, RED, WHITE, GREEN), corners(r90))
        val r180 = render(Geometry(rotate90 = 180))
        assertEquals(listOf(WHITE, BLUE, GREEN, RED), corners(r180))
        val r270 = render(Geometry(rotate90 = 270))
        assertEquals(listOf(GREEN, WHITE, RED, BLUE), corners(r270))
    }

    @Test fun `quarter turns equal an independent software rotation`() {
        val chart = Synthetic.chart(20, 12)
        assertArrayEquals(Synthetic.rotateCw(chart).argb, render(Geometry(rotate90 = 90), chart).argb)
        assertArrayEquals(Synthetic.rotateCw(Synthetic.rotateCw(chart)).argb, render(Geometry(rotate90 = 180), chart).argb)
    }

    @Test fun `mirrors act on the rotated frame`() {
        assertEquals(listOf(GREEN, RED, WHITE, BLUE), corners(render(Geometry(flipH = true))))
        assertEquals(listOf(BLUE, WHITE, RED, GREEN), corners(render(Geometry(flipV = true))))
        // Rotate 90 then mirror left-right: mirror of the rotated picture.
        val chart = Synthetic.chart(20, 12)
        assertArrayEquals(Synthetic.mirrorH(Synthetic.rotateCw(chart)).argb, render(Geometry(rotate90 = 90, flipH = true), chart).argb)
    }

    @Test fun `crop extracts exactly the selected pixels`() {
        val chart = Synthetic.chart(40, 20)
        val g = Geometry(crop = CropRect(0.25f, 0.5f, 0.5f, 0.25f))
        val out = render(g, chart)
        assertEquals(20, out.width); assertEquals(5, out.height)
        assertArrayEquals(Synthetic.sub(chart, 10, 10, 20, 5).argb, out.argb)
    }

    @Test fun `crop is normalised to the rotated frame`() {
        val chart = Synthetic.chart(40, 20)
        // After a quarter turn the frame is 20 × 40; take its left half.
        val out = render(Geometry(rotate90 = 90, crop = CropRect(0f, 0f, 0.5f, 1f)), chart)
        assertEquals(10, out.width); assertEquals(40, out.height)
        assertArrayEquals(Synthetic.sub(Synthetic.rotateCw(chart), 0, 0, 10, 40).argb, out.argb)
    }

    @Test fun `scaled output samples the same picture`() {
        val plan = GeometryPlan(Geometry(crop = CropRect(0f, 0f, 0.5f, 0.5f)), 4000, 3000)
        assertEquals(2000, plan.outWidth); assertEquals(1500, plan.outHeight)
        assertEquals(1024 to 768, plan.scaledSize(1024))
        assertEquals(2000 to 1500, plan.scaledSize(4096))
        val m = plan.outputToSource(1000, 750)
        // Output centre maps to the centre of the cropped quarter.
        assertEquals(1000.0, m.mapX(500.0, 375.0), 1e-9)
        assertEquals(750.0, m.mapY(500.0, 375.0), 1e-9)
    }

    @Test fun `straighten rotates clockwise about the centre`() {
        val plan = GeometryPlan(Geometry(straighten = 90f.coerceAtMost(45f)), 100, 100)
        val m = plan.canvasToSource
        // Centre is fixed.
        assertEquals(50.0, m.mapX(50.0, 50.0), 1e-9)
        assertEquals(50.0, m.mapY(50.0, 50.0), 1e-9)
        // Content turned clockwise by 45°: the canvas point straight above the centre shows source content from the
        // upper-left diagonal.
        val sx = m.mapX(50.0, 20.0)
        val sy = m.mapY(50.0, 20.0)
        assertTrue("x=$sx", sx < 50.0)
        assertTrue("y=$sy", sy < 50.0)
        assertEquals(30.0 / Math.sqrt(2.0), 50.0 - sx, 1e-6)
    }

    @Test fun `rotate clockwise is a visual quarter turn, with mirrors and crop`() {
        // 30 × 20 with crops on whole pixels, so both sides sample pixel centres exactly.
        val chart = Synthetic.chart(30, 20)
        val cases = listOf(
            Geometry(),
            Geometry(flipH = true),
            Geometry(flipV = true),
            Geometry(flipH = true, flipV = true),
            Geometry(rotate90 = 90, flipH = true, crop = CropRect(0.1f, 0.2f, 0.5f, 0.5f)),
            Geometry(rotate90 = 270, crop = CropRect(0f, 0.5f, 0.6f, 0.5f)),
        )
        cases.forEach { g ->
            val before = render(g, chart)
            val after = render(Recipe(geometry = g).rotatedClockwise().geometry, chart)
            assertArrayEquals("case $g", Synthetic.rotateCw(before).argb, after.argb)
        }
    }

    @Test fun `flip actions mirror the visible result`() {
        val chart = Synthetic.chart(30, 20)
        val g = Geometry(rotate90 = 90, crop = CropRect(0.1f, 0.2f, 0.5f, 0.5f))
        val before = render(g, chart)
        assertArrayEquals(Synthetic.mirrorH(before).argb, render(g.flippedHorizontally(), chart).argb)
        assertArrayEquals(Synthetic.mirrorV(before).argb, render(g.flippedVertically(), chart).argb)
    }

    @Test fun `four clockwise turns return to the start`() {
        val r = Recipe(geometry = Geometry(flipH = true, straighten = 4f, crop = CropRect(0.1f, 0.1f, 0.3f, 0.6f), aspect = "4:3"))
        val back = r.rotatedClockwise().rotatedClockwise().rotatedClockwise().rotatedClockwise()
        assertEquals(r.geometry.rotate90, back.geometry.rotate90)
        assertEquals(r.geometry.aspect, back.geometry.aspect)
        assertEquals(r.geometry.crop.x, back.geometry.crop.x, 1e-5f)
        assertEquals(r.geometry.crop.y, back.geometry.crop.y, 1e-5f)
        assertEquals(r.geometry.crop.w, back.geometry.crop.w, 1e-5f)
        assertEquals(r.geometry.crop.h, back.geometry.crop.h, 1e-5f)
        assertEquals("3:4", r.rotatedClockwise().geometry.aspect)
    }
}
