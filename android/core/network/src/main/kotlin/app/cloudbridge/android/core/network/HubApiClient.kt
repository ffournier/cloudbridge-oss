// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.network

import app.cloudbridge.android.core.network.model.AlbumsResponse
import app.cloudbridge.android.core.network.model.AssetDetail
import app.cloudbridge.android.core.network.model.AssetPage
import app.cloudbridge.android.core.network.model.ByMonthResponse
import app.cloudbridge.android.core.network.model.ErrorEnvelope
import app.cloudbridge.android.core.network.model.JobAccepted
import app.cloudbridge.android.core.network.model.JobStatus
import app.cloudbridge.android.core.network.model.MeResponse
import app.cloudbridge.android.core.network.model.PairRequest
import app.cloudbridge.android.core.network.model.PairResponse
import app.cloudbridge.android.core.network.model.VisibilityChallenge
import app.cloudbridge.android.core.network.model.ReceivedBytes
import app.cloudbridge.android.core.network.model.RevokedPage
import app.cloudbridge.android.core.network.model.StatusResponse
import app.cloudbridge.android.core.network.model.UploadCreateRequest
import app.cloudbridge.android.core.network.model.UploadRecord
import app.cloudbridge.android.core.network.model.VisibilityInfo
import app.cloudbridge.android.core.network.model.VisibilityPolicyRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.security.MessageDigest
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

val HubJson: Json = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    encodeDefaults = true
}

