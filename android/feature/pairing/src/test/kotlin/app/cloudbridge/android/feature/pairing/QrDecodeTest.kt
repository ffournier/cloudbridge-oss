// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.pairing

import com.google.zxing.BarcodeFormat
import com.google.zxing.MultiFormatReader
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.qrcode.QRCodeWriter
import org.junit.Assert.assertEquals
import org.junit.Test

class QrDecodeTest {
    private val uri = "cloudbridge://pair?v=1&host=10.0.0.10&port=8640&code=7K3M9QZT2W&ca=" +
        "08ef5aaed5f56c8e300b0a1291f9f92d450d5368970f680a97e9489d24171ba6"

    /** Renders the QR at 6 px/module with a quiet zone; `inverted` = light modules on dark (dark terminal). */
    private fun render(inverted: Boolean): RGBLuminanceSource {
        val m = QRCodeWriter().encode(uri, BarcodeFormat.QR_CODE, 0, 0)
        val scale = 6
        val quiet = 4 * scale
        val w = m.width * scale + 2 * quiet
        val h = m.height * scale + 2 * quiet
        val pixels = IntArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            val mx = (x - quiet) / scale
            val my = (y - quiet) / scale
            val dark = x >= quiet && y >= quiet && mx < m.width && my < m.height && m[mx, my]
            val black = if (inverted) !dark else dark
            pixels[y * w + x] = if (black) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
        }
        return RGBLuminanceSource(w, h, pixels)
    }

    @Test fun decodesNormalQr() {
        val reader = MultiFormatReader().apply { setHints(QrHints) }
        assertEquals(uri, decodeLuminance(reader, render(inverted = false)))
    }

    @Test fun decodesInvertedQrAsPrintedInADarkTerminal() {
        val reader = MultiFormatReader().apply { setHints(QrHints) }
        assertEquals(uri, decodeLuminance(reader, render(inverted = true)))
    }
}
