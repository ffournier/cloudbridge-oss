// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.sync

import app.cloudbridge.android.core.data.db.UploadDao
import app.cloudbridge.android.core.data.db.UploadEntity
import app.cloudbridge.android.core.data.db.UploadState
import app.cloudbridge.android.core.network.ChunkResult
import app.cloudbridge.android.core.network.HubApi
import app.cloudbridge.android.core.network.HubApiClient
import app.cloudbridge.android.core.network.findTlsFailure
import app.cloudbridge.android.core.network.HubHttpException
import app.cloudbridge.android.core.network.model.UploadCreateRequest
import app.cloudbridge.android.core.network.model.UploadRecord
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.time.Instant

/** Read-only access to a phone media item. Implementations must never write to or delete the source. */
interface MediaSource {
    fun open(contentUri: String): InputStream
    fun size(contentUri: String): Long?
}

/** Persistence boundary of the engine (Room in production, in-memory in tests). */
interface UploadQueueStore {
    suspend fun update(item: UploadEntity)
    /** Claimable rows only (never rows already `uploading`). */
    suspend fun readyBatch(now: Long, limit: Int): List<UploadEntity>
    suspend fun awaitingHub(): List<UploadEntity>
    /** Atomically moves the row to `uploading`; true only for the caller that won. */
    suspend fun claim(id: Long, now: Long): Boolean
}

class RoomUploadQueueStore(private val dao: UploadDao) : UploadQueueStore {
    override suspend fun update(item: UploadEntity) = dao.update(item)
    override suspend fun readyBatch(now: Long, limit: Int) = dao.readyBatch(now, limit)
    override suspend fun awaitingHub() = dao.awaitingHub()
    override suspend fun claim(id: Long, now: Long) = dao.claim(id, now) == 1
}

/**
 * One backup run at a time per process: periodic, content-trigger and "back up now" work all funnel through this
 * lock, and the per-row [UploadQueueStore.claim] protects against anything that still overlaps.
 */
object BackupRunLock {
    val mutex = kotlinx.coroutines.sync.Mutex()
}

data class UploadProgress(val itemIndex: Int, val itemCount: Int, val bytesSent: Long, val bytesTotal: Long)

/** Outcome of one engine run. */
data class RunSummary(
    val attempted: Int,
    val completed: Int,
    val failed: Int,
    val stoppedEarly: Boolean,
    val unauthorized: Boolean,
    /** When the run stopped on a transient error: that item's next attempt (its backoff), else null. */
    val retryAtMs: Long? = null,
)

object Hashing {
    fun sha256Hex(input: InputStream): Pair<String, Long> {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(256 * 1024)
        var total = 0L
        input.use {
            while (true) {
                val n = it.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
                total += n
            }
        }
        return md.digest().joinToString("") { b -> "%02x".format(b) } to total
    }
}

/**
 * Resumable, idempotent upload state machine (docs/api-reference.md §4).
 *
 * discovered/queued -> uploading -> (hub) uploaded -> integrity_verified -> import_queued -> importing -> imported
 * -> asset_confirmed. Transient errors go to `retrying` with exponential backoff; permanent ones to `failed`.
 * `POST /uploads` is idempotent on sha256, so every attempt starts with it and resumes from the hub's
 * `received_bytes`. A `409` on a chunk moves the offset to the hub's value.
 */
