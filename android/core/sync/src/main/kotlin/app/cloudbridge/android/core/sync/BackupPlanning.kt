// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.sync

import app.cloudbridge.android.core.data.db.UploadDao
import app.cloudbridge.android.core.data.db.UploadEntity
import app.cloudbridge.android.core.data.db.UploadFingerprint
import app.cloudbridge.android.core.data.db.UploadState
import app.cloudbridge.android.core.data.settings.BackupPreferences
import app.cloudbridge.android.core.data.settings.BackupSources

/** Queue writes used by discovery (Room in production, in memory in tests). */
interface DiscoveryStore {
    suspend fun pendingFingerprints(): List<UploadFingerprint>
    suspend fun markChanged(id: Long, modifiedAt: Long, generation: Long?, size: Long, now: Long): Int
    /** Unique per content URI: returns `-1` for rows that already exist, whatever their state. */
    suspend fun insertIgnore(items: List<UploadEntity>): List<Long>
}

class RoomDiscoveryStore(private val dao: UploadDao) : DiscoveryStore {
    override suspend fun pendingFingerprints() = dao.pendingFingerprints()
    override suspend fun markChanged(id: Long, modifiedAt: Long, generation: Long?, size: Long, now: Long) =
        dao.markChanged(id, modifiedAt, generation, size, now)
    override suspend fun insertIgnore(items: List<UploadEntity>) = dao.insertIgnore(items)
}

/**
 * Adds eligible MediaStore items to the queue (pure over [DiscoveryStore], unit tested).
 *
 * Dedup: the queue is unique per content URI, so widening the scope (e.g. "Everything" after "Only new") only adds
 * items that were never queued; rows already uploaded or confirmed are never reset. The hub additionally
 * deduplicates by SHA-256 (`POST /uploads` is idempotent), so an identical file is never sent twice. Local media is
 * only read, never modified or deleted.
 */
object Discovery {
    const val INSERT_CHUNK = 500

    suspend fun enqueue(items: List<DeviceMedia>, prefs: BackupPreferences, store: DiscoveryStore, nowMs: Long): Int {
        if (!prefs.enabled) return 0
        val candidates = DiscoveryPolicy.select(items, prefs)
        if (candidates.isEmpty()) return 0
        val known = store.pendingFingerprints().associateBy { it.contentUri }
        for (c in candidates) {
            val k = known[c.contentUri] ?: continue
            if (DiscoveryPolicy.changed(k, c)) store.markChanged(k.id, c.modifiedAtMs, c.generation, c.sizeBytes, nowMs)
        }
        var added = 0
        for (chunk in candidates.chunked(INSERT_CHUNK)) {
            val rows = chunk.map {
                UploadEntity(
                    contentUri = it.contentUri,
                    mediaStoreId = it.mediaStoreId,
                    displayName = it.displayName,
                    mime = it.mime,
                    mediaType = if (it.isVideo) "video" else "image",
                    sizeBytes = it.sizeBytes,
                    capturedAtMs = it.capturedAtMs,
                    relativePath = it.relativePath.orEmpty(),
                    state = UploadState.QUEUED,
                    createdAtMs = nowMs,
                    updatedAtMs = nowMs,
                    modifiedAtMs = it.modifiedAtMs,
                    generation = it.generation,
                )
            }
            added += store.insertIgnore(rows).count { it != -1L }
        }
        return added
    }
}

/** What is on the phone for the selected sources (the "Everything" line of the choice dialog). */
data class MediaInventory(val photos: Long, val videos: Long, val bytes: Long) {
    companion object {
        /** Items in [sources] added on or after [sinceMs]; videos only when the sources include them. */
        fun of(items: List<DeviceMedia>, sources: BackupSources, sinceMs: Long = 0): MediaInventory {
            var photos = 0L
            var videos = 0L
            var bytes = 0L
            for (m in items) {
                if (m.dateAddedMs < sinceMs || !FolderFilter.includes(m.relativePath, m.isVideo, sources)) continue
                if (m.isVideo) videos++ else photos++
                bytes += m.sizeBytes.coerceAtLeast(0)
            }
            return MediaInventory(photos, videos, bytes)
        }
    }
}

/** What to schedule after a backup run (pure, unit tested). */
sealed interface NextRun {
    data object None : NextRun
    /** Work is left and nothing stands in the way: continue as soon as the constraints allow. */
    data object Soon : NextRun
    data class After(val delayMs: Long) : NextRun
}

object BackupContinuation {
    /** Never retry a failing network faster than this, so a hub outage can't burn through every item's attempts. */
    const val MIN_NETWORK_RETRY_MS = 30_000L

    /** Cap of the run-level backoff after consecutive failed runs (outage, unexpected exception). */
    const val MAX_FAILURE_BACKOFF_MS = 15 * 60_000L

    /** Run-level backoff after [consecutiveFailures] failed runs in a row (1 = this run failed): 30 s doubling, 15 min cap. */
    fun failureBackoffMs(consecutiveFailures: Int): Long {
        if (consecutiveFailures <= 0) return 0
        val shift = (consecutiveFailures - 1).coerceAtMost(20)
        return (MIN_NETWORK_RETRY_MS shl shift).coerceAtMost(MAX_FAILURE_BACKOFF_MS)
    }

