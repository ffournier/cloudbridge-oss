// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.network

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress

enum class HostScope {
    /**
     * Private, loopback, link-local or CGNAT (Twingate/Tailscale) address, or a name under a private-use suffix:
     * `.lan`, `.local` (RFC 6762), `.home.arpa` (RFC 8375), `.internal` (ICANN-reserved for private use).
     */
    PRIVATE_NETWORK,

    /** Anything else. Pairing requires an explicit "advanced" confirmation. */
    PUBLIC,
}

/**
 * Classifies a pairing host without any DNS lookup: only literal IP addresses are parsed, and names are judged by
 * their suffix alone. Mirrors the hub's `netpolicy.classify_host` (docs/install/hub-docker.md), so `cloudbridge-hub
 * doctor` and the phone agree on what a private host is.
 */
object HostClassifier {
    /** Private-use name suffixes (the hub's `netpolicy.PRIVATE_SUFFIXES`). */
    val PRIVATE_SUFFIXES = listOf(".lan", ".local", ".home.arpa", ".internal")

    private val IPV4_LITERAL = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")
    private val IPV6_CHARS = Regex("^[0-9A-Fa-f:.]+$")

    fun isIpv6Literal(host: String): Boolean {
        val h = host.removePrefix("[").removeSuffix("]")
        return h.contains(':') && IPV6_CHARS.matches(h)
    }

    /** Parses a literal address; returns null for names (never resolves). */
    fun literalAddress(host: String): InetAddress? {
        val h = host.removePrefix("[").removeSuffix("]")
        if (!IPV4_LITERAL.matches(h) && !isIpv6Literal(h)) return null
        if (IPV4_LITERAL.matches(h) && h.split('.').any { it.toInt() > 255 }) return null
        return try {
            InetAddress.getByName(h) // literal only: no DNS query is made for these inputs
        } catch (_: Exception) {
            null
        }
    }

    fun classify(host: String): HostScope {
        val h = host.trim().lowercase()
        val addr = literalAddress(h)
        if (addr != null) return if (isPrivate(addr)) HostScope.PRIVATE_NETWORK else HostScope.PUBLIC
        val name = h.trimEnd('.')
        return if (name == "localhost" || PRIVATE_SUFFIXES.any { name.endsWith(it) }) {
            HostScope.PRIVATE_NETWORK
        } else {
            HostScope.PUBLIC
        }
    }

    fun isPrivate(addr: InetAddress): Boolean {
        val b = addr.address.map { it.toInt() and 0xFF }
        return when (addr) {
            is Inet4Address ->
                b[0] == 10 ||
                    (b[0] == 172 && b[1] in 16..31) ||
                    (b[0] == 192 && b[1] == 168) ||
                    b[0] == 127 ||
                    (b[0] == 169 && b[1] == 254) ||
                    (b[0] == 100 && b[1] in 64..127) // RFC 6598 shared space (Twingate/CGNAT)
            is Inet6Address ->
                addr.isLoopbackAddress ||
                    addr.isLinkLocalAddress ||
                    (b[0] and 0xFE) == 0xFC // fc00::/7 unique local
            else -> false
        }
    }
}

/** Hub-supplied identifiers (asset, album, job, upload) must match this before they are used in a URL path. */
object HubIds {
    private val VALID = Regex("^[A-Za-z0-9_-]{1,64}$")

    fun isValid(id: String?): Boolean = id != null && VALID.matches(id)

    fun require(id: String): String {
        if (!isValid(id)) throw java.net.ProtocolException("Hub sent an invalid identifier")
        return id
    }
}
