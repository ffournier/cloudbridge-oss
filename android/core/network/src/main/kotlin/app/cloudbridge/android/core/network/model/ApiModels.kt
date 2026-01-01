// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.network.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonPrimitive

// Models mirror docs/api-reference.md (v1) exactly. Field names are snake_case on the wire.

@Serializable
data class ErrorEnvelope(val error: ErrorBody)

@Serializable
data class ErrorBody(val code: String, val message: String = "")

// --- 1. Identity and pairing ---

@Serializable
data class PairRequest(
    val code: String,
    @SerialName("client_name") val clientName: String,
    val platform: String,
    @SerialName("app_version") val appVersion: String,
    /** §5b step-up: base64 SPKI DER of the EC P-256 Keystore key `cloudbridge_stepup`. Omitted when null. */
    @SerialName("stepup_public_key") val stepUpPublicKey: String? = null,
    /**
     * §5a (release and beta builds; never debug): base64 SPKI DER of the build type's extra pairing key, the Hidden album's EC P-256
     * Keystore key usable only after a strong biometric. Accepted by the hub at pairing only. Omitted when null.
     */
    @SerialName("private_gallery_public_key") val extraPublicKey: String? = null,
)

@Serializable
data class PairResponse(
    @SerialName("client_id") val clientId: String,
    val role: String,
    val token: String,
)

@Serializable
data class MeResponse(
    @SerialName("client_id") val clientId: String,
    val role: String,
    val name: String,
    @SerialName("created_at") val createdAt: String,
)

// --- 2. Status ---

@Serializable
data class StatusResponse(
    @SerialName("hub_version") val hubVersion: String,
    @SerialName("server_time") val serverTime: String? = null,
    val connector: ConnectorStatus,
    val library: LibraryStatus,
    val storage: StorageStatus,
    val modules: Map<String, ModuleCapabilities> = emptyMap(),
    /** §5b: the hub may embed the same object as `GET /api/v1/visibility`. Absent on older hubs. */
    val visibility: VisibilityInfo? = null,
)

// --- 5b. Visibility enforcement ---

/** `GET /api/v1/visibility` (docs/api-reference.md §5b). Every field is optional so a partial answer fails closed. */
@Serializable
data class VisibilityInfo(
    val policy: String? = null,
    @SerialName("window_s") val windowS: Long? = null,
    @SerialName("verified_at") val verifiedAt: String? = null,
    val expired: Boolean = false,
    @SerialName("revoke_seq") val revokeSeq: Long? = null,
    val disclosure: String? = null,
    /**
     * Hub 0.2.2+: lowercase hex SHA-256 of THIS device's registered step-up key (SPKI DER), or JSON null when none is
     * registered. Absent on older hubs: then it stays [NOT_REPORTED] (see [stepUpKeyReported]).
     */
    @SerialName("stepup_key_sha256") val stepUpKeySha256: String? = NOT_REPORTED,
) {
    /** True when the hub said anything about the step-up key (a digest, or explicitly null). */
    val stepUpKeyReported: Boolean get() = stepUpKeySha256 != NOT_REPORTED

    companion object {
        /** Sentinel for "field absent": a hub never sends an empty digest. */
        const val NOT_REPORTED = ""
    }
}

@Serializable
data class VisibilityPolicyRequest(
    val policy: String,
    @SerialName("extended_consent") val extendedConsent: Boolean,
    /** Relaxing only: the challenge nonce and the step-up signature. Omitted when null. */
    val nonce: String? = null,
    val signature: String? = null,
)

/** `POST /api/v1/visibility/challenge`. */
@Serializable
data class VisibilityChallenge(
    val nonce: String,
    @SerialName("expires_at") val expiresAt: String? = null,
)

/** `GET /api/v1/assets/revoked`. `reset:true` means: purge every cached asset and refetch. */
@Serializable
data class RevokedPage(
    val ids: List<String> = emptyList(),
    @SerialName("next_seq") val nextSeq: Long,
    val reset: Boolean = false,
)

@Serializable
data class ConnectorStatus(
    val online: Boolean,
    @SerialName("last_seen") val lastSeen: String? = null,
    @SerialName("photos_authorized") val photosAuthorized: Boolean = false,
    @SerialName("library_available") val libraryAvailable: Boolean = false,
)

@Serializable
data class LibraryStatus(
    val assets: Long = 0,
    val albums: Long = 0,
    @SerialName("thumbs_available") val thumbsAvailable: Long = 0,
    @SerialName("last_index_at") val lastIndexAt: String? = null,
)

@Serializable
data class StorageStatus(
    @SerialName("thumbs_bytes") val thumbsBytes: Long = 0,
    @SerialName("preview_cache_bytes") val previewCacheBytes: Long = 0,
    @SerialName("preview_cache_limit") val previewCacheLimit: Long = 0,
    @SerialName("original_cache_bytes") val originalCacheBytes: Long = 0,
    @SerialName("original_cache_limit") val originalCacheLimit: Long = 0,
    @SerialName("backup_queue_bytes") val backupQueueBytes: Long = 0,
    @SerialName("backup_queue_limit") val backupQueueLimit: Long = 0,
    @SerialName("disk_free_bytes") val diskFreeBytes: Long = 0,
)

/**
 * `photos` reports `browse`/`original`/`import`; every other module reports `available`, plus the optional
 * fields of docs/MODULES.md (`authorized`, `reason`, `source`, `last_sync_at`).
 */
@Serializable
data class ModuleCapabilities(
    val available: Boolean? = null,
    val browse: Boolean? = null,
    val original: Boolean? = null,
    @SerialName("import") val importSupported: Boolean? = null,
    val authorized: Boolean? = null,
    val reason: String? = null,
    /** `live`, `cache` or `none`. */
    val source: String? = null,
    @SerialName("last_sync_at") val lastSyncAt: String? = null,
)

