// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.network

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.X509TrustManager

/**
 * First contact with a hub, before the CA is known to the device.
 *
 * The device holds only the CA fingerprint (from the QR code). It downloads `GET /api/v1/ca` (no credentials are
 * sent on this connection), checks the PEM against the fingerprint, and then checks that the TLS chain the server
 * presented during that same handshake chains to the verified CA. If the server already includes the CA in its
 * chain, the chain is verified during the handshake itself. Any mismatch aborts pairing; nothing is trusted and
 * nothing is stored. After this, every connection uses [CaPinning.pinnedTrustManager] only.
 */
object CaBootstrap {

    suspend fun fetchVerifiedCa(baseUrl: HttpUrl, expectedFingerprint: String): ByteArray =
        withContext(Dispatchers.IO) {
            val tm = BootstrapTrustManager(expectedFingerprint)
            val client = OkHttpClient.Builder()
                .sslSocketFactory(CaPinning.sslContextFor(tm).socketFactory, tm)
                .followRedirects(false)
                .followSslRedirects(false)
                .retryOnConnectionFailure(false)
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .build()
            try {
                val request = Request.Builder().url(baseUrl.newBuilder().encodedPath("/api/v1/ca").build()).get().build()
                val pem = client.newCall(request).execute().use { resp ->
                    if (resp.code != 200) throw HubHttpException(resp.code, "ca_unavailable", "Hub did not return its CA", null)
                    val body = resp.body ?: throw CertificateException("Empty CA response")
                    if (body.contentLength() > MAX_PEM_BYTES) throw CertificateException("CA response too large")
                    val source = body.source()
                    source.request(MAX_PEM_BYTES + 1)
                    if (source.buffer.size > MAX_PEM_BYTES) throw CertificateException("CA response too large")
                    source.buffer.readUtf8()
                }
                val der = CaPinning.pemToDer(pem)
                CaPinning.requireFingerprint(der, expectedFingerprint)
                if (!tm.verifiedInHandshake) {
                    val chain = tm.capturedChain ?: throw CertificateException("No server chain captured")
                    CaPinning.pinnedTrustManager(der, expectedFingerprint).checkServerTrusted(chain, tm.capturedAuthType)
                }
                der
            } finally {
                client.connectionPool.evictAll()
                client.dispatcher.executorService.shutdown()
            }
        }

    private const val MAX_PEM_BYTES = 64L * 1024
}

/**
 * Used only for the single unauthenticated `GET /api/v1/ca` request in [CaBootstrap]. It records the server chain
 * so it can be verified against the downloaded CA; when the chain already contains the pinned CA it verifies it
 * immediately with a pinned PKIX trust manager.
 */
internal class BootstrapTrustManager(private val expectedFingerprint: String) : X509TrustManager {
    @Volatile var capturedChain: Array<X509Certificate>? = null
        private set
    @Volatile var capturedAuthType: String = "GENERIC"
        private set
    @Volatile var verifiedInHandshake: Boolean = false
        private set

    override fun checkServerTrusted(chain: Array<X509Certificate>?, authType: String?) {
        if (chain.isNullOrEmpty()) throw CertificateException("Empty server chain")
        capturedChain = chain.clone()
        capturedAuthType = authType ?: "GENERIC"
        val pinned = chain.firstOrNull { CaPinning.fingerprintMatches(it.encoded, expectedFingerprint) }
        if (pinned != null) {
            CaPinning.pinnedTrustManager(pinned.encoded, expectedFingerprint).checkServerTrusted(chain, authType)
            verifiedInHandshake = true
        }
        // Otherwise the chain is verified by CaBootstrap after the CA PEM is checked against the fingerprint.
    }

    override fun checkClientTrusted(chain: Array<X509Certificate>?, authType: String?) {
        throw CertificateException("Client certificates are not accepted")
    }

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}
