// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.privategallery

import app.cloudbridge.android.core.network.HubHttpException
import app.cloudbridge.android.core.network.HubJson
import app.cloudbridge.android.core.network.await
import app.cloudbridge.android.core.network.model.ErrorEnvelope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.CacheControl
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.net.ProtocolException

// docs/api-reference.md §5a (v2). Everything private-gallery related lives in this module only. The module is a dependency of
// the CloudBridge Beta build only; stable builds ship none of this code.

/**
 * Private-gallery ids: lowercase RFC 4648 base32 of a SHA-256, 26 characters. A separate namespace from ordinary
 * asset ids. Error messages never echo the id.
 */
object PrivateIds {
    private val VALID = Regex("^[a-z2-7]{26}$")

    fun isValid(id: String?): Boolean = id != null && VALID.matches(id)

    fun require(id: String): String {
        if (!isValid(id)) throw ProtocolException("Invalid private identifier")
        return id
    }
}

@Serializable
data class PrivateAsset(
    val id: String,
    @SerialName("created_at") val createdAt: String? = null,
    @SerialName("media_type") val mediaType: String = "image",
    val width: Int = 0,
    val height: Int = 0,
    @SerialName("duration_s") val durationS: Double? = null,
)

@Serializable
data class PrivateAssetPage(
    val items: List<PrivateAsset> = emptyList(),
    val total: Long = 0,
    val scope: String? = null,
)

@Serializable
internal data class ChallengeBody(val nonce: String, @SerialName("expires_at") val expiresAt: String? = null)

@Serializable
internal data class SessionOpenBody(val nonce: String, val signature: String)

@Serializable
internal data class SessionBody(
    val session: String,
    val scope: String = "synthetic",
    @SerialName("idle_timeout_s") val idleTimeoutS: Long = 300,
    @SerialName("idle_expires_at") val idleExpiresAt: String? = null,
    @SerialName("expires_at") val expiresAt: String? = null,
)

/** A single-use step-up challenge from `POST /api/v1/private/challenge`. [toString] never prints the nonce. */
class PrivateChallenge internal constructor(val nonce: String) {
    override fun toString(): String = "PrivateChallenge"
}

/**
 * A live private session (`POST /api/v1/private/session`). The constructor is internal: the only way to obtain one is
 * a successful step-up exchange through [PrivateAuthApi.openSession], and the only way to reach private content is
 * [PrivateHubClient.content] with a grant. [toString] never prints the token.
 */
class PrivateSessionGrant internal constructor(
    internal val token: String,
    val scope: String,
    val idleTimeoutS: Long,
) {
    @Volatile
    internal var revoked: Boolean = false
        private set

    /** Forget the token locally. Every later content call fails without a request. */
    internal fun revoke() {
        revoked = true
    }

    override fun toString(): String = "PrivateSessionGrant(scope=$scope)"
}

/** Why the hub refused private content. Every denial locks the gallery. */
enum class PrivateDenial {
    /** 401 `private_session_*` (expired, replaced, other client/address) or the device token itself was refused. */
    SESSION_ENDED,
    /** 423 `visibility_expired`: hidden-asset visibility could not be verified. */
    VISIBILITY_UNVERIFIED,
    /** 503 `connector_offline`: the Mac is offline; the hub dropped every private session. */
    MAC_OFFLINE,
    /** 403 `private_key_required`: the hub holds no Hidden album key for this device; only re-pairing helps. */
    REPAIR_REQUIRED,
    /** 403 (forbidden, or the signature failed verification). */
    FORBIDDEN,
}

/** Carries only the classification: no URL, no id, no body. */
class PrivateDeniedException(val denial: PrivateDenial) : Exception("Private gallery access denied: $denial")

/** One byte range of an original (§5a `/original`). */
class PrivateRange(
    val start: Long,
    val bytes: ByteArray,
    val total: Long,
    val contentType: String,
    val isVideo: Boolean,
) {
    override fun toString(): String = "PrivateRange(start=$start, size=${bytes.size}, total=$total)"
}

/** A complete original assembled in memory from ranges. */
class PrivateOriginal(val bytes: ByteArray, val contentType: String, val isVideo: Boolean) {
    override fun toString(): String = "PrivateOriginal(size=${bytes.size})"
}

/** Step-up and session lifecycle. None of these calls returns private content. */
interface PrivateAuthApi {
    /** `POST /api/v1/private/challenge`. */
    suspend fun challenge(): PrivateChallenge

