// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.network

import app.cloudbridge.android.core.network.model.AlbumsResponse
import app.cloudbridge.android.core.network.model.AssetDetail
import app.cloudbridge.android.core.network.model.AssetPage
import app.cloudbridge.android.core.network.model.ByMonthResponse
import app.cloudbridge.android.core.network.model.JobAccepted
import app.cloudbridge.android.core.network.model.JobStatus
import app.cloudbridge.android.core.network.model.MeResponse
import app.cloudbridge.android.core.network.model.PairRequest
import app.cloudbridge.android.core.network.model.PairResponse
import app.cloudbridge.android.core.network.model.VisibilityChallenge
import app.cloudbridge.android.core.network.model.RevokedPage
import app.cloudbridge.android.core.network.model.StatusResponse
import app.cloudbridge.android.core.network.model.UploadCreateRequest
import app.cloudbridge.android.core.network.model.UploadRecord
import app.cloudbridge.android.core.network.model.VisibilityInfo
import okhttp3.HttpUrl
import okhttp3.Response

/** Server-side asset filters (docs/api-reference.md §3). */
enum class AssetFilter(val wire: String) {
    ALL("all"), FAVORITES("favorites"), VIDEOS("videos"), SCREENSHOTS("screenshots"),
    SELFIES("selfies"), RAW("raw"), LIVE("live"), RECENT("recent"),
}

/** Outcome of `/preview` and `/original`, which share the 200/202/503 rules. */
sealed interface FetchOutcome {
    /** The caller owns [response] and must close it. */
    class Ready(val response: Response) : FetchOutcome
    /**
     * `202`. For the Photos job flow [jobId] is a job to poll (`/jobs/{id}`). For a version or Live Photo fetched by a
     * `library` connector task (§3a), [isTask] is true and the client simply retries the same URL after
     * [retryAfterSeconds].
     */
    data class Pending(val jobId: String, val retryAfterSeconds: Int, val isTask: Boolean = false) : FetchOutcome
    data object ConnectorOffline : FetchOutcome
    /** `503 connector_unsupported` (§3a): the Mac connector is too old to serve this version; fall back, labelled. */
    data object ConnectorUnsupported : FetchOutcome
    /** `304` to a conditional request: the caller's cached copy is still valid. */
    data object NotModified : FetchOutcome
}

sealed interface ChunkResult {
    data class Accepted(val receivedBytes: Long) : ChunkResult
    /** `409`: the hub expects a different offset; resume from [receivedBytes]. */
    data class OffsetConflict(val receivedBytes: Long) : ChunkResult
}

open class HubHttpException(
    val status: Int,
    val code: String,
    override val message: String,
    val retryAfterSeconds: Long?,
) : Exception("HTTP $status $code: $message") {
    val isRetryable: Boolean get() = status == 408 || status == 429 || status >= 500
    val isNotFound: Boolean get() = status == 404
}

/**
 * `423 visibility_expired` (docs/api-reference.md §5b): the hub can no longer prove which assets are hidden, so it refuses every
 * listing and visual route. Callers must treat the whole photo library as unverified, not retry blindly.
 */
class VisibilityExpiredException(message: String = "Visibility can't be verified") :
    HubHttpException(STATUS, CODE, message, null) {
    companion object {
        const val STATUS = 423
        const val CODE = "visibility_expired"
    }
}

/** The device-role surface of the CloudBridge Hub API v1. */
interface HubApi {
    val baseUrl: HttpUrl

    suspend fun healthz(): Boolean
    suspend fun pair(request: PairRequest): PairResponse
    suspend fun me(): MeResponse
    suspend fun status(): StatusResponse

    suspend fun assets(
        cursor: String?,
        limit: Int,
        filter: AssetFilter,
        albumId: String? = null,
        year: Int? = null,
        month: Int? = null,
    ): AssetPage

    /**
     * Timeline navigation (docs/api-reference.md §3, additive): exactly one of [startAt] (items with `created_at <` that
     * RFC 3339 instant, newest first) or [after] (a `prev_cursor`: the items just newer than it, newest first).
     * Both answers carry `prev_cursor` while newer items exist, and `start_at` answers a normal `next_cursor`.
     */
    suspend fun assetsAnchored(
        limit: Int,
        filter: AssetFilter,
        albumId: String? = null,
        startAt: String? = null,
        after: String? = null,
    ): AssetPage = throw UnsupportedOperationException("timeline navigation needs a hub with start_at support")

    suspend fun byMonth(): ByMonthResponse
    suspend fun asset(id: String): AssetDetail
    suspend fun albums(): AlbumsResponse
    suspend fun job(jobId: String): JobStatus

    fun thumbUrl(id: String): String
    fun originalUrl(id: String): String

    /** [ifNoneMatch]: the cached copy's ETag, for revalidation (final review M4); a `304` is [FetchOutcome.NotModified]. */
    suspend fun fetchPreview(id: String, ifNoneMatch: String? = null): FetchOutcome
    suspend fun fetchOriginal(id: String, rangeHeader: String? = null): FetchOutcome

