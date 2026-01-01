// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.data.photos

import app.cloudbridge.android.core.data.visibility.PurgedIds
import app.cloudbridge.android.core.network.FetchOutcome
import app.cloudbridge.android.core.network.HubApi
import app.cloudbridge.android.core.network.HubHttpException
import app.cloudbridge.android.core.network.MediaVersion
import app.cloudbridge.android.core.network.VisibilityExpiredException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import okhttp3.Response
import java.io.File
import java.io.IOException

/** Progress of fetching a preview or an original that the hub may first need to get from the Mac. */
sealed interface MediaLoad {
    data object Requesting : MediaLoad
    /** The hub asked the Mac for the file (202) and we are polling the job. */
    data class WaitingForMac(val attempt: Int) : MediaLoad
    data class Downloading(val bytes: Long, val total: Long?) : MediaLoad
    /**
     * [file] is null when only availability was checked (video streaming). [note] tells the user something about what
     * is shared (a fallback version, a JPEG conversion, removed location).
     */
    data class Ready(val file: File?, val note: String? = null) : MediaLoad
    /** 503 `connector_offline`: the hub does not have the file cached and the Mac is offline. */
    data object MacOffline : MediaLoad
    /** 503 `connector_unsupported` (§3a): the Mac connector can't serve this version or the Live Photo video yet. */
    data object Unsupported : MediaLoad
    data class Failed(val message: String) : MediaLoad
}

/** One item of a multi-select Share. */
data class ShareItem(val id: String, val filename: String)

/** Progress of a multi-select Share. */
sealed interface BatchShare {
    data class Progress(val index: Int, val total: Int, val state: MediaLoad) : BatchShare

    /** [files] are ready to hand to the share sheet; [failed] items were left out; [notes] are shown to the user. */
    data class Done(val files: List<File>, val failed: Int, val notes: List<String>) : BatchShare
}

/** What Share sends. */
enum class ShareVariant {
    /** The version on screen: Apple Photos edits included (`original?version=current`). */
    AS_SHOWN,

    /** The unedited original file. */
    ORIGINAL,
}

/**
 * Previews and originals with the 200 / 202 (poll `/jobs/{id}`) / 503 flow of docs/api-reference.md §3. Files are written
 * to the app's private cache only.
 */