class UploadEngine(
    private val api: () -> HubApi?,
    private val store: UploadQueueStore,
    private val media: MediaSource,
    private val clock: () -> Long = System::currentTimeMillis,
    private val backoff: Backoff = Backoff(),
    private val chunkSize: Int = HubApiClient.MAX_CHUNK_BYTES,
    private val maxChunkRetries: Int = 3,
    private val maxAttempts: Int = 10,
    private val chunkRetryDelayMs: Long = 1_000,
) {
    init {
        require(chunkSize in 1..HubApiClient.MAX_CHUNK_BYTES)
    }

    class UnauthorizedException : Exception("The hub no longer accepts this device's token")

    companion object {
        const val SHA_MISMATCH = "sha256_mismatch"
        /** A row `uploading` for longer than this without progress belongs to a dead run. */
        const val STALE_UPLOADING_MS = 15 * 60_000L
    }

    suspend fun runQueue(
        isStopped: () -> Boolean = { false },
        onProgress: suspend (UploadProgress) -> Unit = {},
    ): RunSummary {
        var attempted = 0
        var completed = 0
        var failed = 0
        val seen = HashSet<Long>()
        while (!isStopped()) {
            val batch = store.readyBatch(clock(), 25).filter { seen.add(it.id) }
            if (batch.isEmpty()) break
            for ((i, item) in batch.withIndex()) {
                if (isStopped()) return RunSummary(attempted, completed, failed, true, false)
                val result = try {
                    process(item) { sent, total -> onProgress(UploadProgress(i, batch.size, sent, total)) }
                } catch (e: UnauthorizedException) {
                    return RunSummary(attempted + 1, completed, failed + 1, true, true)
                } ?: continue // another run claimed it
                attempted++
                when {
                    result.state == UploadState.FAILED -> failed++
                    result.state == UploadState.RETRYING -> {
                        // Network trouble usually affects every item: stop and let WorkManager retry later.
                        return RunSummary(attempted, completed, failed, true, false, retryAtMs = result.nextAttemptAtMs)
                    }
                    else -> completed++
                }
            }
        }
        return RunSummary(attempted, completed, failed, isStopped(), false)
    }

    /**
     * Uploads one item as far as it can go and returns its new row, or null if the row could not be claimed
     * (another run owns it or it is no longer pending).
     */
    suspend fun process(
        item: UploadEntity,
        onBytes: suspend (Long, Long) -> Unit = { _, _ -> },
    ): UploadEntity? {
        val hub = api() ?: return item
        if (!store.claim(item.id, clock())) return null
        var current = save(item.copy(state = UploadState.UPLOADING, error = null))
        try {
            // 1. Hash by streaming (also detects files that changed since discovery).
            val actualSize = media.size(current.contentUri)
            if (current.sha256 == null || (actualSize != null && actualSize != current.sizeBytes)) {
                val (hex, size) = Hashing.sha256Hex(media.open(current.contentUri))
                current = save(current.copy(sha256 = hex, sizeBytes = size, uploadId = null, receivedBytes = 0))
            }

            // 2. Idempotent create; tells us where to resume.
            val created = hub.createUpload(
                UploadCreateRequest(
                    sha256 = current.sha256!!,
                    size = current.sizeBytes,
                    filename = current.displayName,
                    mime = current.mime,
                    capturedAt = Instant.ofEpochMilli(current.capturedAtMs).toString(),
                    mediaType = current.mediaType,
                    deviceMediaId = current.mediaStoreId.toString(),
                ),
            )
            current = save(current.copy(uploadId = created.uploadId, receivedBytes = created.receivedBytes))
            if (created.state != "uploading") return save(applyHubRecord(current, created))

            // 3. Chunks.
            val uploadId = created.uploadId
            val received = sendChunks(hub, current, uploadId, created.receivedBytes) { sent ->
                current = save(current.copy(receivedBytes = sent))
                onBytes(sent, current.sizeBytes)
            }
            current = current.copy(receivedBytes = received)

            // 4. Complete: the hub hashes the whole file.
            val record = hub.completeUpload(uploadId)
            val next = applyHubRecord(current, record)
            if (next.state == UploadState.QUEUED) return save(retry(next, "Hub has not received the whole file", null))
            if (next.state == UploadState.FAILED && next.error == SHA_MISMATCH && current.shaRetries < 1) {
                // The file may have changed while it was read: forget the hash and try once more from scratch.
                return save(
                    next.copy(
                        state = UploadState.QUEUED, sha256 = null, uploadId = null, receivedBytes = 0,
                        shaRetries = current.shaRetries + 1, error = "Re-checking after an integrity mismatch",
                        nextAttemptAtMs = clock(),
                    ),
                )
            }
            return save(next.copy(attempts = 0))
        } catch (e: CancellationException) {
            save(current.copy(state = UploadState.QUEUED))
            throw e
        } catch (e: HubHttpException) {
            if (e.status == 401 || e.status == 403) {
                save(current.copy(state = UploadState.FAILED, error = "Device not authorized. Pair again."))
                throw UnauthorizedException()
            }
            return save(failureFor(current, e))
        } catch (e: IOException) {
            val reason = "Network: ${e.message ?: e.javaClass.simpleName}"
            // Hub unreachable (connect/DNS/timeout/socket): not the item's fault, so it never counts toward
            // maxAttempts. A long outage can't turn queued items FAILED; the run-level backoff spaces the retries.
            return save(if (isConnectivity(e)) waitForHub(current, reason) else retry(current, reason, null))
        } catch (e: kotlinx.serialization.SerializationException) {
            return save(retry(current, "Unexpected hub response", null))
        } catch (e: SecurityException) {
            return save(current.copy(state = UploadState.FAILED, error = "No permission to read this item"))
        }
    }

    private suspend fun sendChunks(
        hub: HubApi,
        item: UploadEntity,
        uploadId: String,
        startOffset: Long,
        onAdvance: suspend (Long) -> Unit,
    ): Long {
        val total = item.sizeBytes
        var offset = startOffset
        var conflictsWithoutProgress = 0
        val buffer = ByteArray(chunkSize)
        var stream: InputStream? = null
        var streamPos = -1L
        try {
            while (offset < total) {
                if (stream == null || streamPos != offset) {
                    stream?.close()
                    stream = media.open(item.contentUri).also { skipFully(it, offset) }
                    streamPos = offset
                }
                val len = readFully(stream, buffer, minOf(chunkSize.toLong(), total - offset).toInt())
                if (len <= 0) throw IOException("File ended early at $offset of $total")
                streamPos += len
                when (val result = putWithRetry(hub, uploadId, offset, buffer, len)) {
                    is ChunkResult.Accepted -> {
                        conflictsWithoutProgress = 0
                        offset = result.receivedBytes
                    }
                    is ChunkResult.OffsetConflict -> {
                        if (++conflictsWithoutProgress > 5) throw IOException("Hub keeps rejecting the offset")
                        offset = result.receivedBytes
                    }
                }
                if (offset > total) throw HubHttpException(409, "conflict", "Hub reports more bytes than the file has", null)
                onAdvance(offset)
            }
        } finally {
            stream?.close()
        }
        return offset
    }

    private suspend fun putWithRetry(hub: HubApi, uploadId: String, offset: Long, buf: ByteArray, len: Int): ChunkResult {
        var attempt = 0
        while (true) {
            try {
                return hub.putChunk(uploadId, offset, buf, len)
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                if (++attempt > maxChunkRetries) throw e
            } catch (e: HubHttpException) {
                if (!e.isRetryable || ++attempt > maxChunkRetries) throw e
            }
            delay(chunkRetryDelayMs * attempt)
        }
    }

    /** Polls the hub for items between `uploaded` and `imported` until `asset_confirmed`. */
    suspend fun pollHub(): Int {
        val hub = api() ?: return 0
        var changed = 0
        for (item in store.awaitingHub()) {
            val id = item.uploadId ?: continue
            try {
                val record = hub.upload(id)
                val next = applyHubRecord(item, record)
                if (next != item) {
                    save(next)
                    changed++
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: HubHttpException) {
                if (e.status == 401 || e.status == 403) throw UnauthorizedException()
                if (e.status == 404) {
                    // The hub lost the record: start over, but count it so a hub that keeps forgetting cannot loop.
                    val attempts = item.attempts + 1
                    save(
                        if (attempts >= maxAttempts) {
                            item.copy(state = UploadState.FAILED, attempts = attempts, error = "The hub keeps losing this upload")
                        } else {
                            item.copy(
                                state = UploadState.QUEUED, uploadId = null, receivedBytes = 0, attempts = attempts,
                                error = null, nextAttemptAtMs = clock() + backoff.delayMs(attempts),
                            )
                        },
                    )
                    changed++
                }
            } catch (_: IOException) {
                return changed
            }
        }
        return changed
    }

    fun applyHubRecord(item: UploadEntity, record: UploadRecord): UploadEntity {
        val now = clock()
        val state = when (record.state) {
            "uploading" -> UploadState.QUEUED // incomplete on the hub: resume next run
            "failed" -> UploadState.FAILED
            else -> UploadState.fromWire(record.state)?.takeUnless { it.isPendingLocal } ?: UploadState.UPLOADED
        }
        return item.copy(
            uploadId = record.uploadId,
            receivedBytes = record.receivedBytes,
            state = state,
            error = if (state == UploadState.FAILED) record.error ?: "Hub reported failure" else null,
            photosAssetId = record.photosAssetId ?: item.photosAssetId,
            confirmedAtMs = if (state == UploadState.ASSET_CONFIRMED) item.confirmedAtMs ?: now else item.confirmedAtMs,
            nextAttemptAtMs = if (state == UploadState.QUEUED) now else item.nextAttemptAtMs,
        )
    }

    private fun failureFor(item: UploadEntity, e: HubHttpException): UploadEntity = when {
        e.status == 413 -> item.copy(state = UploadState.FAILED, error = "Larger than the hub's maximum upload size")
        e.status == 507 -> retry(item, "Hub backup queue is full", e.retryAfterSeconds?.times(1000) ?: 30 * 60_000L)
        e.isRetryable -> retry(item, e.message, e.retryAfterSeconds?.times(1000))
        else -> item.copy(state = UploadState.FAILED, error = "${e.code}: ${e.message}")
    }

    private fun isConnectivity(e: IOException): Boolean = isHubConnectivityFailure(e)

    /** Retry later without consuming an attempt (the backoff stays at its current step). */
    private fun waitForHub(item: UploadEntity, reason: String): UploadEntity = item.copy(
        state = UploadState.RETRYING,
        error = reason,
        nextAttemptAtMs = clock() + backoff.delayMs(item.attempts.coerceAtLeast(1)),
    )

    private fun retry(item: UploadEntity, reason: String, retryAfterMs: Long?): UploadEntity {
        val attempts = item.attempts + 1
        if (attempts >= maxAttempts) return item.copy(state = UploadState.FAILED, attempts = attempts, error = reason)
        return item.copy(
            state = UploadState.RETRYING,
            attempts = attempts,
            error = reason,
            nextAttemptAtMs = clock() + backoff.delayMs(attempts, retryAfterMs),
        )
    }

    private suspend fun save(item: UploadEntity): UploadEntity {
        val updated = item.copy(updatedAtMs = clock())
        store.update(updated)
        return updated
    }

    private fun skipFully(input: InputStream, count: Long) {
        var remaining = count
        while (remaining > 0) {
            val skipped = input.skip(remaining)
            if (skipped <= 0) {
                if (input.read() < 0) throw IOException("Cannot seek to $count")
                remaining--
            } else {
                remaining -= skipped
            }
        }
    }

    private fun readFully(input: InputStream, buf: ByteArray, want: Int): Int {
        var read = 0
        while (read < want) {
            val n = input.read(buf, read, want - read)
            if (n < 0) break
            read += n
        }
        return read
    }
}

/**
 * Connectivity failures only ("wait for the hub" without consuming an attempt). A local read error (file truncated,
 * permission) is an ordinary counted retry, and so is a TLS or pin failure, even when OkHttp reports it as a refused
 * fallback address (findTlsFailure): it must end in FAILED, never wait for the hub forever.
 */
internal fun isHubConnectivityFailure(e: IOException): Boolean = e.findTlsFailure() == null && (
    e is java.net.ConnectException || e is java.net.SocketTimeoutException || e is java.net.UnknownHostException ||
        e is java.net.NoRouteToHostException || e is java.net.SocketException || e is java.io.InterruptedIOException
    )
