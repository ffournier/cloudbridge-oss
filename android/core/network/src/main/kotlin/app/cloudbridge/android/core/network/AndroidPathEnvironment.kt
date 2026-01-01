// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import java.util.concurrent.ConcurrentHashMap

/**
 * Android side of path selection (docs/NETWORKING.md). Passive only: it LISTENS to ConnectivityManager callbacks
 * (registerNetworkCallback / registerDefaultNetworkCallback, never requestNetwork), so it never brings up, keeps up or
 * changes any network, route, VPN or DNS setting.
 *
 * - Direct candidates: Wi-Fi and Ethernet networks that are not VPNs (Ethernet preferred). Internet access is not
 *   required: a home LAN without Internet still reaches the hub.
 * - Default network: tells whether it is a VPN (Twingate) for the status label.
 *
 * Binding a socket to a non-VPN network while a VPN is up only works if that VPN allows bypass
 * (`VpnService.Builder.allowBypass()`); otherwise Android refuses with EPERM, the probe reports BIND_DENIED and the
 * app keeps using the default route (Twingate).
 */
class AndroidPathEnvironment(context: Context) : PathEnvironment {
    private val cm = context.getSystemService(ConnectivityManager::class.java)
    private val physical = ConcurrentHashMap<Network, NetworkCapabilities>()
    @Volatile private var defaultCaps: NetworkCapabilities? = null
    @Volatile private var listener: (() -> Unit)? = null
    @Volatile private var started = false

    private val physicalCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            val before = physical.put(network, caps)
            if (before == null || label(before) != label(caps)) listener?.invoke()
        }

        override fun onLost(network: Network) {
            if (physical.remove(network) != null) listener?.invoke()
        }
    }

    private val defaultCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            val wasVpn = defaultCaps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            defaultCaps = caps
            if (wasVpn != caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) listener?.invoke()
        }

        override fun onLost(network: Network) {
            defaultCaps = null
            listener?.invoke()
        }
    }

    /**
     * Starts listening; [onChange] is called on a ConnectivityManager thread for every relevant change.
     *
     * Review L6: the two callbacks are registered once per process and deliberately never unregistered. This object
     * lives in `AppContainer` for the whole application lifetime (the hub may be needed by the UI or by a background
     * backup run at any time), so there is nothing to leak; the system drops them when the process dies.
     */
    fun start(onChange: () -> Unit) {
        if (started) return
        started = true
        listener = onChange
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        runCatching { cm.registerNetworkCallback(request, physicalCallback) }
        runCatching { cm.registerDefaultNetworkCallback(defaultCallback) }
    }

    override fun direct(): DirectCandidate? {
        val entries = physical.entries.filter { (_, caps) -> !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) }
        val best = entries.firstOrNull { it.value.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) }
            ?: entries.firstOrNull { it.value.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) }
            ?: return null
        return DirectCandidate(
            id = best.key.networkHandle.toString(),
            label = label(best.value),
            socketFactory = best.key.socketFactory,
        )
    }

    override fun defaultIsVpn(): Boolean = defaultCaps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true

    private fun label(caps: NetworkCapabilities): String =
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) "Ethernet" else "Wi-Fi"
}