    suspend fun createUpload(request: UploadCreateRequest): UploadRecord
    suspend fun putChunk(uploadId: String, offset: Long, bytes: ByteArray, length: Int): ChunkResult
    suspend fun completeUpload(uploadId: String): UploadRecord
    suspend fun upload(uploadId: String): UploadRecord

    // --- §5b Visibility enforcement ---

    /** `GET /api/v1/visibility`, with the hub's `Date` header. */
    suspend fun visibility(): HubVisibility

    /** `POST /api/v1/visibility/challenge`: single-use nonce (120 s) for a relaxing policy change. */
    suspend fun visibilityChallenge(): VisibilityChallenge

    /**
     * `PUT /api/v1/visibility/policy`. Tightening sends no [nonce]/[signature]. Relaxing sends the challenge nonce and
     * the base64 DER ECDSA-SHA256 signature of `cloudbridge-relax:v1:<policy>:<nonce>` made with the step-up key.
     * `403 stepup_required` means no key is registered or the signature is missing.
     */
    suspend fun setVisibilityPolicy(
        policy: String,
        extendedConsent: Boolean,
        nonce: String? = null,
        signature: String? = null,
    ): HubVisibility

    /** `GET /api/v1/assets/revoked?since=&limit=` (limit ≤ 1000). */
    suspend fun revoked(since: Long, limit: Int = 1000): RevokedPage

    // --- §3a viewer extensions and §9 search. Additive: an older hub answers 404/422 and callers degrade. ---

    /** `GET /api/v1/assets/{id}/original?version=` (§3a). [MediaVersion.ORIGINAL] is the route's default. */
    suspend fun fetchOriginalVersion(id: String, version: MediaVersion, rangeHeader: String? = null): FetchOutcome

    /** `GET /api/v1/assets/{id}/live?version=current` (§3a): the paired video of a Live Photo. */
    suspend fun fetchLive(id: String, rangeHeader: String? = null): FetchOutcome

    /** Streaming URL of the Live Photo video (Media3, through the pinned client). */
    fun liveUrl(id: String): String

    /** `GET /api/v1/search` (§9). */
    suspend fun search(query: SearchQuery, cursor: String?, limit: Int): AssetPage

    // The §5a private-gallery routes live only in :feature:private (review L1), never in this module.
}

/** A visibility answer plus the hub's HTTP `Date` (epoch ms, second resolution), for monotonic age keeping. */
data class HubVisibility(val info: VisibilityInfo, val hubDateMs: Long?)

/** The exact string the step-up key signs to authorize a relaxing policy change. */
object StepUpMessage {
    fun relax(policy: String, nonce: String): ByteArray = "cloudbridge-relax:v1:$policy:$nonce".toByteArray(Charsets.UTF_8)
}

/** Parsed 202 body, exposed for tests. A job id means "poll the job"; a task id (§3a) means "retry the URL". */
internal fun JobAccepted.toPending(): FetchOutcome.Pending {
    val wait = (retryAfterS ?: 2).coerceIn(1, 60)
    return if (jobId != null) FetchOutcome.Pending(jobId, wait) else FetchOutcome.Pending(taskId.orEmpty(), wait, isTask = true)
}

/** `version=` of §3a. */
enum class MediaVersion(val wire: String) { CURRENT("current"), ORIGINAL("original") }

/**
 * Structured part of a §9 metadata search. [text] is split by the hub into at most 8 ANDed terms (camera, file,
 * album, place, keyword, year). The rest is ANDed with it. [isEmpty] queries are refused by the hub (`400`), so they
 * are never sent.
 */
data class SearchQuery(
    val text: String = "",
    /** `image` or `video`. */
    val mediaType: String? = null,
    val favoritesOnly: Boolean = false,
    /** Inclusive lower bound, RFC 3339. */
    val from: String? = null,
    /** Exclusive upper bound, RFC 3339. */
    val to: String? = null,
    val albumId: String? = null,
    val hasLocation: Boolean = false,
) {
    val isEmpty: Boolean
        get() = text.isBlank() && mediaType == null && !favoritesOnly && from == null && to == null && albumId == null && !hasLocation

    /** Query parameters exactly as §9 names them; absent filters are omitted. */
    fun toParams(): Map<String, String?> = mapOf(
        "q" to text.trim().replace(WHITESPACE, " ").take(MAX_TEXT).takeIf { it.isNotEmpty() },
        "media_type" to mediaType?.takeIf { it == "image" || it == "video" },
        "favorite" to if (favoritesOnly) "true" else null,
        "from" to from,
        "to" to to,
        "album_id" to albumId,
        "has_location" to if (hasLocation) "true" else null,
    )

    companion object {
        const val MAX_TEXT = 200
        private val WHITESPACE = Regex("\\s+")
    }
}
