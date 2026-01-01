// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.privategallery

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import kotlinx.coroutines.runBlocking
import java.io.IOException

/**
 * Sequential reader over a private original, one hub range (≤ 4 MiB) at a time, entirely in memory. Only the current
 * chunk is held; nothing is cached, written or reused after [close]. Pure Kotlin: the Media3 wrapper below is thin.
 */
class PrivateRangeReader(
    private val fetch: (start: Long, maxLength: Int) -> PrivateRange,
    private val chunkBytes: Int = PrivateHubClient.CHUNK_BYTES,
) {
    private var chunk: ByteArray? = null
    private var chunkStart = 0L
    private var position = 0L
    private var end = 0L
    var total: Long = -1
        private set

    /** Positions at [start]; returns the number of readable bytes (to [length] if given, else to the end). */
    fun open(start: Long, length: Long?): Long {
        close()
        position = start
        val first = load(start)
        val available = (total - start).coerceAtLeast(0)
        end = start + (length?.coerceAtMost(available) ?: available)
        if (first == null) end = start
        return end - start
    }

    /** Copies up to [length] bytes; returns -1 at the end. */
    fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (position >= end) return -1
        var data = chunk
        if (data == null || position < chunkStart || position >= chunkStart + data.size) {
            data = load(position) ?: return -1
        }
        val inChunk = (position - chunkStart).toInt()
        val n = minOf(length.toLong(), (data.size - inChunk).toLong(), end - position).toInt()
        System.arraycopy(data, inChunk, buffer, offset, n)
        position += n
        return n
    }

    fun close() {
        chunk?.fill(0)
        chunk = null
    }

    private fun load(at: Long): ByteArray? {
        if (total in 0..at) return null
        chunk?.fill(0)
        val r = fetch(at, chunkBytes)
        if (total >= 0 && r.total != total) throw IOException("Private original changed while playing")
        total = r.total
        if (r.bytes.isEmpty()) {
            chunk = null
            return null
        }
        chunk = r.bytes
        chunkStart = r.start
        return r.bytes
    }
}

/**
 * Media3 [DataSource] for one private video: ranges come from [PrivateContentApi.originalRange] through the pinned
 * client with the session header. No CacheDataSource, no SimpleCache, no download service: playback holds at most one
 * chunk plus ExoPlayer's in-memory buffer. A denial (401/423/503) surfaces as an IOException and has already locked
 * the gallery through the content client.
 */
@OptIn(UnstableApi::class)
class PrivateVideoDataSource(
    private val content: PrivateContentApi,
    private val id: String,
    private val onTraffic: () -> Unit,
) : BaseDataSource(/* isNetwork = */ true) {
    private val reader = PrivateRangeReader({ start, max ->
        onTraffic()
        try {
            runBlocking { content.originalRange(id, start, max) }
        } catch (e: IOException) {
            throw e
        } catch (e: Exception) {
            throw IOException("Private video unavailable", e)
        }
    })
    private var uri: Uri? = null
    private var opened = false

    override fun open(dataSpec: DataSpec): Long {
        uri = dataSpec.uri
        transferInitializing(dataSpec)
        val length = if (dataSpec.length == C.LENGTH_UNSET.toLong()) null else dataSpec.length
        val n = reader.open(dataSpec.position, length)
        opened = true
        transferStarted(dataSpec)
        return n
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val n = reader.read(buffer, offset, length)
        if (n < 0) return C.RESULT_END_OF_INPUT
        bytesTransferred(n)
        return n
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        reader.close()
        uri = null
        if (opened) {
            opened = false
            transferEnded()
        }
    }

    class Factory(
        private val content: PrivateContentApi,
        private val id: String,
        private val onTraffic: () -> Unit,
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource = PrivateVideoDataSource(content, id, onTraffic)
    }
}

/** Fallback display aspect when the decoder reports nothing usable. */
const val DEFAULT_VIDEO_ASPECT = 16f / 9f

/** A finite display aspect in [0.1, 10]; non-finite or non-positive input gives [DEFAULT_VIDEO_ASPECT]. */
fun privateVideoAspect(aspect: Float): Float =
    if (aspect.isFinite() && aspect > 0f) aspect.coerceIn(0.1f, 10f) else DEFAULT_VIDEO_ASPECT

/**
 * Display aspect of a decoded video size. Non-positive dimensions, or a non-finite / non-positive pixel aspect
 * ratio, give [DEFAULT_VIDEO_ASPECT] (Compose's aspectRatio() throws on non-positive or non-finite values).
 */
fun privateVideoAspect(width: Int, height: Int, pixelWidthHeightRatio: Float): Float {
    if (width <= 0 || height <= 0) return DEFAULT_VIDEO_ASPECT
    val par = if (pixelWidthHeightRatio.isFinite() && pixelWidthHeightRatio > 0f) pixelWidthHeightRatio else 1f
    return privateVideoAspect(width * par / height)
}

/** Builds a player for one private video: no cache, no media session (so no notification), no audio focus kept. */
@OptIn(UnstableApi::class)
object PrivatePlayerFactory {
    /** An opaque, id-free URI: the data source knows which asset it serves. */
    private const val URI = "cloudbridge-private://video"

    fun create(context: Context, content: PrivateContentApi, id: String, onTraffic: () -> Unit): ExoPlayer {
        PrivateIds.require(id)
        val player = ExoPlayer.Builder(context)
            .setMediaSourceFactory(ProgressiveMediaSource.Factory(PrivateVideoDataSource.Factory(content, id, onTraffic)))
            .build()
        player.setMediaItem(MediaItem.fromUri(URI))
        player.prepare()
        return player
    }

    fun isDenial(error: PlaybackException): Boolean = generateSequence(error as Throwable) { it.cause }
        .any { it is PrivateDeniedException }
}