// --- 3. Photos ---

@Serializable
data class AssetSummary(
    val id: String,
    @SerialName("created_at") val createdAt: String,
    @SerialName("media_type") val mediaType: String,
    val subtypes: List<String> = emptyList(),
    val width: Int = 0,
    val height: Int = 0,
    @SerialName("duration_s") val durationS: Double? = null,
    val favorite: Boolean = false,
    @SerialName("has_thumb") val hasThumb: Boolean = false,
    @SerialName("original_cached") val originalCached: Boolean = false,
    // Track 2 viewer fields (§3 extension). Optional: hub 0.3.0 doesn't send them and the defaults apply.
    @SerialName("has_live_video") val hasLiveVideo: Boolean = false,
    @SerialName("playback_style") val playbackStyle: String? = null,
    @SerialName("burst_id") val burstId: String? = null,
)

@Serializable
data class AssetPage(
    val items: List<AssetSummary>,
    @SerialName("next_cursor") val nextCursor: String? = null,
    /**
     * Timeline navigation (§3, additive): set only on anchored requests (`start_at`, `after`) when newer items exist;
     * pass it back as `after` to list the items just above. Null when the top of the list is reached.
     */
    @SerialName("prev_cursor") val prevCursor: String? = null,
)

@Serializable
data class ByMonthResponse(val months: List<MonthCount>)

@Serializable
data class MonthCount(
    val year: Int,
    val month: Int,
    val count: Long,
    @SerialName("cover_id") val coverId: String? = null,
)

@Serializable
data class Exif(
    val make: String? = null,
    val model: String? = null,
    val lens: String? = null,
    val iso: JsonPrimitive? = null,
    val exposure: JsonPrimitive? = null,
    val aperture: JsonPrimitive? = null,
    @SerialName("focal_length") val focalLength: JsonPrimitive? = null,
    // §3a additions, individually nullable.
    @SerialName("focal_length_35mm") val focalLength35mm: JsonPrimitive? = null,
    @SerialName("exposure_bias") val exposureBias: JsonPrimitive? = null,
    val flash: Boolean? = null,
)

@Serializable
data class GeoLocation(val lat: Double, val lon: Double)

/** §3a: nearest populated place, computed offline on the hub (GeoNames, CC BY 4.0). */
@Serializable
data class Place(
    val name: String,
    val admin1: String? = null,
    @SerialName("country_code") val countryCode: String? = null,
    val country: String? = null,
    @SerialName("distance_km") val distanceKm: Double? = null,
)

@Serializable
data class AssetDetail(
    val id: String,
    @SerialName("created_at") val createdAt: String,
    @SerialName("media_type") val mediaType: String,
    val subtypes: List<String> = emptyList(),
    val width: Int = 0,
    val height: Int = 0,
    @SerialName("duration_s") val durationS: Double? = null,
    val favorite: Boolean = false,
    @SerialName("has_thumb") val hasThumb: Boolean = false,
    @SerialName("original_cached") val originalCached: Boolean = false,
    val filename: String? = null,
    val uti: String? = null,
    @SerialName("file_size") val fileSize: Long? = null,
    val exif: Exif? = null,
    val location: GeoLocation? = null,
    @SerialName("album_ids") val albumIds: List<String> = emptyList(),
    // §3a additions. Null means "not reported" (older hub or connector, or detail not backfilled yet).
    @SerialName("modified_at") val modifiedAt: String? = null,
    @SerialName("has_adjustments") val hasAdjustments: Boolean? = null,
    @SerialName("has_live_video") val hasLiveVideo: Boolean? = null,
    @SerialName("burst_id") val burstId: String? = null,
    @SerialName("represents_burst") val representsBurst: Boolean? = null,
    @SerialName("playback_style") val playbackStyle: String? = null,
    @SerialName("source_type") val sourceType: String? = null,
    val place: Place? = null,
)

@Serializable
data class AlbumsResponse(val albums: List<Album>)

@Serializable
data class Album(
    val id: String,
    val title: String,
    val kind: String,
    @SerialName("parent_id") val parentId: String? = null,
    val count: Long = 0,
    @SerialName("cover_id") val coverId: String? = null,
    /** §3a: for `kind:"smart"` the Apple smart album type (`favorites`, `slomo`, …); null otherwise or on older hubs. */
    @SerialName("smart_type") val smartType: String? = null,
)

/** `202` body: a Photos job (`job_id`) or, for §3a versions and Live Photos, a connector task (`task_id`). */
@Serializable
data class JobAccepted(
    @SerialName("job_id") val jobId: String? = null,
    @SerialName("task_id") val taskId: String? = null,
    @SerialName("retry_after_s") val retryAfterS: Int? = null,
)

@Serializable
data class JobStatus(val state: String, val error: String? = null)

// --- 4. Backup uploads ---

@Serializable
data class UploadCreateRequest(
    val sha256: String,
    val size: Long,
    val filename: String,
    val mime: String,
    @SerialName("captured_at") val capturedAt: String,
    @SerialName("media_type") val mediaType: String,
    @SerialName("device_media_id") val deviceMediaId: String,
)

@Serializable
data class UploadRecord(
    @SerialName("upload_id") val uploadId: String,
    @SerialName("received_bytes") val receivedBytes: Long = 0,
    val state: String,
    @SerialName("photos_asset_id") val photosAssetId: String? = null,
    val error: String? = null,
    @SerialName("updated_at") val updatedAt: String? = null,
)

@Serializable
data class ReceivedBytes(@SerialName("received_bytes") val receivedBytes: Long)
