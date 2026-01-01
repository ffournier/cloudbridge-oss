# SPDX-FileCopyrightText: 2026 CloudBridge contributors
# SPDX-License-Identifier: AGPL-3.0-only

"""Private CA and server certificate management.

- The CA is EC P-256, 10 years, with critical NameConstraints derived from the configured names: one /32 (or /128)
  per IP SAN (CB_TLS_IP_SANS, default CB_PUBLIC_HOST) plus 127.0.0.1/32, and one DNS subtree per DNS SAN
  (CB_TLS_DNS_SANS). A stolen CA key cannot mint a certificate that a constraint-checking client accepts for any
  other address, nor, when DNS SANs are configured, for any other DNS name. A CA without DNS SANs has IP subtrees
  only (the shape of every CA issued before 0.4): clients connect to its IP and verify the IP SAN.
- The server certificate may only carry names inside the CA's constraints: `create_server_cert` refuses anything
  else, so adding a name after the CA exists needs a CA rotation (all clients re-pair; a deliberate operator step).
- The CA private key is written ONLY to an offline directory outside the data volume (for example
  <host>/cloudbridge/ca-offline, mounted into a one-shot `init-tls` container). The runtime container never
  mounts it. /data/tls holds ca.pem, server.key and server.pem (mode 0600).
"""

from __future__ import annotations

import datetime as dt
import hashlib
import ipaddress
import os
import ssl
from pathlib import Path

from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.x509.oid import ExtendedKeyUsageOID, NameOID

CA_DAYS = 3650
SERVER_DAYS = 825


class TLSError(Exception):
    pass


def paths(tls_dir: Path) -> dict[str, Path]:
    return {
        "legacy_ca_key": tls_dir / "ca.key",  # v0.1.0 kept the CA key here; removed on CA rotation
        "ca_cert": tls_dir / "ca.pem",
        "server_key": tls_dir / "server.key",
        "server_cert": tls_dir / "server.pem",
    }


def _write_secure(path: Path, data: bytes) -> None:
    tmp = path.with_suffix(path.suffix + ".tmp")
    fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    try:
        os.write(fd, data)
        os.fsync(fd)
    finally:
        os.close(fd)
    os.chmod(tmp, 0o600)
    os.replace(tmp, path)


def _key_pem(key: ec.EllipticCurvePrivateKey) -> bytes:
    return key.private_bytes(serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8,
                             serialization.NoEncryption())


def _now() -> dt.datetime:
    return dt.datetime.now(dt.timezone.utc)


def _ip_list(ip_sans: list[str]) -> list[ipaddress.IPv4Address | ipaddress.IPv6Address]:
    out = []
    for s in dict.fromkeys([*ip_sans, "127.0.0.1"]):
        s = s.strip()
        if s:
            try:
                ip = ipaddress.ip_address(s)
            except ValueError:
                raise TLSError(f"not an IP address: {s!r} (DNS names go in CB_TLS_DNS_SANS)")
            if ip.is_unspecified or ip.is_multicast:
                raise TLSError(f"{s} cannot be a certificate address")
            out.append(ip)
    return out


def _dns_list(dns_sans: list[str] | None) -> list[str]:
    from .netpolicy import is_valid_dns_name

    out = []
    for n in dict.fromkeys(x.strip().lower() for x in (dns_sans or []) if x.strip()):
        if not is_valid_dns_name(n):
            raise TLSError(f"not a valid DNS name for a certificate: {n!r} (no wildcards, at least two labels)")
        out.append(n)
    return out


def _check_offline_dir(ca_key_dir: Path, data_dir: Path) -> None:
    if ca_key_dir.resolve().is_relative_to(data_dir.resolve()):
        raise TLSError("the CA key directory must be outside the data volume")


def name_constraints_for(ip_sans: list[str], dns_sans: list[str] | None = None) -> list[x509.GeneralName]:
    """The permitted subtrees a new CA gets for this configuration (IP /32 or /128 each, DNS subtree each)."""
    permitted: list[x509.GeneralName] = [
        x509.IPAddress(ipaddress.ip_network(f"{ip}/{ip.max_prefixlen}")) for ip in _ip_list(ip_sans)]
    permitted += [x509.DNSName(n) for n in _dns_list(dns_sans)]
    return permitted


