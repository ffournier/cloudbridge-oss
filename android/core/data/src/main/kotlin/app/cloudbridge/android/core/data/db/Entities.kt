// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/** Offline mirror of an asset summary (docs/api-reference.md §3). */
@Entity(tableName = "assets", indices = [Index(value = ["created_at_ms", "id"])])
data class AssetEntity(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "created_at") val createdAt: String,
    @ColumnInfo(name = "created_at_ms") val createdAtMs: Long,
    @ColumnInfo(name = "media_type") val mediaType: String,
    /** Comma-separated subtypes, e.g. `live,hdr`. */
    val subtypes: String,
    val width: Int,
    val height: Int,
    @ColumnInfo(name = "duration_s") val durationS: Double?,
    val favorite: Boolean,
    @ColumnInfo(name = "has_thumb") val hasThumb: Boolean,
    @ColumnInfo(name = "original_cached") val originalCached: Boolean,
    // --- Room v2. Optional on the wire: a hub that doesn't send them leaves the defaults. ---
    /** The hub can serve the paired Live Photo video (`GET /assets/{id}/live`). */
    @ColumnInfo(name = "has_live_video", defaultValue = "0") val hasLiveVideo: Boolean = false,
    /** PhotoKit playback style (`image`, `image_animated`, `live_photo`, `video`, `video_looping`), when reported. */
    @ColumnInfo(name = "playback_style") val playbackStyle: String? = null,
    /** Opaque burst group; never a PhotoKit identifier. */
    @ColumnInfo(name = "burst_id") val burstId: String? = null,
) {
    val isVideo: Boolean get() = mediaType == "video"
    val subtypeList: List<String> get() = if (subtypes.isEmpty()) emptyList() else subtypes.split(',')

    /** A Live Photo: reported by subtype or playback style. Playback needs [hasLiveVideo] from the hub as well. */
    val isLive: Boolean get() = !isVideo && ("live" in subtypeList || playbackStyle == "live_photo" || hasLiveVideo)

    /** Slow-motion (high frame rate) video, from the `slomo` subtype. */
    val isSlowMotion: Boolean get() = isVideo && ("slomo" in subtypeList || "high_frame_rate" in subtypeList)
}

/**
 * Room v2: the last asset detail (docs/api-reference.md §3 `GET /assets/{id}`) seen for an asset, so the info panel works
 * offline. [json] is the hub's answer re-encoded by the app (unknown fields dropped), so new optional detail fields
 * need no migration. Purged with the asset (AssetPurger), wiped with every photo table.
 */
@Entity(tableName = "asset_details")
data class AssetDetailEntity(
    @PrimaryKey @ColumnInfo(name = "asset_id") val assetId: String,
    val json: String,
    @ColumnInfo(name = "fetched_at_ms") val fetchedAtMs: Long,
)

/** Which assets belong to which cached list (a filter or an album), so each list pages independently. */
@Entity(
    tableName = "list_members",
    primaryKeys = ["list_key", "asset_id"],
    indices = [Index("asset_id")],
)
data class ListMemberEntity(
    @ColumnInfo(name = "list_key") val listKey: String,
    @ColumnInfo(name = "asset_id") val assetId: String,
)

/** Keyset cursor for the next page of a list. */
@Entity(tableName = "list_remote_keys")
data class ListRemoteKeyEntity(
    @PrimaryKey @ColumnInfo(name = "list_key") val listKey: String,
    @ColumnInfo(name = "next_cursor") val nextCursor: String?,
    @ColumnInfo(name = "end_reached") val endReached: Boolean,
    @ColumnInfo(name = "refreshed_at_ms") val refreshedAtMs: Long,
)

@Entity(tableName = "albums")
data class AlbumEntity(
    @PrimaryKey val id: String,
    val title: String,
    val kind: String,
    @ColumnInfo(name = "parent_id") val parentId: String?,
    val count: Long,
    @ColumnInfo(name = "cover_id") val coverId: String?,
    val position: Int,
    /** Room v2 (§3a): the Apple smart album type for `kind = smart` (`favorites`, `slomo`, …), else null. */
    @ColumnInfo(name = "smart_type") val smartType: String? = null,
)