    /** `POST /api/v1/private/session` with a base64 DER ECDSA signature over [PrivateSessionPayload]. */
    suspend fun openSession(challenge: PrivateChallenge, signatureDer: ByteArray): PrivateSessionGrant

    /** `DELETE /api/v1/private/session`. Best effort: never throws. Revokes [grant] locally first. */
    suspend fun closeSession(grant: PrivateSessionGrant)
}

/**
 * Private content, bound to one [PrivateSessionGrant]. Every call sends both the device bearer (from the pinned
 * client) and `X-CB-Private-Session`. A denial ([PrivateDeniedException]) is also reported to `onDenied` so the
 * gallery locks at once, wherever the call came from (grid, viewer, video loader thread).
 */
interface PrivateContentApi {
    suspend fun assets(offset: Int, limit: Int): PrivateAssetPage
    suspend fun thumb(id: String): ByteArray
    suspend fun preview(id: String): ByteArray
    suspend fun originalRange(id: String, start: Long, maxLength: Int = PrivateHubClient.CHUNK_BYTES): PrivateRange

    /** The whole original in memory (ranged loop), refused above [maxTotal] bytes. */
    suspend fun original(id: String, maxTotal: Long = PrivateHubClient.MAX_ORIGINAL_IMAGE_BYTES): PrivateOriginal
}

/** Nothing here touches disk: bodies are read into memory, capped, and returned. */
class PrivateHubClient(private val baseUrl: HttpUrl, private val http: OkHttpClient) : PrivateAuthApi {

    // ---- auth --------------------------------------------------------------------------------------------------
    override suspend fun challenge(): PrivateChallenge = withContext(Dispatchers.IO) {
        http.newCall(post(path("challenge"), "{}")).await().use { resp ->
            val body = readCapped(resp, MAX_SMALL_JSON_BYTES).toString(Charsets.UTF_8)
            if (!resp.isSuccessful) throw errorFrom(resp, body)
            val parsed = json.decodeFromString(ChallengeBody.serializer(), body)
            if (!NONCE.matches(parsed.nonce)) throw ProtocolException("Malformed challenge")
            PrivateChallenge(parsed.nonce)
        }
    }

    override suspend fun openSession(challenge: PrivateChallenge, signatureDer: ByteArray): PrivateSessionGrant =
        withContext(Dispatchers.IO) {
            val payload = json.encodeToString(
                SessionOpenBody.serializer(),
                SessionOpenBody(challenge.nonce, java.util.Base64.getEncoder().encodeToString(signatureDer)),
            )
            http.newCall(post(path("session"), payload)).await().use { resp ->
                val body = readCapped(resp, MAX_SMALL_JSON_BYTES).toString(Charsets.UTF_8)
                if (!resp.isSuccessful) throw denialOrError(resp, body)
                val parsed = json.decodeFromString(SessionBody.serializer(), body)
                if (!TOKEN.matches(parsed.session)) throw ProtocolException("Malformed session")
                if (parsed.scope != "synthetic" && parsed.scope != "all") throw ProtocolException("Unknown scope")
                PrivateSessionGrant(parsed.session, parsed.scope, parsed.idleTimeoutS.coerceIn(1, 300))
            }
        }

    override suspend fun closeSession(grant: PrivateSessionGrant) {
        val token = grant.token
        grant.revoke()
        runCatching {
            withContext(Dispatchers.IO) {
                val req = Request.Builder().url(path("session"))
                    .header(SESSION_HEADER, token)
                    .cacheControl(NO_STORE)
                    .delete()
                    .build()
                http.newCall(req).await().close()
            }
        }
    }

    /** The only way to reach private content: a grant from [openSession]. */
    fun content(grant: PrivateSessionGrant, onDenied: (PrivateDenial) -> Unit = {}): PrivateContentApi =
        Content(grant, onDenied)