def create_ca(tls_dir: Path, ca_key_dir: Path, data_dir: Path, ip_sans: list[str],
              dns_sans: list[str] | None = None) -> Path:
    """Create a new name-constrained CA. Returns the CA key path (in ca_key_dir)."""
    _check_offline_dir(ca_key_dir, data_dir)
    permitted = name_constraints_for(ip_sans, dns_sans)  # validates before anything is written
    ca_key_dir.mkdir(mode=0o700, parents=True, exist_ok=True)
    os.chmod(ca_key_dir, 0o700)
    key = ec.generate_private_key(ec.SECP256R1())
    name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, "CloudBridge Private CA"),
                      x509.NameAttribute(NameOID.ORGANIZATION_NAME, "CloudBridge")])
    now = _now()
    cert = (
        x509.CertificateBuilder()
        .subject_name(name).issuer_name(name).public_key(key.public_key())
        .serial_number(x509.random_serial_number())
        .not_valid_before(now - dt.timedelta(minutes=5))
        .not_valid_after(now + dt.timedelta(days=CA_DAYS))
        .add_extension(x509.BasicConstraints(ca=True, path_length=0), critical=True)
        .add_extension(x509.KeyUsage(digital_signature=False, content_commitment=False, key_encipherment=False,
                                     data_encipherment=False, key_agreement=False, key_cert_sign=True,
                                     crl_sign=True, encipher_only=False, decipher_only=False), critical=True)
        .add_extension(x509.NameConstraints(permitted_subtrees=permitted, excluded_subtrees=None), critical=True)
        .add_extension(x509.SubjectKeyIdentifier.from_public_key(key.public_key()), critical=False)
        .sign(key, hashes.SHA256())
    )
    key_path = ca_key_dir / "ca.key"
    pem = cert.public_bytes(serialization.Encoding.PEM)
    _write_secure(key_path, _key_pem(key))
    _write_secure(ca_key_dir / "ca.pem", pem)
    _write_secure(paths(tls_dir)["ca_cert"], pem)
    return key_path


def _permitted(ca_cert: x509.Certificate) -> list[x509.GeneralName] | None:
    """The CA's permitted subtrees, or None when it has no NameConstraints (a legacy 0.1.0 CA)."""
    try:
        nc = ca_cert.extensions.get_extension_for_class(x509.NameConstraints).value
    except x509.ExtensionNotFound:
        return None
    return list(nc.permitted_subtrees or [])


def _dns_within(name: str, base: str) -> bool:
    base = base.lower().lstrip(".")
    return name == base or name.endswith("." + base)


def names_outside_constraints(ca_cert: x509.Certificate, ip_sans: list[str],
                              dns_sans: list[str] | None = None) -> list[str]:
    """SANs a server certificate would carry that this CA's name constraints do not cover.

    A constrained CA must cover every name type the certificate uses: a DNS name under a CA with IP subtrees only
    is refused too, although RFC 5280 would leave it unconstrained, so that the constraints always describe exactly
    what the hub serves."""
    permitted = _permitted(ca_cert)
    if permitted is None:
        return []
    ip_nets = [g.value for g in permitted if isinstance(g, x509.IPAddress)]
    dns_bases = [g.value for g in permitted if isinstance(g, x509.DNSName)]
    out = [str(ip) for ip in _ip_list(ip_sans) if not any(ip.version == n.version and ip in n for n in ip_nets)]
    out += [n for n in _dns_list(dns_sans) if not any(_dns_within(n, b) for b in dns_bases)]
    return out


def create_server_cert(tls_dir: Path, ca_key_path: Path, ip_sans: list[str],
                       dns_sans: list[str] | None = None) -> None:
    p = paths(tls_dir)
    try:
        ca_key = serialization.load_pem_private_key(ca_key_path.read_bytes(), password=None)
    except FileNotFoundError:
        raise TLSError("CA key not found at the given --ca-key path")
    ca_cert = x509.load_pem_x509_certificate(p["ca_cert"].read_bytes())
    if ca_key.public_key().public_numbers() != ca_cert.public_key().public_numbers():
        raise TLSError("the CA key does not match /data/tls/ca.pem")
    outside = names_outside_constraints(ca_cert, ip_sans, dns_sans)
    if outside:
        raise TLSError(f"the CA's name constraints do not cover {', '.join(outside)}; adding a name needs a new CA "
                       "(init-tls --rotate-ca, every client re-pairs)")
    sans: list[x509.GeneralName] = [x509.IPAddress(i) for i in _ip_list(ip_sans)]
    sans += [x509.DNSName(n) for n in _dns_list(dns_sans)]
    key = ec.generate_private_key(ec.SECP256R1())
    now = _now()
    cert = (
        x509.CertificateBuilder()
        .subject_name(x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, "cloudbridge-hub")]))
        .issuer_name(ca_cert.subject).public_key(key.public_key())
        .serial_number(x509.random_serial_number())
        .not_valid_before(now - dt.timedelta(minutes=5))
        .not_valid_after(now + dt.timedelta(days=SERVER_DAYS))
        .add_extension(x509.SubjectAlternativeName(sans), critical=False)
        .add_extension(x509.BasicConstraints(ca=False, path_length=None), critical=True)
        .add_extension(x509.KeyUsage(digital_signature=True, content_commitment=False, key_encipherment=False,
                                     data_encipherment=False, key_agreement=False, key_cert_sign=False,
                                     crl_sign=False, encipher_only=False, decipher_only=False), critical=True)
        .add_extension(x509.ExtendedKeyUsage([ExtendedKeyUsageOID.SERVER_AUTH]), critical=False)
        .add_extension(x509.AuthorityKeyIdentifier.from_issuer_public_key(ca_key.public_key()), critical=False)
        .sign(ca_key, hashes.SHA256())
    )
    _write_secure(p["server_key"], _key_pem(key))
    _write_secure(p["server_cert"], cert.public_bytes(serialization.Encoding.PEM))


