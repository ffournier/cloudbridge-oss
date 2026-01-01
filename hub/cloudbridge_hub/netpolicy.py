# SPDX-FileCopyrightText: 2026 CloudBridge contributors
# SPDX-License-Identifier: AGPL-3.0-only

"""Network-exposure policy shared by `serve`, `doctor` and TLS setup (docs/install/hub-docker.md, docs/api-reference.md section 10).

CloudBridge is LAN/overlay-only: it must never listen on, or be published to, a public address. These helpers decide
without any DNS lookup whether an address or host name is private. They mirror the Android `HostClassifier`, so the
hub and the phone agree on what "private network" means.
"""

from __future__ import annotations

import ipaddress
import re

# Private, loopback, link-local and overlay ranges. 100.64.0.0/10 (RFC 6598) is where Twingate and Tailscale hand out
# addresses; fc00::/7 covers Tailscale's and WireGuard's usual IPv6 ULAs.
PRIVATE_NETWORKS = tuple(ipaddress.ip_network(n) for n in (
    "10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "127.0.0.0/8", "169.254.0.0/16", "100.64.0.0/10",
    "::1/128", "fe80::/10", "fc00::/7",
))

# Names that are private by construction (RFC 6762 .local, RFC 8375 .home.arpa, ICANN-reserved .internal, and the
# widespread router convention .lan). Anything else may be public DNS.
PRIVATE_SUFFIXES = (".lan", ".local", ".home.arpa", ".internal")

_LABEL = re.compile(r"^(?!-)[a-z0-9-]{1,63}(?<!-)$")


def parse_ip(host: str) -> ipaddress.IPv4Address | ipaddress.IPv6Address | None:
    """A literal IP address (brackets allowed for IPv6), or None for names. Never resolves."""
    h = host.strip()
    if h.startswith("[") and h.endswith("]"):
        h = h[1:-1]
    try:
        return ipaddress.ip_address(h)
    except ValueError:
        return None


def is_wildcard(host: str) -> bool:
    ip = parse_ip(host)
    return ip is not None and ip.is_unspecified


def is_private_ip(ip: ipaddress.IPv4Address | ipaddress.IPv6Address) -> bool:
    if isinstance(ip, ipaddress.IPv6Address) and ip.ipv4_mapped is not None:
        ip = ip.ipv4_mapped
    return any(ip in n for n in PRIVATE_NETWORKS if n.version == ip.version)


def is_valid_dns_name(name: str) -> bool:
    """A host name usable as a certificate DNS SAN: lowercase LDH labels, at least two labels, no wildcard."""
    if not name or len(name) > 253 or name != name.lower() or name.endswith("."):
        return False
    labels = name.split(".")
    return len(labels) >= 2 and all(_LABEL.match(lbl) for lbl in labels)


def classify_host(host: str) -> str:
    """'wildcard', 'private' or 'public' for a literal IP; 'private' or 'public' for a name (by suffix only)."""
    h = host.strip().lower()
    ip = parse_ip(h)
    if ip is not None:
        if ip.is_unspecified:
            return "wildcard"
        return "private" if is_private_ip(ip) else "public"
    name = h.rstrip(".")
    if name == "localhost" or name.endswith(PRIVATE_SUFFIXES):
        return "private"
    return "public"


def split_list(raw: str | None) -> list[str]:
    """Comma/whitespace separated list, de-duplicated, order kept."""
    if not raw:
        return []
    return list(dict.fromkeys(x.strip() for x in re.split(r"[,\s]+", raw) if x.strip()))
