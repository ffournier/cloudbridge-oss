// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.network

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool
import okhttp3.ConnectionSpec
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.NoRouteToHostException
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory
import javax.net.ssl.SSLException
import javax.net.ssl.X509TrustManager

/** A physical (non-VPN) network on which the hub may be reachable directly. */
class DirectCandidate(
    /** Stable for as long as the same network is up (Android: the Network's handle). */
    val id: String,
    /** "Wi-Fi" or "Ethernet". */
    val label: String,
    /** Creates sockets bound to this network. */
    val socketFactory: SocketFactory,
)

/** What the platform knows about the current networks (Android: ConnectivityManager callbacks). */
interface PathEnvironment {
    fun direct(): DirectCandidate?
    fun defaultIsVpn(): Boolean
}

fun interface PathProber {
    /** [socketFactory] null = the default route. */
    suspend fun probe(socketFactory: SocketFactory?, timeoutMs: Long): ProbeOutcome
}

/**
 * The socket factory installed on the single pinned OkHttp client. Every new connection asks [current] which
 * network to use, so a route change needs no new client (Coil and Media3 keep their reference); the selector evicts
 * the idle pooled connections when the route changes.
 */
class PathSocketFactory(private val current: () -> SocketFactory) : SocketFactory() {
    override fun createSocket(): Socket = current().createSocket()
    override fun createSocket(host: String?, port: Int): Socket = current().createSocket(host, port)
    override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket =
        current().createSocket(host, port, localHost, localPort)
    override fun createSocket(host: InetAddress?, port: Int): Socket = current().createSocket(host, port)
    override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket =
        current().createSocket(address, port, localAddress, localPort)
}

/**
 * Chooses how the app reaches the hub (docs/NETWORKING.md): directly over the Wi-Fi/Ethernet network when the hub
 * answers there, else over the default route (Twingate when its VPN is up). Decisions follow [PathPolicy].
 *
 * Re-probes on network changes (debounced), on transport failures reported by [RouteFailureInterceptor], and on the
 * policy's timer while on the fallback, so the app returns to the LAN by itself.
 */