    /**
     * Consecutive failed runs including this one. A run "failed" when it threw unexpectedly ([crashed]) or the engine
     * stopped on a transient network/hub error; a system stop or a revoked token is not a failure; anything else
     * resets the count.
     */
    fun failuresAfter(previous: Int, crashed: Boolean, stoppedBySystem: Boolean, summary: RunSummary?): Int {
        val transient = summary != null && summary.stoppedEarly && !summary.unauthorized && !stoppedBySystem
        return if (crashed || transient) previous.coerceAtLeast(0) + 1 else 0
    }

    /**
     * @param stoppedBySystem WorkManager stopped the worker (constraint lost, 10-minute limit, quota).
     * @param summary the engine's run summary, null if the run didn't reach the upload phase.
     * @param crashed the run ended with an unexpected exception (its state is unknown).
     * @param consecutiveFailures from [failuresAfter].
     * @param readyNow claimable rows whose next attempt is due now remain.
     * @param earliestPendingAtMs earliest `next_attempt_at_ms` among claimable rows, null if none.
     */
    fun decide(
        enabled: Boolean,
        paired: Boolean,
        stoppedBySystem: Boolean,
        summary: RunSummary?,
        readyNow: Boolean,
        earliestPendingAtMs: Long?,
        nowMs: Long,
        crashed: Boolean = false,
        consecutiveFailures: Int = 0,
    ): NextRun {
        if (!enabled || !paired || summary?.unauthorized == true) return NextRun.None
        // An unexpected exception: retry with a growing delay, never a tight loop.
        if (crashed) return NextRun.After(failureBackoffMs(consecutiveFailures.coerceAtLeast(1)))
        val workLeft = readyNow || earliestPendingAtMs != null
        if (!workLeft) return NextRun.None
        if (stoppedBySystem) return NextRun.Soon
        if (summary != null && summary.stoppedEarly) {
            // The engine stopped on a transient (network/hub) error: wait for that item's backoff, and for the
            // run-level backoff that grows while the outage lasts.
            val at = summary.retryAtMs ?: earliestPendingAtMs ?: nowMs
            return NextRun.After(maxOf(at - nowMs, failureBackoffMs(consecutiveFailures.coerceAtLeast(1))))
        }
        if (readyNow) return NextRun.Soon
        val delay = (earliestPendingAtMs ?: nowMs) - nowMs
        return if (delay > 0) NextRun.After(delay) else NextRun.Soon
    }
}

/**
 * Continuation runs alternate between two unique names: a worker enqueueing its follow-up with KEEP under its own
 * name would be dropped (its own work is still RUNNING), so the follow-up always uses the other name.
 */
object ContinuationNames {
    const val A = "cloudbridge-backup-continue-a"
    const val B = "cloudbridge-backup-continue-b"

    /** [runningTags]: the tags of the worker asking (each backup request is tagged with its unique name). */
    fun next(runningTags: Set<String>): String = if (A in runningTags) B else A
}

/** Device conditions that gate the WorkManager constraints. */
data class DeviceConditions(
    val connected: Boolean = true,
    val unmetered: Boolean = true,
    val charging: Boolean = false,
    val batteryLow: Boolean = false,
)

/** Why the backup is not moving right now. Primary reason first. */
enum class WaitingReason(val message: String) {
    REPAIR_NEEDED("Stopped: the hub no longer accepts this phone. Tap Pair again in Settings"),
    NO_MEDIA_PERMISSION("Waiting for access to photos and videos"),
    PARTIAL_MEDIA_ACCESS("Only the photos you selected can be backed up"),
    NOT_PAIRED("Waiting: this phone isn't paired"),
    NO_NETWORK("Waiting for a network connection"),
    WIFI_ONLY("Waiting for Wi-Fi (Wi-Fi only is on)"),
    CHARGING_ONLY("Waiting for the phone to charge (Only while charging is on)"),
    BATTERY_LOW("Waiting: battery is low"),
    HUB_UNREACHABLE("Waiting: the hub is unreachable"),
    WAITING_FOR_MAC("Waiting for your Mac to import"),
}

data class WaitingInputs(
    val access: MediaAccess,
    val paired: Boolean,
    val hubReachable: Boolean?,
    val prefs: BackupPreferences,
    val device: DeviceConditions,
    val counts: BackupCounts,
)

object BackupWaiting {
    /**
     * Pure (unit tested). Uploads to the hub never wait for the Mac: an offline Mac only adds [WAITING_FOR_MAC] for
     * items already on the hub.
     */
    fun reasons(i: WaitingInputs): List<WaitingReason> = buildList {
        if (i.paired && i.prefs.authRejected) add(WaitingReason.REPAIR_NEEDED)
        if (i.access == MediaAccess.NONE) add(WaitingReason.NO_MEDIA_PERMISSION)
        if (!i.paired) add(WaitingReason.NOT_PAIRED)
        if (i.counts.pendingTotal > 0 && i.paired) {
            if (!i.device.connected) add(WaitingReason.NO_NETWORK)
            else if (i.prefs.wifiOnly && !i.device.unmetered) add(WaitingReason.WIFI_ONLY)
            if (i.prefs.chargingOnly && !i.device.charging) add(WaitingReason.CHARGING_ONLY)
            if (!i.prefs.chargingOnly && i.device.batteryLow && !i.device.charging) add(WaitingReason.BATTERY_LOW)
            if (i.hubReachable == false && i.device.connected) add(WaitingReason.HUB_UNREACHABLE)
        }
        if (i.access == MediaAccess.PARTIAL) add(WaitingReason.PARTIAL_MEDIA_ACCESS)
        if (i.counts.awaitingImport > 0) add(WaitingReason.WAITING_FOR_MAC)
    }
}
