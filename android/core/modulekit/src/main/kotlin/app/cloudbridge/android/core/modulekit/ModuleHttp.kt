// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.modulekit

import app.cloudbridge.android.core.network.HubHttpException
import app.cloudbridge.android.core.network.HubIds
import app.cloudbridge.android.core.network.HubJson
import app.cloudbridge.android.core.network.await
import app.cloudbridge.android.core.network.model.ErrorEnvelope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import okhttp3.CacheControl
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.net.ProtocolException

/** A raw answer: status code plus the (size-capped) body text. */
data class ModuleAnswer(val status: Int, val body: String)

/**
 * Minimal client for one module's namespaced routes, `/api/v1/m/<module>/…` (docs/MODULES.md §3), over the app's
 * single pinned OkHttp client (CA pinning, path selection and the bearer token are already installed on [http]).
 *
 * Responses are never cached on disk (`no-store`): module content stays in memory on the phone
 * (docs/modules/APPLE_MODULES.md §1.4).
 */
class ModuleHttp(
    private val baseUrl: HttpUrl,
    private val http: OkHttpClient,
    private val json: Json = HubJson,
) {
    private val jsonType = "application/json; charset=utf-8".toMediaType()

    /** `/api/v1/m/<module>/<segments…>`. Every segment must be a hub-safe id (`[A-Za-z0-9_-]{1,64}`). */
    fun url(module: String, vararg segments: String, query: Map<String, String?> = emptyMap()): HttpUrl {
        val b = baseUrl.newBuilder().encodedPath("/")
            .addPathSegment("api").addPathSegment("v1").addPathSegment("m")
            .addPathSegment(HubIds.require(module))
        segments.forEach { b.addPathSegment(HubIds.require(it)) }
        query.forEach { (k, v) -> if (v != null) b.addQueryParameter(k, v) }
        return b.build()
    }

    /** GET and decode; any non-2xx becomes a [HubHttpException] with the hub's error code. */
    suspend fun <T> get(url: HttpUrl, serializer: KSerializer<T>): T {
        val answer = execute(Request.Builder().url(url).cacheControl(CacheControl.Builder().noStore().build()).get().build())
        if (answer.status !in 200..299) throw errorFrom(answer)
        return json.decodeFromString(serializer, answer.body)
    }

    /** POST an empty JSON object; returns the raw answer so callers can map 202/409/503 themselves. */
    suspend fun postEmpty(url: HttpUrl): ModuleAnswer =
        execute(Request.Builder().url(url).post("{}".toRequestBody(jsonType)).build())

    fun errorFrom(answer: ModuleAnswer): HubHttpException {
        val env = runCatching { json.decodeFromString(ErrorEnvelope.serializer(), answer.body) }.getOrNull()
        return HubHttpException(
            status = answer.status,
            code = env?.error?.code ?: "http_${answer.status}",
            message = env?.error?.message ?: "HTTP ${answer.status}",
            retryAfterSeconds = null,
        )
    }

    fun <T> decode(serializer: KSerializer<T>, body: String): T = json.decodeFromString(serializer, body)

    private suspend fun execute(request: Request): ModuleAnswer = withContext(Dispatchers.IO) {
        http.newCall(request).await().use { resp -> ModuleAnswer(resp.code, readCapped(resp)) }
    }

    private fun readCapped(resp: Response): String {
        val body = resp.body ?: return ""
        if (body.contentLength() > MAX_BODY_BYTES) throw ProtocolException("Hub response too large")
        val source = body.source()
        source.request(MAX_BODY_BYTES + 1)
        if (source.buffer.size > MAX_BODY_BYTES) throw ProtocolException("Hub response too large")
        return source.buffer.readUtf8()
    }

    companion object {
        /** A full calendar month with 5000 events is well under this. */
        const val MAX_BODY_BYTES = 16L * 1024 * 1024
    }
}
