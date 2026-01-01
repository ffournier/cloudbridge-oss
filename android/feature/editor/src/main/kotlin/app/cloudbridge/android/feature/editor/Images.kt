// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.editor

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.net.Uri
import android.provider.MediaStore
import app.cloudbridge.android.core.edit.CpuRenderer
import app.cloudbridge.android.core.edit.Recipe
import app.cloudbridge.android.core.edit.RgbImage
import java.io.File
import java.io.IOException
import java.time.LocalDateTime
import kotlin.math.max
import kotlin.math.roundToInt

/** Bitmap ↔ [RgbImage] and decoding. Every decode is software ARGB_8888 in sRGB, the renderer's working space. */
internal object Images {
    /** Decodes [file] with EXIF orientation applied, scaled so that its long side is at most [maxLongEdge]. */
    fun decodeFit(file: File, maxLongEdge: Int): Bitmap = decode(file) { w, h ->
        val long = max(w, h)
        if (long <= maxLongEdge) null else {
            val s = maxLongEdge.toDouble() / long
            max(1, (w * s).roundToInt()) to max(1, (h * s).roundToInt())
        }
    }

    /**
     * Decodes [file] (JPEG, HEIF, PNG, WebP…) with EXIF orientation applied. [target] receives the oriented size and may
     * return a smaller size to decode at.
     */
    fun decode(file: File, target: (Int, Int) -> Pair<Int, Int>?): Bitmap {
        val source = ImageDecoder.createSource(file)
        val bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.isMutableRequired = false
            // Wide-gamut originals are converted to sRGB, the space the recipe maths and the preview use.
            decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
            target(info.size.width, info.size.height)?.let { (w, h) -> decoder.setTargetSize(w, h) }
        }
        return if (bitmap.config == Bitmap.Config.ARGB_8888) bitmap else bitmap.copy(Bitmap.Config.ARGB_8888, false).also { bitmap.recycle() }
    }

    /** Oriented pixel size of an image file without decoding its pixels. */
    fun size(file: File): Pair<Int, Int> {
        var size: Pair<Int, Int>? = null
        try {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
                size = info.size.width to info.size.height
                throw SizeOnly() // stop before allocating pixels
            }
        } catch (_: SizeOnly) {
        }
        return size ?: throw IOException("Unreadable image")
    }

    private class SizeOnly : RuntimeException()

    fun toRgb(bitmap: Bitmap): RgbImage {
        val px = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(px, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        return RgbImage(bitmap.width, bitmap.height, px)
    }

    fun toBitmap(img: RgbImage): Bitmap =
        Bitmap.createBitmap(img.argb, img.width, img.height, Bitmap.Config.ARGB_8888)

    /**
     * Full-resolution render of [recipe] from [src] into a new bitmap, band by band (the output never exists as a
     * Java array). [progress] receives 0..100.
     */
    fun renderToBitmap(src: RgbImage, recipe: Recipe, outW: Int, outH: Int, cancelled: () -> Boolean, progress: (Int) -> Unit): Bitmap {
        val out = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        val lock = Any()
        var rows = 0
        try {
            CpuRenderer.renderRows(src, recipe, outW, outH, parallel = true, cancelled = cancelled) { y0, n, pixels ->
                synchronized(lock) {
                    out.setPixels(pixels, 0, outW, 0, y0, outW, n)
                    rows += n
                    progress(ExportPlanning.percent(rows, outH))
                }
            }
        } catch (e: Throwable) {
            out.recycle()
            throw e
        }
        return out
    }
}

/**
 * Writes saved copies to the phone's gallery through MediaStore (no storage permission needed on API 29+). Each
 * entry is created pending, filled, then published; a failure deletes the half-written entry. Nothing is written
 * besides the pixels: no EXIF, no location, no recipe, no asset id.
 */
internal object GallerySaver {
    fun saveJpeg(context: Context, bitmap: Bitmap, now: LocalDateTime = LocalDateTime.now()): Uri {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, ExportPlanning.displayName(now, "jpg"))
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            put(MediaStore.MediaColumns.RELATIVE_PATH, ExportPlanning.PHOTO_RELATIVE_PATH)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        return insertAndWrite(resolver, imagesCollection(), values) { out ->
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, ExportPlanning.JPEG_QUALITY, out)) throw IOException("JPEG encoding failed")
        }
    }

    fun saveVideo(context: Context, file: File, now: LocalDateTime = LocalDateTime.now()): Uri {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, ExportPlanning.displayName(now, "mp4"))
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            put(MediaStore.MediaColumns.RELATIVE_PATH, ExportPlanning.VIDEO_RELATIVE_PATH)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        return insertAndWrite(resolver, videoCollection(), values) { out -> file.inputStream().use { it.copyTo(out, 256 * 1024) } }
    }

    // minSdk 29: VOLUME_EXTERNAL_PRIMARY and RELATIVE_PATH are always available.
    private fun imagesCollection(): Uri = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)

    private fun videoCollection(): Uri = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)

    private fun insertAndWrite(resolver: ContentResolver, collection: Uri, values: ContentValues, write: (java.io.OutputStream) -> Unit): Uri {
        val uri = resolver.insert(collection, values) ?: throw IOException("The gallery refused the new item")
        try {
            resolver.openOutputStream(uri, "w")?.use(write) ?: throw IOException("Could not open the gallery item")
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            return uri
        } catch (e: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }
    }
}