    private inner class Content(
        private val grant: PrivateSessionGrant,
        private val onDenied: (PrivateDenial) -> Unit,
    ) : PrivateContentApi {

        override suspend fun assets(offset: Int, limit: Int): PrivateAssetPage {
            require(offset >= 0) { "offset must be >= 0" }
            val url = assetsUrl().newBuilder()
                .addQueryParameter("offset", offset.toString())
                .addQueryParameter("limit", limit.coerceIn(1, MAX_PRIVATE_LIMIT).toString())
                .build()
            return call(get(url)) { resp ->
                val body = readCapped(resp, MAX_PRIVATE_JSON_BYTES).toString(Charsets.UTF_8)
                if (!resp.isSuccessful) throw fail(resp, body)
                HubJson.decodeFromString(PrivateAssetPage.serializer(), body)
            }
        }

        override suspend fun thumb(id: String): ByteArray = image(assetUrl(id, "thumb"), MAX_PRIVATE_THUMB_BYTES)

        override suspend fun preview(id: String): ByteArray = image(assetUrl(id, "preview"), MAX_PRIVATE_PREVIEW_BYTES)

        override suspend fun originalRange(id: String, start: Long, maxLength: Int): PrivateRange {
            require(start >= 0) { "start must be >= 0" }
            val len = maxLength.coerceIn(1, CHUNK_BYTES)
            val req = get(assetUrl(id, "original")).newBuilder()
                .header("Range", "bytes=$start-${start + len - 1}")
                .build()
            return call(req) { resp ->
                if (resp.code == 416) throw ProtocolException("Range outside the original")
                if (resp.code != 206) {
                    throw fail(resp, if (resp.isSuccessful) "" else readCapped(resp, MAX_ERROR_BYTES).toString(Charsets.UTF_8))
                }
                val range = ContentRange.parse(resp.header("Content-Range"))
                    ?: throw ProtocolException("Missing Content-Range")
                if (range.start != start || range.end - range.start + 1 > len) throw ProtocolException("Unexpected range")
                val type = resp.body?.contentType()?.let { "${it.type}/${it.subtype}" }
                    ?: throw ProtocolException("Missing content type")
                if (type !in ORIGINAL_TYPES) throw ProtocolException("Unexpected private content type")
                val bytes = readCapped(resp, len.toLong())
                if (bytes.size.toLong() != range.end - range.start + 1) throw ProtocolException("Short range")
                PrivateRange(start, bytes, range.total, type, type.startsWith("video/"))
            }
        }

        override suspend fun original(id: String, maxTotal: Long): PrivateOriginal {
            val first = originalRange(id, 0)
            if (first.total > maxTotal || first.total > Int.MAX_VALUE) throw ProtocolException("Original too large")
            val out = ByteArray(first.total.toInt())
            first.bytes.copyInto(out, 0)
            var pos = first.bytes.size.toLong()
            first.bytes.fill(0)
            while (pos < first.total) {
                val next = originalRange(id, pos)
                if (next.total != first.total || next.contentType != first.contentType) {
                    out.fill(0)
                    throw ProtocolException("Original changed while loading")
                }
                next.bytes.copyInto(out, pos.toInt())
                pos += next.bytes.size
                next.bytes.fill(0)
            }
            return PrivateOriginal(out, first.contentType, first.isVideo)
        }

        private suspend fun image(url: HttpUrl, max: Long): ByteArray = call(get(url)) { resp ->
            if (!resp.isSuccessful) throw fail(resp, readCapped(resp, MAX_ERROR_BYTES).toString(Charsets.UTF_8))
            val type = resp.body?.contentType()
            if (type == null || type.type != "image") throw ProtocolException("Unexpected private content type")
            val bytes = readCapped(resp, max)
            if (bytes.isEmpty()) throw ProtocolException("Empty hub response")
            bytes
        }

        private fun get(url: HttpUrl): Request = Request.Builder()
            .url(url)
            .header(SESSION_HEADER, grant.token)
            .cacheControl(NO_STORE)
            .get()
            .build()

        private suspend fun <T> call(req: Request, block: (Response) -> T): T {
            if (grant.revoked) throw PrivateDeniedException(PrivateDenial.SESSION_ENDED)
            return withContext(Dispatchers.IO) { http.newCall(req).await().use(block) }
        }

        private fun fail(resp: Response, body: String): Exception {
            val e = denialOrError(resp, body)
            if (e is PrivateDeniedException) {
                grant.revoke()
                onDenied(e.denial)
            }
            return e
        }
    }

    // ---- helpers -----------------------------------------------------------------------------------------------
    private fun path(last: String): HttpUrl = baseUrl.newBuilder().encodedPath("/")
        .addPathSegment("api").addPathSegment("v1").addPathSegment("private").addPathSegment(last)
        .build()

    private fun assetsUrl(): HttpUrl = path("assets")

    private fun assetUrl(id: String, kind: String): HttpUrl = assetsUrl().newBuilder()
        .addPathSegment(PrivateIds.require(id))
        .addPathSegment(kind)
        .build()

