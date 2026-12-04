// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.data

import app.cloudbridge.android.core.network.CaBootstrap
import app.cloudbridge.android.core.network.CaPinning
import app.cloudbridge.android.core.network.HubAssetEvents
import app.cloudbridge.android.core.network.findTlsFailure
import app.cloudbridge.android.core.network.HubPathSelector
import app.cloudbridge.android.core.network.PinnedHealthProber
import app.cloudbridge.android.core.network.HubApi
import app.cloudbridge.android.core.network.HubApiClient
import app.cloudbridge.android.core.network.HubClientFactory
import app.cloudbridge.android.core.network.HubEndpoint
import app.cloudbridge.android.core.network.HubHttpException
import app.cloudbridge.android.core.network.PairingInfo
import app.cloudbridge.android.core.network.model.PairRequest
import app.cloudbridge.android.core.security.CredentialStore
import app.cloudbridge.android.core.security.HubCredentials
import app.cloudbridge.android.core.security.PairingKeySlot
import app.cloudbridge.android.core.security.PendingStepUpKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import okhttp3.OkHttpClient
import java.util.Base64

/** A live, pinned connection to the paired hub. */
class HubConnection(
    val credentials: HubCredentials,
    val http: OkHttpClient,
    val api: HubApi,
)

sealed interface SessionState {
    data object Unpaired : SessionState
    data class Paired(val connection: HubConnection) : SessionState
    /** Stored credentials exist but the stored CA no longer matches its pin (tampering or corruption). */
    data class Invalid(val reason: String) : SessionState
}

class NotPairedException : IllegalStateException("This device is not paired with a CloudBridge hub")

/**
 * Owns the single pinned OkHttp client derived from the encrypted credentials. Everything that talks to the hub
 * (API, Coil, Media3, the backup worker) goes through [state].
 */
class HubSession(
    private val credentialStore: CredentialStore,
    scope: CoroutineScope,
    /** §5b: 404/423 observer installed on the pinned client, so API, Coil and Media3 all report. */
    private val events: HubAssetEvents? = null,
    /** Direct LAN vs default route (Twingate) selection, docs/NETWORKING.md. null = always the default route. */
    private val paths: HubPathSelector? = null,
) {
    init {
        // New connections must use the newly selected network: drop idle pooled ones (in-flight calls finish, and
        // an interrupted upload resumes from the hub's received_bytes).
        paths?.addRouteListener { connection?.http?.connectionPool?.evictAll() }
    }

    val state: StateFlow<SessionState> = credentialStore.credentials
        .map { creds -> build(creds) }
        .stateIn(scope, SharingStarted.Eagerly, build(credentialStore.current))

    val connection: HubConnection? get() = (state.value as? SessionState.Paired)?.connection
    val api: HubApi? get() = connection?.api

    fun requireApi(): HubApi = api ?: throw NotPairedException()

    private fun build(creds: HubCredentials?): SessionState {
        if (creds == null) {
            paths?.setProber(null)
            return SessionState.Unpaired
        }
        return try {
            val der = Base64.getDecoder().decode(creds.caDerBase64)
            val endpoint = HubEndpoint(creds.host, creds.port)
            val token = creds.token
            val http = HubClientFactory.pinnedClient(endpoint, der, creds.caFingerprint, events, paths) { token }
            // The hub identity (address + CA pin): a different hub resets the path selection (review L7).
            paths?.setProber(
                PinnedHealthProber(endpoint, CaPinning.pinnedTrustManager(der, creds.caFingerprint)),
                hubKey = "${creds.host}:${creds.port}/${creds.caFingerprint}",
            )
            SessionState.Paired(HubConnection(creds, http, HubApiClient(endpoint.baseUrl, http)))
        } catch (e: Exception) {
            paths?.setProber(null)
            SessionState.Invalid(e.message ?: "Stored hub certificate is invalid")
        }
    }
}

