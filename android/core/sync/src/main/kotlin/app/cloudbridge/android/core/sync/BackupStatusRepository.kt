// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.sync

import app.cloudbridge.android.core.data.db.UploadDao
import app.cloudbridge.android.core.data.db.UploadEntity
import app.cloudbridge.android.core.data.db.UploadState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine

/** Real counts from the local queue. Nothing here is estimated. */
data class BackupCounts(
    /** Queued on the phone (discovered or queued). */
    val pending: Long = 0,
    val uploading: Long = 0,
    val retrying: Long = 0,
    val failed: Long = 0,
    /** On the hub, waiting for the Mac to import and confirm. */
    val awaitingImport: Long = 0,
    val photosConfirmed: Long = 0,
    val videosConfirmed: Long = 0,
    val lastConfirmedAtMs: Long? = null,
    /** Bytes still to send to the hub (remainders of partly sent files included). */
    val bytesRemaining: Long = 0,
) {
    /** Everything not yet on the hub. */
    val pendingTotal: Long get() = pending + uploading + retrying

    /** Shown as "Queued": waiting on the phone, including items in backoff. */
    val queued: Long get() = pending + retrying

    val confirmedTotal: Long get() = photosConfirmed + videosConfirmed

    companion object {
        /** Pure aggregation of the DAO's grouped counts (unit tested). */
        fun from(
            stateCounts: Map<UploadState, Long>,
            confirmedByType: Map<String, Long>,
            lastConfirmedAtMs: Long?,
            bytesRemaining: Long,
        ): BackupCounts = BackupCounts(
            pending = (stateCounts[UploadState.DISCOVERED] ?: 0) + (stateCounts[UploadState.QUEUED] ?: 0),
            uploading = stateCounts[UploadState.UPLOADING] ?: 0,
            retrying = stateCounts[UploadState.RETRYING] ?: 0,
            failed = stateCounts[UploadState.FAILED] ?: 0,
            awaitingImport = UploadState.AWAITING_HUB.sumOf { stateCounts[it] ?: 0 },
            photosConfirmed = confirmedByType["image"] ?: 0,
            videosConfirmed = confirmedByType["video"] ?: 0,
            lastConfirmedAtMs = lastConfirmedAtMs,
            bytesRemaining = bytesRemaining.coerceAtLeast(0),
        )
    }
}

class BackupStatusRepository(private val dao: UploadDao) {

    val counts: Flow<BackupCounts> = combine(
        dao.observeStateCounts(),
        dao.observeConfirmedByType(),
        dao.observeLastConfirmedAt(),
        dao.observeBytesRemaining(),
    ) { states, byType, last, bytes ->
        BackupCounts.from(
            states.associate { it.state to it.count },
            byType.associate { it.mediaType to it.count },
            last,
            bytes,
        )
    }

    val active: Flow<UploadEntity?> = dao.observeActive()
    val failed: Flow<List<UploadEntity>> = dao.observeFailed()

    suspend fun retryAll(now: Long = System.currentTimeMillis()) = dao.retryAllFailed(now)
    suspend fun retry(id: Long, now: Long = System.currentTimeMillis()) = dao.retry(id, now)
}