@Entity(tableName = "months", primaryKeys = ["year", "month"])
data class MonthEntity(
    val year: Int,
    val month: Int,
    val count: Long,
    @ColumnInfo(name = "cover_id") val coverId: String?,
)

/**
 * Local backup queue. Hub states (docs/api-reference.md §4) plus local `discovered/queued/uploading/failed/retrying`.
 * Rows are kept after confirmation as the backup history. The phone's media file is never modified or deleted.
 */
enum class UploadState(val wire: String) {
    DISCOVERED("discovered"),
    QUEUED("queued"),
    UPLOADING("uploading"),
    RETRYING("retrying"),
    FAILED("failed"),
    UPLOADED("uploaded"),
    INTEGRITY_VERIFIED("integrity_verified"),
    IMPORT_QUEUED("import_queued"),
    IMPORTING("importing"),
    IMPORTED("imported"),
    ASSET_CONFIRMED("asset_confirmed");

    val isPendingLocal: Boolean get() = this in PENDING_LOCAL
    val isAwaitingHub: Boolean get() = this in AWAITING_HUB

    companion object {
        val PENDING_LOCAL = setOf(DISCOVERED, QUEUED, UPLOADING, RETRYING)

        /** States a run may claim. `uploading` rows belong to the run that claimed them. */
        val CLAIMABLE = setOf(DISCOVERED, QUEUED, RETRYING)
        val AWAITING_HUB = setOf(UPLOADED, INTEGRITY_VERIFIED, IMPORT_QUEUED, IMPORTING, IMPORTED)
        fun fromWire(value: String): UploadState? = entries.firstOrNull { it.wire == value }
    }
}

@Entity(
    tableName = "uploads",
    indices = [Index(value = ["content_uri"], unique = true), Index("state")],
)
data class UploadEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    @ColumnInfo(name = "content_uri") val contentUri: String,
    @ColumnInfo(name = "media_store_id") val mediaStoreId: Long,
    @ColumnInfo(name = "display_name") val displayName: String,
    val mime: String,
    @ColumnInfo(name = "media_type") val mediaType: String,
    @ColumnInfo(name = "size_bytes") val sizeBytes: Long,
    @ColumnInfo(name = "captured_at_ms") val capturedAtMs: Long,
    @ColumnInfo(name = "relative_path") val relativePath: String,
    val sha256: String? = null,
    @ColumnInfo(name = "upload_id") val uploadId: String? = null,
    @ColumnInfo(name = "received_bytes") val receivedBytes: Long = 0,
    val state: UploadState = UploadState.QUEUED,
    val error: String? = null,
    val attempts: Int = 0,
    @ColumnInfo(name = "next_attempt_at_ms") val nextAttemptAtMs: Long = 0,
    @ColumnInfo(name = "photos_asset_id") val photosAssetId: String? = null,
    @ColumnInfo(name = "created_at_ms") val createdAtMs: Long,
    @ColumnInfo(name = "updated_at_ms") val updatedAtMs: Long,
    @ColumnInfo(name = "confirmed_at_ms") val confirmedAtMs: Long? = null,
    /** MediaStore DATE_MODIFIED (ms) when discovered; a change invalidates the cached hash. */
    @ColumnInfo(name = "modified_at_ms", defaultValue = "0") val modifiedAtMs: Long = 0,
    /** MediaStore GENERATION_MODIFIED (API 30+), null before. */
    val generation: Long? = null,
    /** Automatic re-hash attempts after a hub `sha256_mismatch` (at most one). */
    @ColumnInfo(name = "sha_retries", defaultValue = "0") val shaRetries: Int = 0,
)

/** Change-detection snapshot of a not-yet-uploaded row. */
data class UploadFingerprint(
    val id: Long,
    @ColumnInfo(name = "content_uri") val contentUri: String,
    @ColumnInfo(name = "modified_at_ms") val modifiedAtMs: Long,
    val generation: Long?,
)
