// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.edit

import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.abs

/** Generated test images only (LANE_RULES: synthetic data, never real photos). */
object Synthetic {
    fun rgb(r: Int, g: Int, b: Int): Int = (0xFF shl 24) or (r shl 16) or (g shl 8) or b

    fun solid(w: Int, h: Int, color: Int) = RgbImage(w, h, IntArray(w * h) { color })

    /**
     * A test chart: hue sweep left→right, brightness top→bottom in the upper two thirds, an 8-bit grey ramp in the
     * lower third, and a white square in the top-left corner so orientation is obvious.
     */
    fun chart(w: Int = 96, h: Int = 64): RgbImage {
        val img = RgbImage(w, h)
        val split = h * 2 / 3
        for (y in 0 until h) for (x in 0 until w) {
            img.argb[y * w + x] = if (y < split) {
                val hue = x.toFloat() / w
                val v = 1f - 0.85f * y / split
                hsv(hue, 0.85f, v)
            } else {
                val g = (x * 255 / (w - 1))
                rgb(g, g, g)
            }
        }
        for (y in 1..4) for (x in 1..4) img.argb[y * w + x] = rgb(255, 255, 255)
        return img
    }

    /** Black frame with one distinct coloured pixel in each corner region, for geometry tests. */
    fun corners(w: Int, h: Int): RgbImage {
        val img = solid(w, h, rgb(0, 0, 0))
        img.argb[0] = RED
        img.argb[w - 1] = GREEN
        img.argb[(h - 1) * w] = BLUE
        img.argb[(h - 1) * w + w - 1] = WHITE
        return img
    }

    /** A horizontal grey ramp 0..255 one row high (every 8-bit level once when w = 256). */
    fun greyRamp(w: Int = 256): RgbImage = RgbImage(w, 1, IntArray(w) { val g = it * 255 / (w - 1); rgb(g, g, g) })

    fun hsv(h: Float, s: Float, v: Float): Int {
        val c = v * s
        val hp = (h * 6f) % 6f
        val x = c * (1 - abs(hp % 2 - 1))
        val (r1, g1, b1) = when (hp.toInt()) {
            0 -> Triple(c, x, 0f)
            1 -> Triple(x, c, 0f)
            2 -> Triple(0f, c, x)
            3 -> Triple(0f, x, c)
            4 -> Triple(x, 0f, c)
            else -> Triple(c, 0f, x)
        }
        val m = v - c
        return rgb(((r1 + m) * 255 + 0.5f).toInt(), ((g1 + m) * 255 + 0.5f).toInt(), ((b1 + m) * 255 + 0.5f).toInt())
    }

    fun channel(p: Int, ch: Int): Int = p shr (16 - ch * 8) and 0xFF

    val RED = rgb(255, 0, 0)
    val GREEN = rgb(0, 255, 0)
    val BLUE = rgb(0, 0, 255)
    val WHITE = rgb(255, 255, 255)

    /** Pure-software transforms used as independent references in geometry tests. */
    fun rotateCw(img: RgbImage): RgbImage {
        val out = RgbImage(img.height, img.width)
        for (y in 0 until img.height) for (x in 0 until img.width) {
            out.argb[x * out.width + (img.height - 1 - y)] = img[x, y]
        }
        return out
    }

    fun mirrorH(img: RgbImage): RgbImage {
        val out = RgbImage(img.width, img.height)
        for (y in 0 until img.height) for (x in 0 until img.width) out.argb[y * img.width + (img.width - 1 - x)] = img[x, y]
        return out
    }

    fun mirrorV(img: RgbImage): RgbImage {
        val out = RgbImage(img.width, img.height)
        for (y in 0 until img.height) for (x in 0 until img.width) out.argb[(img.height - 1 - y) * img.width + x] = img[x, y]
        return out
    }

    fun sub(img: RgbImage, x0: Int, y0: Int, w: Int, h: Int): RgbImage {
        val out = RgbImage(w, h)
        for (y in 0 until h) for (x in 0 until w) out.argb[y * w + x] = img[x0 + x, y0 + y]
        return out
    }
}

object Png {
    fun write(img: RgbImage, file: File) {
        val bi = BufferedImage(img.width, img.height, BufferedImage.TYPE_INT_RGB)
        bi.setRGB(0, 0, img.width, img.height, img.argb, 0, img.width)
        file.parentFile.mkdirs()
        check(ImageIO.write(bi, "png", file)) { "no PNG writer" }
    }

    fun read(file: File): RgbImage {
        val bi = ImageIO.read(file) ?: error("unreadable PNG ${file.name}")
        val px = IntArray(bi.width * bi.height)
        bi.getRGB(0, 0, bi.width, bi.height, px, 0, bi.width)
        for (i in px.indices) px[i] = px[i] or (0xFF shl 24)
        return RgbImage(bi.width, bi.height, px)
    }
}