sealed class PairingFailure(message: String) : Exception(message) {
    class CodeRejected : PairingFailure("The code was wrong or has expired. Generate a new one on the hub.")
    class RateLimited(val retryAfterSeconds: Long?) : PairingFailure("Too many attempts. Wait a minute and try again.")
    class WrongRole(role: String) : PairingFailure("This code is for a \"$role\" client, not a phone.")
    class CertificateMismatch : PairingFailure(
        "The hub's certificate does not match the fingerprint in the code. Pairing was stopped.",
    )
    class Unreachable(cause: Throwable) : PairingFailure("Could not reach the hub: ${cause.message ?: cause.javaClass.simpleName}")
    class Server(status: Int, msg: String) : PairingFailure("The hub refused pairing ($status): $msg")
    /** A second pairing was started while one is still running; it is refused, never run in parallel. */
    class InProgress : PairingFailure("Pairing is already in progress.")
    /** The hub accepted the pairing but this phone couldn't keep its confirmation key: nothing was saved. */
    class KeyNotSaved : PairingFailure(
        "This phone couldn't save its confirmation key, so pairing was not completed. Generate a new code on the hub and pair again.",
    )
}

/** Pairing flow: pin the CA, then exchange the one-time code for a device token, then store it encrypted. */
class PairingRepository(
    private val credentialStore: CredentialStore,
    private val clock: () -> Long = System::currentTimeMillis,
    /**
     * §5b step-up: generates a Keystore key for THIS attempt, or null/throws if the phone can't hold a
     * user-authenticated key (no secure lock screen). Without it, relaxing the policy is impossible (tightening works).
     */
    private val stepUpGenerate: () -> PendingStepUpKey? = { null },
    /**
     * NEW-6: the hub accepted the pairing; make exactly this attempt's key active. Returns false (or throws) if it
     * couldn't: the pairing then FAILS ([PairingFailure.KeyNotSaved]) and no credentials are saved, so the phone
     * never holds a token whose registered key it doesn't have.
     */
    private val stepUpCommit: (key: PendingStepUpKey) -> Boolean = { true },
    /** Any failure: delete only this attempt's key (the previous active key stays). */
    private val stepUpDiscard: (key: PendingStepUpKey) -> Unit = {},
    /** Final review L6: paired, but no key could be created: delete any old key so `hasKey()` stays accurate. */
    private val onPairedWithoutStepUp: () -> Unit = {},
    /**
     * The build type's extra pairing key (release and beta builds: the Hidden album's biometric-only key, sent as
     * `private_gallery_public_key`); null in debug builds. It is optional: if it can't be generated or committed the
     * pairing still succeeds without it, and any key the slot held from an earlier pairing is deleted (the hub binds
     * it to a client id that no longer exists on this phone).
     */
    private val extraKey: PairingKeySlot? = null,
) {
    /**
     * Regression: two pairings ran concurrently with the same one-time code (201 + 401 in the same
     * second) and the failing one destroyed the successful one's step-up key. Only one pairing may run at a time;
     * a second concurrent call is refused with [PairingFailure.InProgress].
     */
    private val pairingLock = Mutex()

    // Runs entirely on Dispatchers.IO: besides the HTTP calls, evictAll() in the finally block closes TLS sockets
    // (close_notify is network I/O). On device this threw NetworkOnMainThreadException from `finally`, masking a
    // pairing the hub had already accepted.
    suspend fun pair(info: PairingInfo, clientName: String, appVersion: String): HubCredentials {
        if (!pairingLock.tryLock()) throw PairingFailure.InProgress()
        try {
            return withContext(Dispatchers.IO) { pairOnIo(info, clientName, appVersion) }
        } finally {
            pairingLock.unlock()
        }
    }

    /** Credentials are saved only after the step-up key is committed, so a token never exists without its key. */
    private suspend fun pairOnIo(info: PairingInfo, clientName: String, appVersion: String): HubCredentials {
        var stepUp: PendingStepUpKey? = null
        var committed = false
        var extra: PendingStepUpKey? = null
        var extraDone = false
        try {
            val creds = pairSteps(info, clientName, appVersion, { stepUp = it }, { extra = it })
            val key = stepUp
            if (key != null) {
                if (!runCatching { stepUpCommit(key) }.getOrDefault(false)) throw PairingFailure.KeyNotSaved()
                committed = true
            } else {
                runCatching { onPairedWithoutStepUp() }
            }
            extraKey?.let { slot ->
                val pending = extra
                val kept = pending != null && runCatching { slot.commit(pending) }.getOrDefault(false)
                // No key, or it couldn't be kept: nothing stale may remain (this also deletes `pending`).
                if (!kept) runCatching { slot.delete() }
                extraDone = true
            }
            credentialStore.save(creds)
            return creds
        } finally {
            val key = stepUp
            if (key != null && !committed) runCatching { stepUpDiscard(key) }
            val pending = extra
            if (pending != null && !extraDone) runCatching { extraKey?.discard(pending) }
        }
    }

    private suspend fun pairSteps(
        info: PairingInfo,
        clientName: String,
        appVersion: String,
        generated: (PendingStepUpKey) -> Unit,
        generatedExtra: (PendingStepUpKey) -> Unit,
    ): HubCredentials {
        val endpoint = HubEndpoint(info.host, info.port)
        val der = try {
            CaBootstrap.fetchVerifiedCa(endpoint.baseUrl, info.caFingerprint)
        } catch (e: java.security.cert.CertificateException) {
            throw PairingFailure.CertificateMismatch()
        } catch (e: javax.net.ssl.SSLException) {
            throw PairingFailure.CertificateMismatch()
        } catch (e: HubHttpException) {
            throw PairingFailure.Server(e.status, e.message)
        } catch (e: java.io.IOException) {
            // A certificate failure on one address of the host may surface as "connection refused" on another.
            throw if (e.findTlsFailure() != null) PairingFailure.CertificateMismatch() else PairingFailure.Unreachable(e)
        }
        val http = HubClientFactory.pinnedClient(endpoint, der, info.caFingerprint) { null }
        val api = HubApiClient(endpoint.baseUrl, http)
        val stepUp = runCatching { stepUpGenerate() }.getOrNull()?.also(generated)
        val extra = extraKey?.let { slot -> runCatching { slot.generatePending() }.getOrNull() }?.also(generatedExtra)
        val response = try {
            api.pair(
                PairRequest(
                    code = info.code,
                    clientName = clientName,
                    platform = "android",
                    appVersion = appVersion,
                    stepUpPublicKey = stepUp?.let { Base64.getEncoder().encodeToString(it.publicKeyDer) },
                    extraPublicKey = extra?.let { Base64.getEncoder().encodeToString(it.publicKeyDer) },
                ),
            )
        } catch (e: HubHttpException) {
            throw when (e.status) {
                401 -> PairingFailure.CodeRejected()
                429 -> PairingFailure.RateLimited(e.retryAfterSeconds)
                else -> PairingFailure.Server(e.status, e.message)
            }
        } catch (e: javax.net.ssl.SSLException) {
            throw PairingFailure.CertificateMismatch()
        } catch (e: java.io.IOException) {
            throw if (e.findTlsFailure() != null) PairingFailure.CertificateMismatch() else PairingFailure.Unreachable(e)
        } finally {
            http.connectionPool.evictAll()
        }
        if (response.role != "device") throw PairingFailure.WrongRole(response.role)
        val creds = HubCredentials(
            host = info.host,
            port = info.port,
            caFingerprint = info.caFingerprint,
            caDerBase64 = Base64.getEncoder().encodeToString(der),
            clientId = response.clientId,
            token = response.token,
            pairedAtEpochMs = clock(),
        )
        return creds // saved by pairOnIo once the step-up key is committed
    }
}
