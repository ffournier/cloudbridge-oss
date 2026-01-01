// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.photos

import android.content.Context
import androidx.compose.runtime.staticCompositionLocalOf
import app.cloudbridge.android.core.data.photos.MediaRepository
import app.cloudbridge.android.core.data.visibility.PhotoCacheEvictor
import coil3.ImageLoader
import coil3.annotation.ExperimentalCoilApi
import coil3.disk.DiskCache
import coil3.memory.MemoryCache
import coil3.network.CacheStrategy
import coil3.network.NetworkRequest
import coil3.network.NetworkResponse
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.Options
import coil3.request.crossfade
import coil3.serviceLoaderEnabled
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okio.Path.Companion.toOkioPath
import java.io.File

/** Coil loader that fetches thumbnails only through the pinned hub client, with a bounded disk cache. */
object HubImageLoaderFactory {
    const val CACHE_DIR = "thumb_cache"

    fun cacheDir(context: Context): File = File(context.cacheDir, CACHE_DIR)

    @OptIn(ExperimentalCoilApi::class)
    fun create(context: Context, client: OkHttpClient?, diskCacheBytes: Long): ImageLoader =
        ImageLoader.Builder(context)
            // Coil would otherwise auto-register a default OkHttp fetcher (system trust). Only the pinned client
            // may fetch from the network.
            .serviceLoaderEnabled(false)
            .components {
                if (client != null) {
                    add(OkHttpNetworkFetcherFactory(callFactory = { client }, cacheStrategy = { RevalidatingCacheStrategy }))
                }
            }
            .memoryCache { MemoryCache.Builder().maxSizePercent(context, 0.20).build() }
            .diskCache {
                DiskCache.Builder()
                    .directory(cacheDir(context).toOkioPath())
                    .maxSizeBytes(diskCacheBytes)
                    .build()
            }
            .crossfade(true)
            .build()
}

/**
 * The hub sends `Cache-Control: private, no-cache` on thumb, preview and original. Coil's default strategy would
 * serve its disk copy without asking. This one always revalidates with the hub, sending `If-None-Match` or
 * `If-Modified-Since` from the cached entry: a `304` reuses the cached bytes, a `404` fails (and is purged by the
 * interceptor), and nothing is served from disk without the hub's say-so. OkHttp itself has no HTTP cache.
 */
@OptIn(ExperimentalCoilApi::class)
object RevalidatingCacheStrategy : CacheStrategy {
    override suspend fun read(
        cacheResponse: NetworkResponse,
        networkRequest: NetworkRequest,
        options: Options,
    ): CacheStrategy.ReadResult = CacheStrategy.ReadResult(conditionalRequest(cacheResponse, networkRequest))

    override suspend fun write(
        cacheResponse: NetworkResponse?,
        networkRequest: NetworkRequest,
        networkResponse: NetworkResponse,
        options: Options,
    ): CacheStrategy.WriteResult = CacheStrategy.DEFAULT.write(cacheResponse, networkRequest, networkResponse, options)

    fun conditionalRequest(cacheResponse: NetworkResponse, networkRequest: NetworkRequest): NetworkRequest {
        val headers = networkRequest.headers.newBuilder()
        cacheResponse.headers["ETag"]?.let { headers.set("If-None-Match", it) }
        cacheResponse.headers["Last-Modified"]?.let { headers.set("If-Modified-Since", it) }
        headers.set("Cache-Control", "no-cache")
        return networkRequest.copy(headers = headers.build())
    }
}

/** Minimal view of a disk cache, so the eviction rule is testable without Android. */
interface KeyedDiskCache {
    /** Coil's `remove`: false if nothing was removed (absent, or an edit in progress). */
    fun remove(key: String): Boolean
    fun contains(key: String): Boolean
    fun clear()
}

/** Review M2: a key that is still present after `remove` returned false triggers a full clear. */
object DiskEviction {
    /** Returns true if the whole cache had to be cleared. */
    fun evict(cache: KeyedDiskCache, keys: Collection<String>): Boolean {
        val stuck = keys.filter { key -> !cache.remove(key) && cache.contains(key) }
        if (stuck.isEmpty()) return false
        cache.clear()
        return true
    }
}

private class CoilDiskCache(private val cache: DiskCache) : KeyedDiskCache {
    override fun remove(key: String): Boolean = cache.remove(key)
    override fun contains(key: String): Boolean = cache.openSnapshot(key)?.use { true } ?: false
    override fun clear() = cache.clear()
}

/**
 * §5b purge of hub images: Coil memory and disk entries by key (see `HubImageKeys`), preview files and staged
 * originals.
 * - Memory entries are matched on the base key too, so entries stored with extras are also removed.
 * - Disk removals are verified (review M2): an entry that survives `remove` clears the whole disk cache.
 * - Removal is repeated after [retryDelaysMs] to catch an entry whose write was in flight during the purge.
 */
class CoilPhotoCacheEvictor(
    private val loader: () -> ImageLoader?,
    private val media: MediaRepository,
    private val diskCacheDir: File,
    private val scope: CoroutineScope,
    private val retryDelaysMs: List<Long> = listOf(3_000, 30_000),
) : PhotoCacheEvictor {

    override fun removeImageKeys(keys: Set<String>) {
        if (!removeNow(keys)) return
        scope.launch {
            for (d in retryDelaysMs) {
                delay(d)
                removeNow(keys)
            }
        }
    }

    /** False when no loader exists (the whole disk directory was deleted instead). */
    private fun removeNow(keys: Set<String>): Boolean {
        val l = loader()
        if (l == null) {
            diskCacheDir.deleteRecursively()
            return false
        }
        l.memoryCache?.let { cache ->
            cache.keys.filter { it.key in keys }.forEach { cache.remove(it) }
            keys.forEach { cache.remove(MemoryCache.Key(it)) }
        }
        l.diskCache?.let { DiskEviction.evict(CoilDiskCache(it), keys) }
        return true
    }

    override fun removeFiles(ids: Set<String>) = media.purgeFiles(ids)

    override fun clearAllPhotoCaches() {
        val l = loader()
        l?.memoryCache?.clear()
        val disk = l?.diskCache
        if (disk != null) disk.clear() else diskCacheDir.deleteRecursively()
        media.clear()
    }

    override fun clearMemory() {
        loader()?.memoryCache?.clear()
    }
}

/** Provided by the app; null when unpaired. */
val LocalHubImageLoader = staticCompositionLocalOf<ImageLoader?> { null }