    private fun post(url: HttpUrl, jsonBody: String): Request = Request.Builder()
        .url(url)
        .cacheControl(NO_STORE)
        .post(jsonBody.toRequestBody(JSON))
        .build()

    private fun denialOrError(resp: Response, body: String): Exception {
        val env = runCatching { HubJson.decodeFromString(ErrorEnvelope.serializer(), body) }.getOrNull()
        val code = env?.error?.code ?: "http_${resp.code}"
        denialOf(resp.code, code)?.let { return PrivateDeniedException(it) }
        return HubHttpException(
            status = resp.code,
            code = code,
            message = env?.error?.message ?: resp.message,
            retryAfterSeconds = resp.header("Retry-After")?.trim()?.toLongOrNull(),
        )
    }

    private fun errorFrom(resp: Response, body: String): HubHttpException {
        val env = runCatching { HubJson.decodeFromString(ErrorEnvelope.serializer(), body) }.getOrNull()
        return HubHttpException(
            status = resp.code,
            code = env?.error?.code ?: "http_${resp.code}",
            message = env?.error?.message ?: resp.message,
            retryAfterSeconds = resp.header("Retry-After")?.trim()?.toLongOrNull(),
        )
    }

    /** The whole body in memory, never more than [max] bytes. */
    private fun readCapped(resp: Response, max: Long): ByteArray {
        val body = resp.body ?: return ByteArray(0)
        if (body.contentLength() > max) throw ProtocolException("Hub response too large")
        val source = body.source()
        source.request(max + 1)
        if (source.buffer.size > max) throw ProtocolException("Hub response too large")
        return source.buffer.readByteArray()
    }

    internal data class ContentRange(val start: Long, val end: Long, val total: Long) {
        companion object {
            private val RE = Regex("^bytes (\\d{1,15})-(\\d{1,15})/(\\d{1,15})$")
            fun parse(value: String?): ContentRange? {
                val m = RE.matchEntire(value?.trim() ?: return null) ?: return null
                val (s, e, t) = m.destructured
                val r = ContentRange(s.toLong(), e.toLong(), t.toLong())
                return r.takeIf { it.start <= it.end && it.end < it.total }
            }
        }
    }

    companion object {
        const val SESSION_HEADER = "X-CB-Private-Session"
        /** §5a: `limit` ≤ 500. */
        const val MAX_PRIVATE_LIMIT = 500
        const val MAX_PRIVATE_JSON_BYTES = 1L * 1024 * 1024
        const val MAX_PRIVATE_THUMB_BYTES = 2L * 1024 * 1024
        /** The hub caps connector bodies at 8 MiB. */
        const val MAX_PRIVATE_PREVIEW_BYTES = 8L * 1024 * 1024
        /** `CB_PRIVATE_CHUNK_BYTES` default; the hub never serves more per request. */
        const val CHUNK_BYTES = 4 * 1024 * 1024
        /** Full-resolution stills are held in memory only; anything larger falls back to the preview. */
        const val MAX_ORIGINAL_IMAGE_BYTES = 96L * 1024 * 1024
        private const val MAX_SMALL_JSON_BYTES = 16L * 1024
        private const val MAX_ERROR_BYTES = 64L * 1024
        private val NONCE = Regex("^[A-Za-z0-9_-]{43}$")
        private val TOKEN = Regex("^[A-Za-z0-9_-]{43}$")
        private val JSON = "application/json".toMediaType()
        private val NO_STORE = CacheControl.Builder().noStore().noCache().build()
        private val json = Json { ignoreUnknownKeys = true }
        val ORIGINAL_TYPES = setOf(
            "image/jpeg", "image/heic", "image/heif", "image/png",
            "video/quicktime", "video/mp4", "video/x-m4v",
        )

        /** Status/code pairs that end private access (§5a "Deny and drop"). */
        fun denialOf(status: Int, code: String): PrivateDenial? = when {
            status == 401 -> PrivateDenial.SESSION_ENDED
            status == 423 -> PrivateDenial.VISIBILITY_UNVERIFIED
            status == 503 && code == "connector_offline" -> PrivateDenial.MAC_OFFLINE
            status == 403 && code == PRIVATE_KEY_REQUIRED -> PrivateDenial.REPAIR_REQUIRED
            status == 403 -> PrivateDenial.FORBIDDEN
            else -> null
        }
    }
}