class HubPathSelector(
    private val env: PathEnvironment,
    private val scope: CoroutineScope,
    private val nowMs: () -> Long,
    private val defaultFactory: SocketFactory = SocketFactory.getDefault(),
    private val eventDebounceMs: Long = 1_000L,
) {
    private val _status = MutableStateFlow<HubPathStatus>(HubPathStatus.Checking)
    val status: StateFlow<HubPathStatus> = _status.asStateFlow()

    @Volatile private var directFactory: SocketFactory? = null
    @Volatile private var directId: String? = null
    @Volatile private var prober: PathProber? = null
    @Volatile private var lastEvaluationEndMs = Long.MIN_VALUE / 2
    @Volatile private var currentHubKey: String? = null
    @Volatile private var resetPending = false
    private val evaluationsInFlight = java.util.concurrent.atomic.AtomicInteger()

    /** Install on the pinned client: sockets go to the selected network. */
    val socketFactory: SocketFactory = PathSocketFactory { directFactory ?: defaultFactory }

    private val routeListeners = CopyOnWriteArrayList<() -> Unit>()
    private val mutex = Mutex()
    private val lock = Any()
    private var state = PathDecisionState() // guarded by mutex
    private var pendingTrigger: PathTrigger? = null // guarded by lock
    private var eventTimer: Job? = null // guarded by lock
    private var periodicTimer: Job? = null // guarded by lock

    /** Called (off the main thread) whenever new connections start using a different network. */
    fun addRouteListener(listener: () -> Unit) {
        routeListeners += listener
    }

    fun removeRouteListener(listener: () -> Unit) {
        routeListeners -= listener
    }

    /**
     * Paired: probe with [p]. [hubKey] identifies the hub (address + CA pin): pairing with a different hub resets the
     * selection and stops using the direct network until the new hub has been probed (review L7). The same key
     * again (the session rebuilt for the same credentials) keeps the current selection. Unpaired (null): default
     * route, nothing probed.
     */
    fun setProber(p: PathProber?, hubKey: String? = null) {
        if (p != null) {
            if (hubKey != currentHubKey) {
                currentHubKey = hubKey
                resetPending = true
                setDirect(null)
                _status.value = HubPathStatus.Checking
            }
            prober = p
            request(PathTrigger.START, 0)
            return
        }
        prober = null
        currentHubKey = null
        synchronized(lock) {
            eventTimer?.cancel()
            periodicTimer?.cancel()
            pendingTrigger = null
        }
        scope.launch {
            mutex.withLock { state = PathDecisionState() }
            setDirect(null)
            _status.value = HubPathStatus.Checking
        }
    }

    fun onNetworkChanged() {
        // The network the direct path is bound to may be gone: stop using it at once, re-probe after the debounce.
        val id = directId
        if (id != null && env.direct()?.id != id) setDirect(null)
        request(PathTrigger.NETWORK_CHANGE, eventDebounceMs)
    }

    /**
     * A request failed on the transport. Ignored while an evaluation is queued or running, and within
     * [FAILURE_MIN_GAP_MS] after one ends (review M3): that evaluation already reflects the current network, and a
     * burst of failures (thumbnails, an upload) must not queue evaluations behind a slow one.
     */
    fun onTransportFailure() {
        if (prober == null || evaluationsInFlight.get() > 0 || nowMs() - lastEvaluationEndMs < FAILURE_MIN_GAP_MS) return
        request(PathTrigger.REQUEST_FAILURE, 0)
    }

    private fun launchEvaluation(trigger: PathTrigger) {
        evaluationsInFlight.incrementAndGet()
        scope.launch {
            try {
                evaluate(trigger)
            } finally {
                evaluationsInFlight.decrementAndGet()
            }
        }
    }

    private fun request(trigger: PathTrigger, delayMs: Long) {
        synchronized(lock) {
            if (trigger == PathTrigger.PERIODIC) {
                periodicTimer?.cancel()
                periodicTimer = scope.launch {
                    delay(delayMs)
                    launchEvaluation(PathTrigger.PERIODIC)
                }
            } else {
                pendingTrigger = pendingTrigger?.let { if (it.rank >= trigger.rank) it else trigger } ?: trigger
                eventTimer?.cancel()
                periodicTimer?.cancel()
                eventTimer = scope.launch {
                    delay(delayMs)
                    val t = synchronized(lock) { pendingTrigger.also { pendingTrigger = null } } ?: return@launch
                    // A failure-only trigger that lost the race with another evaluation is dropped (review M3).
                    if (t == PathTrigger.REQUEST_FAILURE && evaluationsInFlight.get() > 0) return@launch
                    launchEvaluation(t)
                }
            }
        }
    }

    /** One evaluation; serialized. Public for tests. */
    suspend fun evaluate(trigger: PathTrigger) = mutex.withLock {
        val p = prober ?: return@withLock
        if (resetPending) {
            resetPending = false
            state = PathDecisionState()
        }
        val candidate = env.direct()
        val direct = if (candidate == null) ProbeOutcome.NOT_AVAILABLE else p.probe(candidate.socketFactory, PathPolicy.PROBE_TIMEOUT_MS)
        val fallback = if (PathPolicy.needsFallbackProbe(state, direct, trigger)) {
            p.probe(null, PathPolicy.FALLBACK_PROBE_TIMEOUT_MS)
        } else {
            null
        }
        if (prober !== p) return@withLock // unpaired or re-paired meanwhile
        val now = nowMs()
        state = PathPolicy.decide(state, trigger, direct, fallback, now)
        setDirect(if (state.route == RouteKind.DIRECT) candidate else null)
        _status.value = HubPathStatus.of(state, candidate?.label, env.defaultIsVpn())
        lastEvaluationEndMs = nowMs()
        PathPolicy.nextProbeDelayMs(state, now)?.let { request(PathTrigger.PERIODIC, it) }
    }

    private fun setDirect(candidate: DirectCandidate?) {
        val changed = synchronized(lock) {
            val before = directId
            directFactory = candidate?.socketFactory
            directId = candidate?.id
            before != directId
        }
        if (changed) routeListeners.forEach { runCatching { it() } }
    }

    private companion object {
        const val FAILURE_MIN_GAP_MS = 2_000L
    }
}

