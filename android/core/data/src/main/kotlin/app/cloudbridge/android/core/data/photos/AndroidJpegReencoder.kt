// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.data.photos

import android.graphics.Bitmap
import android.graphics.ImageDecoder
import java.io.File

/**
 * [ImageReencoder] on Android: `ImageDecoder` decodes HEIC/HEIF (and the other formats the platform supports) with
 * the EXIF orientation already applied, and `Bitmap.compress` writes a JPEG that carries no metadata at all.
 * The decoded size is capped at [maxPixels] so a very large image can't exhaust memory.
 */
class AndroidJpegReencoder(private val quality: Int = 92, private val maxPixels: Long = 50_000_000L) : ImageReencoder {
    override fun reencodeToJpeg(source: File, target: File) {
        val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(source)) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            val px = info.size.width.toLong() * info.size.height
            if (px > maxPixels) {
                val scale = kotlin.math.sqrt(maxPixels.toDouble() / px)
                decoder.setTargetSize((info.size.width * scale).toInt().coerceAtLeast(1), (info.size.height * scale).toInt().coerceAtLeast(1))
            }
        }
        try {
            target.outputStream().use { out ->
                check(bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)) { "JPEG encoding failed" }
            }
        } finally {
            bitmap.recycle()
        }
    }
}