def tls_ready(tls_dir: Path) -> bool:
    p = paths(tls_dir)
    return p["ca_cert"].exists() and p["server_key"].exists() and p["server_cert"].exists()


def init_tls(tls_dir: Path, data_dir: Path, ip_sans: list[str], ca_key_dir: Path | None = None,
             ca_key: Path | None = None, rotate_ca: bool = False, rotate_server: bool = False,
             dns_sans: list[str] | None = None) -> list[str]:
    """Create or rotate TLS material. Returns the actions taken (no secret material).

    - No CA yet, or rotate_ca: needs ca_key_dir (offline, outside data_dir); creates CA + server cert and removes
      any legacy /data/tls/ca.key. The CA's name constraints are derived from ip_sans + dns_sans.
    - rotate_server (or server cert missing): needs ca_key (path to the offline CA key). Every name must be inside
      the existing CA's constraints."""
    tls_dir.mkdir(mode=0o700, parents=True, exist_ok=True)
    p = paths(tls_dir)
    done: list[str] = []
    if rotate_ca or not p["ca_cert"].exists():
        if ca_key_dir is None:
            raise TLSError("creating a CA needs --ca-key-dir (an offline directory outside /data)")
        key_path = create_ca(tls_dir, ca_key_dir, data_dir, ip_sans, dns_sans)
        done.append(f"created name-constrained CA (key written to {ca_key_dir}, not to the data volume)")
        create_server_cert(tls_dir, key_path, ip_sans, dns_sans)
        done.append("created server certificate")
        if p["legacy_ca_key"].exists():
            p["legacy_ca_key"].unlink()
            done.append("removed legacy CA key from the data volume")
        return done
    if rotate_server or not (p["server_key"].exists() and p["server_cert"].exists()):
        if ca_key is None:
            raise TLSError("issuing a server certificate needs --ca-key <offline path to ca.key>")
        create_server_cert(tls_dir, ca_key, ip_sans, dns_sans)
        done.append("created server certificate")
    if p["legacy_ca_key"].exists():
        done.append("WARNING: a legacy CA key is still in the data volume; run init-tls --rotate-ca")
    return done


def ca_pem(tls_dir: Path) -> bytes:
    return paths(tls_dir)["ca_cert"].read_bytes()


def ca_fingerprint(tls_dir: Path) -> str:
    """SHA-256 hex of the CA certificate DER (the value clients pin)."""
    cert = x509.load_pem_x509_certificate(ca_pem(tls_dir))
    return hashlib.sha256(cert.public_bytes(serialization.Encoding.DER)).hexdigest()


def ca_info(tls_dir: Path) -> dict:
    cert = x509.load_pem_x509_certificate(ca_pem(tls_dir))
    try:
        nc = cert.extensions.get_extension_for_class(x509.NameConstraints)
        permitted = [str(x.value) for x in (nc.value.permitted_subtrees or [])]
        critical = nc.critical
    except x509.ExtensionNotFound:
        permitted, critical = [], False
    return {"not_after": cert.not_valid_after_utc.isoformat(), "name_constraints": permitted,
            "name_constraints_critical": critical}


def server_cert_info(tls_dir: Path) -> dict:
    cert = x509.load_pem_x509_certificate(paths(tls_dir)["server_cert"].read_bytes())
    sans = cert.extensions.get_extension_for_class(x509.SubjectAlternativeName).value
    return {"not_after": cert.not_valid_after_utc.isoformat(),
            "ip_sans": [str(i) for i in sans.get_values_for_type(x509.IPAddress)],
            "dns_sans": list(sans.get_values_for_type(x509.DNSName))}


def server_cert_covers(tls_dir: Path, host: str) -> bool:
    """Whether the server certificate carries `host` (IP literal or DNS name) as a SAN."""
    from .netpolicy import parse_ip

    info = server_cert_info(tls_dir)
    ip = parse_ip(host)
    if ip is not None:
        return any(ipaddress.ip_address(x) == ip for x in info["ip_sans"])
    return host.strip().lower().rstrip(".") in info["dns_sans"]


def harden_ssl_context(ctx: ssl.SSLContext) -> None:
    ctx.minimum_version = ssl.TLSVersion.TLSv1_2
    # TLS 1.2 suites restricted to ECDHE + AEAD; TLS 1.3 (preferred, negotiated first) uses OpenSSL defaults.
    ctx.set_ciphers("ECDHE+AESGCM:ECDHE+CHACHA20")
    ctx.options |= ssl.OP_NO_COMPRESSION | ssl.OP_CIPHER_SERVER_PREFERENCE