class MediaRepository(
    /** The pinned hub API, or null when unpaired. */
    private val apiProvider: () -> HubApi?,
    private val cacheDir: File,
    private val previewCacheLimitBytes: Long = 300L * 1024 * 1024,
    private val maxWaitMs: Long = 180_000,
    /** §5b: while true, no cached preview is handed out and nothing is fetched. */
    private val visibilityBlocked: () -> Boolean = { false },
    /** §5b review M2: ids purged in this session; a write that finishes after the purge is deleted again. */
    private val purgedIds: PurgedIds = PurgedIds(),
    /** "Remove location" for Share; HEIC/HEIF are re-encoded to JPEG on the phone. */
    private val stripper: LocationStripper = LocationStripper(AndroidJpegReencoder()),
) {
    val previewDir: File get() = File(cacheDir, "previews").apply { mkdirs() }
    val shareDir: File get() = File(cacheDir, "shared").apply { mkdirs() }

    fun preview(id: String): Flow<MediaLoad> = flow {
        if (visibilityBlocked()) { emit(MediaLoad.Failed(BLOCKED)); return@flow }
        val target = File(previewDir, safeName(id) + ".jpg")
        if (id in purgedIds) { deletePreview(id); emit(MediaLoad.Failed(GONE)); return@flow }
        if (target.exists() && target.length() > 0) {
            // Final review M4: revalidate the cached preview with the hub before rendering it.
            when (revalidate(id, target)) {
                Revalidation.STILL_VALID, Revalidation.OFFLINE -> {
                    // Offline, the expiry gate above (visibilityBlocked) is what allows the cached copy.
                    target.setLastModified(System.currentTimeMillis())
                    emit(MediaLoad.Ready(target))
                    return@flow
                }
                Revalidation.GONE -> {
                    deletePreview(id)
                    emit(MediaLoad.Failed(GONE))
                    return@flow
                }
                Revalidation.BLOCKED -> {
                    emit(MediaLoad.Failed(BLOCKED))
                    return@flow
                }
                Revalidation.REPLACED -> {
                    emit(MediaLoad.Ready(target))
                    return@flow
                }
            }
        }
        fetchWithJobs({ api -> api.fetchPreview(id) }) { resp -> discardIfPurged(id, writePreview(resp, target)) }
        trimPreviews()
    }.flowOn(Dispatchers.IO)

    private enum class Revalidation { STILL_VALID, REPLACED, GONE, BLOCKED, OFFLINE }

    /**
     * Conditional GET with the stored ETag.
     * - `304` → still valid.
     * - `200` → replaced with the new bytes.
     * - `404` → gone; the interceptor also purges it.
     * - `423` → blocked.
     * - `202`/`503` → the hub still knows the asset (a tombstone would be a 404), so still valid.
     * - Network failure → offline.
     */
    private suspend fun revalidate(id: String, target: File): Revalidation {
        val api = apiProvider() ?: return Revalidation.OFFLINE
        val etag = etagFile(target).takeIf { it.exists() }?.readText()?.trim()?.takeIf { it.isNotEmpty() }
        return try {
            when (val outcome = api.fetchPreview(id, ifNoneMatch = etag ?: "\"none\"")) {
                FetchOutcome.NotModified -> Revalidation.STILL_VALID
                is FetchOutcome.Ready -> {
                    outcome.response.use { discardIfPurged(id, writePreview(it, target)) }
                    Revalidation.REPLACED
                }
                is FetchOutcome.Pending, FetchOutcome.ConnectorOffline, FetchOutcome.ConnectorUnsupported -> Revalidation.STILL_VALID
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: VisibilityExpiredException) {
            Revalidation.BLOCKED
        } catch (e: HubHttpException) {
            if (e.status == 404) Revalidation.GONE else Revalidation.STILL_VALID
        } catch (e: IOException) {
            Revalidation.OFFLINE
        }
    }

    private fun etagFile(preview: File) = File(preview.parentFile, preview.name + ".etag")

    private suspend fun writePreview(resp: Response, target: File): File {
        val file = writeTo(resp, target) { _, _ -> }
        val etag = resp.header("ETag")
        if (etag != null) etagFile(file).writeText(etag) else etagFile(file).delete()
        return file
    }

    private fun deletePreview(id: String) {
        val base = safeName(id) + ".jpg"
        listOf(base, "$base.part", "$base.etag").forEach { File(previewDir, it).delete() }
    }

    /** The download raced a purge: delete what was written and report the item as gone (caught as a 404). */
    internal fun discardIfPurged(id: String, file: File): File {
        if (id in purgedIds) {
            file.delete()
            throw HubHttpException(404, "not_found", GONE, null)
        }
        return file
    }

    /** Downloads the original into the share cache (one file at a time is kept). */
    fun original(id: String, filename: String): Flow<MediaLoad> = share(id, filename, ShareVariant.ORIGINAL, removeLocation = false)

    /**
     * Stages a file for Share in the share cache (one file at a time is kept; deleted when the user returns
     * from the share sheet, on the next launch, and by every purge).
     * - [ShareVariant.AS_SHOWN] asks for `version=current`. A connector too old to render it (`503
     *   connector_unsupported`) falls back to the original, and [MediaLoad.Ready.note] says so.
     * - [removeLocation] strips GPS and place metadata from the staged copy on the phone. If that can't be proven,
     *   the share fails: the file is deleted and never handed out with its location.
     */
    fun share(id: String, filename: String, variant: ShareVariant, removeLocation: Boolean): Flow<MediaLoad> =
        stage(id, filename, variant, removeLocation, clearFirst = true)

    /**
     * Multi-select Share: stages up to [MAX_BATCH] items one after the other with the same options. An item
     * that can't be prepared (or whose location can't be removed) is left out and counted, never sent as is.
     */
    fun shareMany(items: List<ShareItem>, variant: ShareVariant, removeLocation: Boolean): Flow<BatchShare> = flow {
        clearShared()
        if (visibilityBlocked()) { emit(BatchShare.Done(emptyList(), items.size, listOf(BLOCKED))); return@flow }
        val batch = items.distinctBy { it.id }.take(MAX_BATCH)
        val files = mutableListOf<File>()
        val notes = linkedSetOf<String>()
        var failed = items.distinctBy { it.id }.size - batch.size
        batch.forEachIndexed { index, item ->
            var ready: MediaLoad.Ready? = null
            var last: MediaLoad? = null
            stage(item.id, item.filename, variant, removeLocation, clearFirst = false).collect { s ->
                last = s
                if (s is MediaLoad.Ready) ready = s
                emit(BatchShare.Progress(index, batch.size, s))
            }
            val r = ready
            if (r?.file != null) {
                files += r.file
                r.note?.let(notes::add)
            } else {
                failed++
                (last as? MediaLoad.Failed)?.message?.let(notes::add)
            }
        }
        emit(BatchShare.Done(files, failed, notes.toList()))
    }.flowOn(Dispatchers.IO)

    private fun stage(id: String, filename: String, variant: ShareVariant, removeLocation: Boolean, clearFirst: Boolean): Flow<MediaLoad> = flow {
        if (clearFirst) clearShared()
        if (visibilityBlocked()) { emit(MediaLoad.Failed(BLOCKED)); return@flow }
        val base = sanitizeFilename(filename, id)
        var target = File(shareDir, base)
        var n = 1
        while (target.exists()) target = File(shareDir, "${n++}_$base")
        val notes = mutableListOf<String>()
        var staged: File? = null
        val write: suspend FlowCollector<MediaLoad>.(Response) -> File? = { resp ->
            discardIfPurged(id, writeTo(resp, target) { bytes, total -> emit(MediaLoad.Downloading(bytes, total)) })
                .also { staged = it }
        }
        var end = if (variant == ShareVariant.AS_SHOWN) {
            fetchWithJobs({ api -> api.fetchOriginalVersion(id, MediaVersion.CURRENT) }, emitReady = false, onReady = write)
        } else {
            fetchWithJobs({ api -> api.fetchOriginal(id) }, emitReady = false, onReady = write)
        }
        if (end == FetchEnd.UNSUPPORTED) {
            notes += FALLBACK_NOTE
            end = fetchWithJobs({ api -> api.fetchOriginal(id) }, emitReady = false, onReady = write)
        }
        val file = staged
        if (end != FetchEnd.READY || file == null) {
            if (end == FetchEnd.UNSUPPORTED) emit(MediaLoad.Unsupported)
            return@flow
        }
        if (!removeLocation) {
            emit(MediaLoad.Ready(file, notes.joinToString(" ").ifEmpty { null }))
            return@flow
        }
        try {
            val stripped = stripper.strip(file)
            discardIfPurged(id, stripped.file)
            notes += if (stripped.convertedToJpeg) "Location removed; shared as JPEG." else "Location removed."
            emit(MediaLoad.Ready(stripped.file, notes.joinToString(" ")))
        } catch (e: LocationStripException) {
            deleteStaged(file)
            emit(MediaLoad.Failed("Location couldn't be removed from this file, so it wasn't shared. ${e.message ?: ""}".trim()))
        } catch (e: HubHttpException) {
            deleteStaged(file)
            emit(MediaLoad.Failed(GONE))
        }
    }.flowOn(Dispatchers.IO)

    /** Checks that the original is streamable now (Range probe) so playback does not hit a 202 mid-stream. */
    fun originalAvailability(id: String): Flow<MediaLoad> = flow {
        if (visibilityBlocked()) { emit(MediaLoad.Failed(BLOCKED)); return@flow }
        fetchWithJobs({ api -> api.fetchOriginal(id, rangeHeader = "bytes=0-0") }) { resp ->
            resp.close()
            null
        }
    }.flowOn(Dispatchers.IO)

    /**
     * Live Photo video (§3a): Range probe of `/live`, so the hub has it cached (or fetches it from the Mac first)
     * before Media3 streams it. `404 not_live` means the asset has no paired video; it is not a revocation.
     */
    fun liveAvailability(id: String): Flow<MediaLoad> = flow {
        if (visibilityBlocked()) { emit(MediaLoad.Failed(BLOCKED)); return@flow }
        val end = fetchWithJobs({ api -> api.fetchLive(id, rangeHeader = "bytes=0-0") }, notFound = NOT_LIVE) { resp ->
            resp.close()
            null
        }
        if (end == FetchEnd.UNSUPPORTED) emit(MediaLoad.Unsupported)
    }.flowOn(Dispatchers.IO)

    private enum class FetchEnd { READY, UNSUPPORTED, OTHER }

    /**
     * The 200 / 202 / 503 flow. A Photos job is polled (`/jobs/{id}`); a §3a connector task is waited for by retrying
     * the same request after `retry_after_s`. `connector_unsupported` is returned to the caller (not emitted), which
     * may fall back.
     */
    private suspend fun FlowCollector<MediaLoad>.fetchWithJobs(
        request: suspend (HubApi) -> FetchOutcome,
        emitReady: Boolean = true,
        notFound: String = GONE,
        onReady: suspend FlowCollector<MediaLoad>.(Response) -> File?,
    ): FetchEnd {
        val api = apiProvider() ?: run { emit(MediaLoad.Failed("Not paired")); return FetchEnd.OTHER }
        emit(MediaLoad.Requesting)
        val started = System.currentTimeMillis()
        var attempt = 0
        try {
            while (true) {
                when (val outcome = request(api)) {
                    is FetchOutcome.Ready -> {
                        val file = outcome.response.use { onReady(it) }
                        if (emitReady) emit(MediaLoad.Ready(file))
                        return FetchEnd.READY
                    }
                    is FetchOutcome.ConnectorOffline -> {
                        emit(MediaLoad.MacOffline)
                        return FetchEnd.OTHER
                    }
                    is FetchOutcome.ConnectorUnsupported -> return FetchEnd.UNSUPPORTED
                    is FetchOutcome.NotModified -> {
                        emit(MediaLoad.Failed("Unexpected response from the hub")) // never asked conditionally here
                        return FetchEnd.OTHER
                    }
                    is FetchOutcome.Pending -> {
                        attempt++
                        emit(MediaLoad.WaitingForMac(attempt))
                        if (outcome.isTask) {
                            delay(outcome.retryAfterSeconds * 1000L)
                        } else if (!awaitJob(api, outcome, started)) {
                            emit(MediaLoad.Failed("The Mac could not provide this file in time"))
                            return FetchEnd.OTHER
                        }
                    }
                }
                if (System.currentTimeMillis() - started > maxWaitMs) {
                    emit(MediaLoad.Failed("Timed out waiting for the Mac"))
                    return FetchEnd.OTHER
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: VisibilityExpiredException) {
            emit(MediaLoad.Failed(BLOCKED))
        } catch (e: HubHttpException) {
            emit(MediaLoad.Failed(if (e.status == 404) notFound else e.message))
        } catch (e: IOException) {
            emit(MediaLoad.Failed("Hub unreachable: ${e.message ?: "network error"}"))
        } catch (e: kotlinx.serialization.SerializationException) {
            emit(MediaLoad.Failed("Unexpected response from the hub"))
        }
        return FetchEnd.OTHER
    }

    /** Polls the job until it is done; returns false on failure or timeout. */
    private suspend fun awaitJob(api: HubApi, pending: FetchOutcome.Pending, started: Long): Boolean {
        var waitS = pending.retryAfterSeconds
        while (System.currentTimeMillis() - started < maxWaitMs) {
            delay(waitS * 1000L)
            val job = api.job(pending.jobId)
            when (job.state) {
                "done" -> return true
                "failed" -> return false
                else -> waitS = (waitS + 1).coerceAtMost(5)
            }
        }
        return false
    }

    private suspend fun writeTo(resp: Response, target: File, progress: suspend (Long, Long?) -> Unit): File {
        val body = resp.body ?: throw IOException("Empty body")
        val total = body.contentLength().takeIf { it > 0 }
        val tmp = File(target.parentFile, target.name + ".part")
        var written = 0L
        var lastReport = 0L
        body.byteStream().use { input ->
            tmp.outputStream().use { out ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    written += n
                    if (written - lastReport > 512 * 1024) {
                        lastReport = written
                        progress(written, total)
                    }
                }
            }
        }
        if (!tmp.renameTo(target)) {
            tmp.delete()
            throw IOException("Could not store file")
        }
        return target
    }

    private fun trimPreviews() {
        val files = previewDir.listFiles()?.sortedBy { it.lastModified() } ?: return
        var total = files.sumOf { it.length() }
        for (f in files) {
            if (total <= previewCacheLimitBytes) break
            total -= f.length()
            f.delete()
        }
    }

    fun cacheBytes(): Long = listOf(previewDir, shareDir).sumOf { dir -> dir.walkTopDown().filter { it.isFile }.sumOf { it.length() } }

    /** One staged file and every temporary it may have left (download, strip, JPEG conversion). */
    private fun deleteStaged(file: File) {
        val dir = file.parentFile ?: return
        val jpg = file.nameWithoutExtension + ".jpg"
        listOf(file.name, "${file.name}.part", "${file.name}.strip", jpg, "$jpg.part").forEach { File(dir, it).delete() }
    }

    /** Deletes any original staged for sharing. */
    fun clearShared() {
        shareDir.listFiles()?.forEach { it.delete() }
    }

    fun clear() {
        previewDir.deleteRecursively()
        shareDir.deleteRecursively()
    }

    /** §5b purge: the cached preview of each id, and any staged original (its name is not tied to the id). */
    fun purgeFiles(ids: Set<String>) {
        // Final review L4: the preview, its partial download (`*.part`) and its ETag sidecar; staged originals and
        // their partial downloads.
        ids.forEach(::deletePreview)
        clearShared()
    }

    companion object {
        const val BLOCKED = "Visibility can't be verified — reconnect your Mac."
        const val GONE = "This item is no longer in the library"
        const val NOT_LIVE = "This photo has no Live Photo video"

        /** Most items one multi-select Share prepares. */
        const val MAX_BATCH = 50
        const val FALLBACK_NOTE = "Your Mac can't send the edited version yet, so the original was shared."

        private val UNSAFE = Regex("[^A-Za-z0-9._-]")

        fun safeName(id: String): String = id.replace(UNSAFE, "_").take(80)

        fun sanitizeFilename(name: String, fallbackId: String): String {
            val base = name.substringAfterLast('/').substringAfterLast('\\').replace(UNSAFE, "_").trim('.', '_')
            return base.ifEmpty { safeName(fallbackId) }.take(120)
        }
    }
}
