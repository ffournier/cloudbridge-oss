// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.privategallery

import android.content.Context
import android.graphics.BitmapFactory
import coil3.ImageLoader
import coil3.asImage
import coil3.decode.DataSource
import coil3.fetch.FetchResult
import coil3.fetch.Fetcher
import coil3.fetch.ImageFetchResult
import coil3.key.Keyer
import coil3.memory.MemoryCache
import coil3.request.CachePolicy
import coil3.request.Options
import coil3.serviceLoaderEnabled
import coil3.size.Dimension
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Coil model for a private image. A dedicated type (not a URL string): the ordinary hub ImageLoader has no fetcher
 * for it, so it can never load, let alone disk-cache, private content. [toString] never prints the id.
 */
class PrivateImage(val id: String, val kind: Kind) {
    enum class Kind { THUMB, PREVIEW, ORIGINAL }

    init {
        PrivateIds.require(id)
    }

    override fun equals(other: Any?): Boolean = other is PrivateImage && other.id == id && other.kind == kind
    override fun hashCode(): Int = id.hashCode() * 31 + kind.hashCode()
    override fun toString(): String = "PrivateImage($kind)"
}

/** Memory-cache key; the memory cache is the only cache this loader has. */
internal class PrivateImageKeyer : Keyer<PrivateImage> {
    override fun key(data: PrivateImage, options: Options): String = "private:${data.kind}:${data.id}"
}

/** inSampleSize for decoding a w×h image no larger than needed for [targetW]×[targetH] and never above [maxSide]. */
internal fun privateSampleSize(w: Int, h: Int, targetW: Int?, targetH: Int?, maxSide: Int): Int {
    var s = 1
    if (targetW != null && targetH != null) {
        while (w / (s * 2) >= targetW && h / (s * 2) >= targetH) s *= 2
    }
    while (maxOf(w, h) / s > maxSide) s *= 2
    return s
}

/**
 * The encoded bytes of one private image. Thumbnails and previews are single requests and are retried with backoff on
 * transient failures ([PrivateRetry]: `503 busy`, `504`, `429`, transport errors) so a busy Mac does not leave a tile
 * blank; denials are never retried. Originals are already assembled from many ranged requests and are not retried
 * here.
 */
internal suspend fun privateImageBytes(api: PrivateContentApi, data: PrivateImage, retry: PrivateRetry): ByteArray =
    when (data.kind) {
        PrivateImage.Kind.THUMB -> retry.run { api.thumb(data.id) }
        PrivateImage.Kind.PREVIEW -> retry.run { api.preview(data.id) }
        PrivateImage.Kind.ORIGINAL -> api.original(data.id).also {
            if (it.isVideo) throw PrivateLoadException(PrivateErrorKind.OTHER)
        }.bytes
    }

/**
 * Fetches bytes through [PrivateContentApi] (the pinned client plus the session header) and decodes them in memory
 * with BitmapFactory, returning a finished image. No Coil decoder runs, so no decoder can spill the source to a
 * temporary file. Full-resolution originals are assembled from ranges in memory and decoded with subsampling so the
 * largest side stays within [MAX_ORIGINAL_SIDE] (zoomable, and within GPU texture limits).
 */
internal class PrivateImageFetcher(
    private val data: PrivateImage,
    private val options: Options,
    private val api: PrivateContentApi,
    private val retry: PrivateRetry = PrivateRetry(),
) : Fetcher {
    override suspend fun fetch(): FetchResult {
        val bytes = privateImageBytes(api, data, retry)
        return withContext(Dispatchers.Default) {
            try {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw PrivateLoadException(PrivateErrorKind.OTHER)
                val full = data.kind == PrivateImage.Kind.ORIGINAL
                val sample = privateSampleSize(
                    bounds.outWidth, bounds.outHeight,
                    if (full) null else (options.size.width as? Dimension.Pixels)?.px,
                    if (full) null else (options.size.height as? Dimension.Pixels)?.px,
                    if (full) MAX_ORIGINAL_SIDE else Int.MAX_VALUE,
                )
                val bitmap = BitmapFactory.decodeByteArray(
                    bytes, 0, bytes.size,
                    BitmapFactory.Options().apply { inSampleSize = sample },
                ) ?: throw PrivateLoadException(PrivateErrorKind.OTHER)
                ImageFetchResult(image = bitmap.asImage(), isSampled = sample > 1, dataSource = DataSource.NETWORK)
            } finally {
                bytes.fill(0) // Drop the encoded copy as soon as it is decoded (or failed).
            }
        }
    }

    class Factory(private val api: PrivateContentApi) : Fetcher.Factory<PrivateImage> {
        override fun create(data: PrivateImage, options: Options, imageLoader: ImageLoader): Fetcher =
            PrivateImageFetcher(data, options, api)
    }

    companion object {
        /** 4096 px ≈ 48 MiB ARGB at 4:3: sharp at full zoom on a Fold inner display, bounded in memory. */
        const val MAX_ORIGINAL_SIDE = 4096
    }
}

/**
 * The Hidden album's own ImageLoader, created for one session and shut down on lock.
 *
 * - **No disk cache** (`diskCache { null }`; Coil would otherwise default to a shared on-disk cache) and
 *   `diskCachePolicy(DISABLED)` as a second barrier.
 * - Small memory cache ([MEMORY_CACHE_BYTES]) with strong references only, cleared on lock.
 * - Service loader off and no network fetcher: the only thing it can load is a [PrivateImage], via the session-bound
 *   [PrivateContentApi].
 */
object PrivateImageLoaderFactory {
    const val MEMORY_CACHE_BYTES = 32L * 1024 * 1024

    fun create(context: Context, api: PrivateContentApi): ImageLoader =
        ImageLoader.Builder(context)
            .serviceLoaderEnabled(false)
            .components {
                add(PrivateImageKeyer())
                add(PrivateImageFetcher.Factory(api))
            }
            .memoryCache {
                MemoryCache.Builder()
                    .maxSizeBytes(MEMORY_CACHE_BYTES)
                    .strongReferencesEnabled(true)
                    .weakReferencesEnabled(false) // nothing survives clear() through a weak reference table
                    .build()
            }
            .diskCache { null }
            .diskCachePolicy(CachePolicy.DISABLED)
            .build()

    /** Clears memory and stops the loader. Safe to call more than once. */
    fun destroy(loader: ImageLoader) {
        loader.memoryCache?.clear()
        loader.shutdown()
    }
}