class HubApiClient(
    override val baseUrl: HttpUrl,
    private val http: OkHttpClient,
    private val json: Json = HubJson,
) : HubApi {

    private val jsonType = "application/json; charset=utf-8".toMediaType()
    private val octet = "application/octet-stream".toMediaType()

    private fun url(path: String, query: Map<String, String?> = emptyMap()): HttpUrl {
        val b = baseUrl.newBuilder().encodedPath("/")
        path.trim('/').split('/').forEach { b.addPathSegment(it) }
        query.forEach { (k, v) -> if (v != null) b.addQueryParameter(k, v) }
        return b.build()
    }

    private fun segmentUrl(vararg segments: String): HttpUrl {
        val b = baseUrl.newBuilder().encodedPath("/")
        // Every segment (fixed words and hub-supplied ids) must match [A-Za-z0-9_-]{1,64}.
        segments.forEach { b.addPathSegment(HubIds.require(it)) }
        return b.build()
    }

    override suspend fun healthz(): Boolean = withContext(Dispatchers.IO) {
        http.newCall(Request.Builder().url(url("healthz")).build()).await().use { it.isSuccessful }
    }

    override suspend fun pair(request: PairRequest): PairResponse =
        post(url("api/v1/pair"), json.encodeToString(PairRequest.serializer(), request)) {
            json.decodeFromString(PairResponse.serializer(), it)
        }

    override suspend fun me(): MeResponse = get(url("api/v1/me")) { json.decodeFromString(MeResponse.serializer(), it) }

    override suspend fun status(): StatusResponse =
        get(url("api/v1/status")) { json.decodeFromString(StatusResponse.serializer(), it) }

    override suspend fun assets(
        cursor: String?,
        limit: Int,
        filter: AssetFilter,
        albumId: String?,
        year: Int?,
        month: Int?,
    ): AssetPage = get(
        url(
            "api/v1/assets",
            mapOf(
                "cursor" to cursor,
                "limit" to limit.coerceIn(1, 500).toString(),
                "filter" to filter.wire,
                "album_id" to albumId,
                "year" to year?.toString(),
                "month" to month?.toString(),
            ),
        ),
    ) { json.decodeFromString(AssetPage.serializer(), it) }

    override suspend fun assetsAnchored(
        limit: Int,
        filter: AssetFilter,
        albumId: String?,
        startAt: String?,
        after: String?,
    ): AssetPage {
        require((startAt == null) != (after == null)) { "exactly one of startAt / after" }
        return get(
            url(
                "api/v1/assets",
                mapOf(
                    "start_at" to startAt,
                    "after" to after,
                    "limit" to limit.coerceIn(1, 500).toString(),
                    "filter" to filter.wire,
                    "album_id" to albumId,
                ),
            ),
        ) { json.decodeFromString(AssetPage.serializer(), it) }
    }

    override suspend fun byMonth(): ByMonthResponse =
        get(url("api/v1/assets/summary/by-month")) { json.decodeFromString(ByMonthResponse.serializer(), it) }

    override suspend fun asset(id: String): AssetDetail =
        get(segmentUrl("api", "v1", "assets", id)) { json.decodeFromString(AssetDetail.serializer(), it) }

    override suspend fun albums(): AlbumsResponse =
        get(url("api/v1/albums")) { json.decodeFromString(AlbumsResponse.serializer(), it) }

    override suspend fun job(jobId: String): JobStatus =
        get(segmentUrl("api", "v1", "jobs", jobId)) { json.decodeFromString(JobStatus.serializer(), it) }

    override fun thumbUrl(id: String): String = segmentUrl("api", "v1", "assets", id, "thumb").toString()

    override fun originalUrl(id: String): String = segmentUrl("api", "v1", "assets", id, "original").toString()

    override suspend fun fetchPreview(id: String, ifNoneMatch: String?): FetchOutcome =
        fetchBinary(segmentUrl("api", "v1", "assets", id, "preview"), null, ifNoneMatch)

    override suspend fun fetchOriginal(id: String, rangeHeader: String?): FetchOutcome =
        fetchBinary(segmentUrl("api", "v1", "assets", id, "original"), rangeHeader, null)

    // Leak fix (security review, MEDIUM): if the caller is cancelled just as withContext completes, withContext throws
    // CancellationException instead of returning, and a Ready response would never reach anyone who closes it. The
    // open response is tracked outside the block and closed unless ownership was actually handed to the caller.
    private suspend fun fetchBinary(url: HttpUrl, range: String?, ifNoneMatch: String?): FetchOutcome {
        val req = Request.Builder().url(url).apply {
            if (range != null) header("Range", range)
            if (ifNoneMatch != null) header("If-None-Match", ifNoneMatch).header("Cache-Control", "no-cache")
        }.build()
        var open: Response? = null
        try {
            val outcome = withContext(Dispatchers.IO) {
                val resp = http.newCall(req).await()
                open = resp
                when (resp.code) {
                    200, 206 -> FetchOutcome.Ready(resp)
                    304 -> resp.use { FetchOutcome.NotModified }
                    202 -> resp.use { r ->
                        json.decodeFromString(JobAccepted.serializer(), readCapped(r)).toPending()
                    }
                    503 -> {
                        val err = resp.use { parseError(it) }
                        when (err.code) {
                            "connector_offline" -> FetchOutcome.ConnectorOffline
                            "connector_unsupported" -> FetchOutcome.ConnectorUnsupported
                            else -> throw err
                        }
                    }
                    else -> throw resp.use { parseError(it) }
                }
            }
            open = null // Delivered: a Ready response is now owned by the caller; the others are already closed.
            return outcome
        } finally {
            open?.close() // Closing an already-closed response is a no-op.
        }
    }

    override suspend fun createUpload(request: UploadCreateRequest): UploadRecord =
        post(url("api/v1/uploads"), json.encodeToString(UploadCreateRequest.serializer(), request)) {
            json.decodeFromString(UploadRecord.serializer(), it)
        }

    override suspend fun putChunk(uploadId: String, offset: Long, bytes: ByteArray, length: Int): ChunkResult {
        require(length in 0..MAX_CHUNK_BYTES) { "Chunk exceeds 8 MiB" }
        val digest = MessageDigest.getInstance("SHA-256").apply { update(bytes, 0, length) }.digest()
        val hex = digest.joinToString("") { "%02x".format(it) }
        val reqUrl = segmentUrl("api", "v1", "uploads", uploadId, "chunk").newBuilder()
            .addQueryParameter("offset", offset.toString()).build()
        val req = Request.Builder()
            .url(reqUrl)
            .header("X-Chunk-SHA256", hex)
            .put(bytes.toRequestBody(octet, 0, length))
            .build()
        return withContext(Dispatchers.IO) { http.newCall(req).await().use { resp ->
            val body = readCapped(resp)
            when {
                resp.isSuccessful -> ChunkResult.Accepted(json.decodeFromString(ReceivedBytes.serializer(), body).receivedBytes)
                resp.code == 409 -> ChunkResult.OffsetConflict(
                    receivedBytesFrom(body) ?: throw errorFrom(resp, body),
                )
                else -> throw errorFrom(resp, body)
            }
        } }
    }

    override suspend fun completeUpload(uploadId: String): UploadRecord {
        val req = Request.Builder()
            .url(segmentUrl("api", "v1", "uploads", uploadId, "complete"))
            .post(ByteArray(0).toRequestBody(jsonType))
            .build()
        val parsed = withContext(Dispatchers.IO) {
            http.newCall(req).await().use { resp ->
                val body = readCapped(resp)
                if (!resp.isSuccessful) throw errorFrom(resp, body)
                runCatching { json.decodeFromString(UploadRecord.serializer(), body) }.getOrNull()
            }
        }
        // The contract does not pin the body of /complete; fall back to the canonical record.
        return parsed ?: upload(uploadId)
    }

    override suspend fun upload(uploadId: String): UploadRecord =
        get(segmentUrl("api", "v1", "uploads", uploadId)) { json.decodeFromString(UploadRecord.serializer(), it) }

    // --- §5b Visibility enforcement ---

    override suspend fun visibility(): HubVisibility =
        executeWithDate(Request.Builder().url(url("api/v1/visibility")).get().build())

    override suspend fun visibilityChallenge(): VisibilityChallenge =
        post(url("api/v1/visibility/challenge"), "{}") { json.decodeFromString(VisibilityChallenge.serializer(), it) }

    override suspend fun setVisibilityPolicy(
        policy: String,
        extendedConsent: Boolean,
        nonce: String?,
        signature: String?,
    ): HubVisibility {
        val body = json.encodeToString(
            VisibilityPolicyRequest.serializer(),
            VisibilityPolicyRequest(policy, extendedConsent, nonce, signature),
        )
        return executeWithDate(Request.Builder().url(url("api/v1/visibility/policy")).put(body.toRequestBody(jsonType)).build())
    }

    /** Visibility answers also carry the hub's `Date` header (review M1: monotonic age). */
    private suspend fun executeWithDate(request: Request): HubVisibility = withContext(Dispatchers.IO) {
        http.newCall(request).await().use { resp ->
            val body = readCapped(resp)
            if (!resp.isSuccessful) throw errorFrom(resp, body)
            HubVisibility(
                info = json.decodeFromString(VisibilityInfo.serializer(), body),
                hubDateMs = resp.headers.getDate("Date")?.time,
            )
        }
    }

    override suspend fun revoked(since: Long, limit: Int): RevokedPage = get(
        url(
            "api/v1/assets/revoked",
            mapOf("since" to since.coerceAtLeast(0).toString(), "limit" to limit.coerceIn(1, MAX_REVOKED_LIMIT).toString()),
        ),
    ) { json.decodeFromString(RevokedPage.serializer(), it) }

    // --- §3a viewer extensions, §9 search ---

    override suspend fun fetchOriginalVersion(id: String, version: MediaVersion, rangeHeader: String?): FetchOutcome {
        val u = segmentUrl("api", "v1", "assets", id, "original").newBuilder().addQueryParameter("version", version.wire).build()
        return fetchBinary(u, rangeHeader, null)
    }

    override suspend fun fetchLive(id: String, rangeHeader: String?): FetchOutcome = fetchBinary(liveHttpUrl(id), rangeHeader, null)

    override fun liveUrl(id: String): String = liveHttpUrl(id).toString()

    private fun liveHttpUrl(id: String): HttpUrl =
        segmentUrl("api", "v1", "assets", id, "live").newBuilder().addQueryParameter("version", MediaVersion.CURRENT.wire).build()

    override suspend fun search(query: SearchQuery, cursor: String?, limit: Int): AssetPage {
        require(!query.isEmpty) { "An empty search is refused by the hub" }
        val params = query.toParams() + mapOf("cursor" to cursor, "limit" to limit.coerceIn(1, 500).toString())
        return get(url("api/v1/search", params)) { json.decodeFromString(AssetPage.serializer(), it) }
    }

    // --- helpers ---

    private suspend fun <T> get(url: HttpUrl, parse: (String) -> T): T =
        execute(Request.Builder().url(url).get().build(), parse)

    private suspend fun <T> post(url: HttpUrl, body: String, parse: (String) -> T): T =
        execute(Request.Builder().url(url).post(body.toRequestBody(jsonType)).build(), parse)

    // Main-safety: Call.await() resumes once headers arrive; reading the body is blocking network I/O, so every body
    // read runs on Dispatchers.IO. (Found on device: pairing from a Main-scoped ViewModel threw
    // NetworkOnMainThreadException after the hub had already accepted the pairing.)
    private suspend fun <T> execute(request: Request, parse: (String) -> T): T = withContext(Dispatchers.IO) {
        http.newCall(request).await().use { resp ->
            val body = readCapped(resp)
            if (!resp.isSuccessful) throw errorFrom(resp, body)
            parse(body)
        }
    }

    private fun parseError(resp: Response): HubHttpException = errorFrom(resp, readCapped(resp))

    private fun errorFrom(resp: Response, body: String): HubHttpException {
        val env = runCatching { json.decodeFromString(ErrorEnvelope.serializer(), body) }.getOrNull()
        val retryAfter = resp.header("Retry-After")?.trim()?.toLongOrNull()
        // Any 423 is treated as visibility_expired (fail closed), whatever code the body carries.
        if (resp.code == VisibilityExpiredException.STATUS) {
            return VisibilityExpiredException(env?.error?.message?.takeIf { it.isNotBlank() } ?: "Visibility can't be verified")
        }
        return HubHttpException(
            status = resp.code,
            code = env?.error?.code ?: "http_${resp.code}",
            message = env?.error?.message ?: resp.message,
            retryAfterSeconds = retryAfter,
        )
    }

    /** Reads a JSON/text body, refusing anything larger than [MAX_JSON_BYTES] (no unbounded buffering). */
    private fun readCapped(resp: Response, max: Long = MAX_JSON_BYTES): String {
        val body = resp.body ?: return ""
        if (body.contentLength() > max) throw java.net.ProtocolException("Hub response too large")
        val source = body.source()
        source.request(max + 1)
        if (source.buffer.size > max) throw java.net.ProtocolException("Hub response too large")
        return source.buffer.readUtf8()
    }

    /** Accepts `{"received_bytes":N}` and the same field nested in the error envelope. */
    private fun receivedBytesFrom(body: String): Long? = runCatching {
        val obj = json.parseToJsonElement(body).jsonObject
        obj["received_bytes"]?.jsonPrimitive?.longOrNull
            ?: obj["error"]?.jsonObject?.get("received_bytes")?.jsonPrimitive?.longOrNull
    }.getOrNull()

    companion object {
        const val MAX_CHUNK_BYTES = 8 * 1024 * 1024
        const val MAX_JSON_BYTES = 8L * 1024 * 1024

        /** §5b: `/assets/revoked` `limit` ≤ 1000. */
        const val MAX_REVOKED_LIMIT = 1000
    }
}

/** Suspends on an OkHttp call; cancelling the coroutine cancels the call. */
suspend fun Call.await(): Response = suspendCancellableCoroutine { cont ->
    cont.invokeOnCancellation { runCatching { cancel() } }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            if (cont.isActive) cont.resumeWithException(e)
        }

        override fun onResponse(call: Call, response: Response) {
            if (cont.isActive) cont.resume(response) else response.close()
        }
    })
}