/**
 * Reports transport failures (connect refused/timeout, no route, reset, TLS failure) to the selector so it re-probes.
 * Never swallows or changes the error.
 */
class RouteFailureInterceptor(private val onFailure: () -> Unit) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response = try {
        chain.proceed(chain.request())
    } catch (e: IOException) {
        if (isTransportFailure(e)) runCatching(onFailure)
        throw e
    }

    companion object {
        fun isTransportFailure(e: IOException): Boolean = e is ConnectException || e is NoRouteToHostException ||
            e is SocketException || e is SSLException ||
            (e is InterruptedIOException && e.message != "Canceled") // includes SocketTimeoutException
    }
}

/**
 * Pinned-TLS `GET /healthz` (unauthenticated; no token is attached by this client). Trust is the same pinned CA
 * and hostname verification as the API client, so a foreign host that happens to use the hub's address on another
 * network fails the probe. Each probe uses its own pool, so no connection is reused across paths.
 */
class PinnedHealthProber(
    private val endpoint: HubEndpoint,
    private val trustManager: X509TrustManager,
    /** Why a probe did not return OK (the error, or the HTTP status). Diagnostics only; it never changes the outcome. */
    private val onNotOk: (String) -> Unit = {},
) : PathProber {
    private val sslSocketFactory = CaPinning.sslContextFor(trustManager).socketFactory

    override suspend fun probe(socketFactory: SocketFactory?, timeoutMs: Long): ProbeOutcome = withContext(Dispatchers.IO) {
        val client = OkHttpClient.Builder()
            .sslSocketFactory(sslSocketFactory, trustManager)
            .connectionSpecs(listOf(ConnectionSpec.RESTRICTED_TLS, ConnectionSpec.MODERN_TLS))
            .apply { if (socketFactory != null) socketFactory(socketFactory) }
            .connectionPool(ConnectionPool(0, 1, TimeUnit.MILLISECONDS))
            .retryOnConnectionFailure(false)
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .callTimeout(timeoutMs + 1_000, TimeUnit.MILLISECONDS)
            .build()
        val request = Request.Builder()
            .url(endpoint.baseUrl.newBuilder().encodedPath("/healthz").build())
            .header("Connection", "close")
            .build()
        try {
            client.newCall(request).execute().use { r ->
                val body = r.body?.source()?.let { it.request(64); it.buffer.snapshot().utf8() }.orEmpty()
                if (r.code == 200 && body.contains("\"ok\"")) {
                    ProbeOutcome.OK
                } else {
                    runCatching { onNotOk("HTTP ${r.code}, ${body.length} body bytes") }
                    ProbeOutcome.FAILED
                }
            }
        } catch (e: IOException) {
            runCatching { onNotOk(e.toString() + e.suppressed.joinToString("") { "; suppressed $it" }) }
            if (isBindDenied(e)) ProbeOutcome.BIND_DENIED else ProbeOutcome.FAILED
        } catch (e: SecurityException) {
            runCatching { onNotOk(e.toString()) }
            ProbeOutcome.BIND_DENIED
        } finally {
            client.connectionPool.evictAll()
        }
    }

    companion object {
        /** Android: "Binding socket to network N failed: EPERM (Operation not permitted)" when the VPN forbids bypass. */
        fun isBindDenied(e: Throwable): Boolean =
            generateSequence(e) { it.cause }.take(5).any { t ->
                val m = t.message.orEmpty()
                m.contains("EPERM") || (m.contains("Binding socket to network") && m.contains("not permitted", ignoreCase = true))
            }
    }
}
