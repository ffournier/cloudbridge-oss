// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.network

import okhttp3.ConnectionSpec
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import java.util.concurrent.TimeUnit

/** Where the hub lives. */
data class HubEndpoint(val host: String, val port: Int) {
    val baseUrl: HttpUrl
        get() = HttpUrl.Builder().scheme("https").host(host).port(port).build()
}

/**
 * Adds `Authorization: Bearer` to authenticated endpoints of the configured hub only. The three public endpoints
 * (`/healthz`, `/api/v1/ca`, `/api/v1/pair`) never receive the token, and neither does any other host.
 */
class BearerAuthInterceptor(
    hubHost: String,
    private val hubPort: Int,
    private val tokenProvider: () -> String?,
) : Interceptor {
    /** Canonical form as OkHttp reports it (matters for IPv6). */
    private val hubHost: String = HttpUrl.Builder().scheme("https").host(hubHost).build().host

    override fun intercept(chain: Interceptor.Chain): Response {
        val req = chain.request()
        val url = req.url
        val token = tokenProvider()
        if (token.isNullOrEmpty() || url.host != hubHost || url.port != hubPort || url.encodedPath in PUBLIC_PATHS) {
            return chain.proceed(req)
        }
        return chain.proceed(req.newBuilder().header("Authorization", "Bearer $token").build())
    }

    companion object {
        val PUBLIC_PATHS = setOf("/healthz", "/api/v1/ca", "/api/v1/pair")
    }
}

object HubClientFactory {

    /**
     * Builds the single OkHttp client used for API calls, Coil image loading and Media3 playback. TLS trusts only
     * the pinned CA; hostname verification uses OkHttp's default verifier.
     */
    fun pinnedClient(
        endpoint: HubEndpoint,
        caDer: ByteArray,
        caFingerprint: String,
        /** §5b: reports 404 on asset routes and any 423, for every user of this client. */
        events: HubAssetEvents? = null,
        /**
         * Network path selection (docs/NETWORKING.md): sockets are created on the selected network and transport
         * failures trigger a re-probe. TLS trust and hostname verification are unchanged. null = default route.
         */
        paths: HubPathSelector? = null,
        tokenProvider: () -> String?,
    ): OkHttpClient {
        val tm = CaPinning.pinnedTrustManager(caDer, caFingerprint)
        return OkHttpClient.Builder()
            .sslSocketFactory(CaPinning.sslContextFor(tm).socketFactory, tm)
            .connectionSpecs(listOf(ConnectionSpec.RESTRICTED_TLS, ConnectionSpec.MODERN_TLS))
            .apply {
                if (paths != null) {
                    socketFactory(paths.socketFactory)
                    addInterceptor(RouteFailureInterceptor(paths::onTransportFailure))
                }
            }
            .apply { if (events != null) addInterceptor(VisibilityInterceptor(events)) }
            .addInterceptor(BearerAuthInterceptor(endpoint.host, endpoint.port, tokenProvider))
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(120, TimeUnit.SECONDS)
            .build()
    }
}
