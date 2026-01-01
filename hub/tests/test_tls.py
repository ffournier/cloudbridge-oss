# SPDX-FileCopyrightText: 2026 CloudBridge contributors
# SPDX-License-Identifier: AGPL-3.0-only

"""M4: name-constrained CA with the key kept outside the data volume. Constraints derived from the configured
IP and DNS names (no site-specific values). All addresses and names are synthetic."""

import datetime as dt
import ipaddress
import socket
import ssl
import threading

import pytest
from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.x509.oid import NameOID
from cryptography.x509.verification import PolicyBuilder, Store, VerificationError

from cloudbridge_hub import tlsutil
from conftest import make_settings

LAN = "192.168.50.10"
LAN2 = "192.168.50.20"
NAME = "hub.home.arpa"


@pytest.fixture
def s(tmp_path):
    st = make_settings(tmp_path)
    st.ensure_dirs()
    return st


def _verify(ca: x509.Certificate, leaf: x509.Certificate, ip: str) -> None:
    v = (PolicyBuilder().store(Store([ca])).time(dt.datetime.now(dt.timezone.utc))
         .build_server_verifier(x509.IPAddress(ipaddress.ip_address(ip))))
    v.verify(leaf, [])


def _verify_dns(ca: x509.Certificate, leaf: x509.Certificate, name: str) -> None:
    v = (PolicyBuilder().store(Store([ca])).time(dt.datetime.now(dt.timezone.utc))
         .build_server_verifier(x509.DNSName(name)))
    v.verify(leaf, [])


def _load(p):
    return x509.load_pem_x509_certificate(p.read_bytes())


def _forge(ca, ca_key, san: x509.GeneralName) -> x509.Certificate:
    key = ec.generate_private_key(ec.SECP256R1())
    now = dt.datetime.now(dt.timezone.utc)
    return (x509.CertificateBuilder()
            .subject_name(x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, "evil")]))
            .issuer_name(ca.subject).public_key(key.public_key())
            .serial_number(x509.random_serial_number())
            .not_valid_before(now - dt.timedelta(minutes=1)).not_valid_after(now + dt.timedelta(days=1))
            .add_extension(x509.SubjectAlternativeName([san]), critical=False)
            .add_extension(x509.BasicConstraints(ca=False, path_length=None), critical=True)
            .add_extension(x509.AuthorityKeyIdentifier.from_issuer_public_key(ca_key.public_key()), critical=False)
            .sign(ca_key, hashes.SHA256())), key


def test_ca_requires_offline_dir(s):
    with pytest.raises(tlsutil.TLSError):
        tlsutil.init_tls(s.tls_dir, s.data_dir, [LAN])
    with pytest.raises(tlsutil.TLSError):
        tlsutil.init_tls(s.tls_dir, s.data_dir, [LAN], ca_key_dir=s.data_dir / "keys")
    assert not (s.tls_dir / "ca.pem").exists()


def test_ca_key_outside_data_and_name_constraints(s, tmp_path):
    off = tmp_path / "ca-offline"
    actions = tlsutil.init_tls(s.tls_dir, s.data_dir, [LAN, LAN2], ca_key_dir=off)
    assert any("name-constrained CA" in a for a in actions)
    assert (off / "ca.key").stat().st_mode & 0o777 == 0o600
    assert off.stat().st_mode & 0o777 == 0o700
    assert not (s.tls_dir / "ca.key").exists()
    assert not list(s.data_dir.rglob("ca.key"))
    ca = _load(s.tls_dir / "ca.pem")
    assert (off / "ca.pem").read_bytes() == (s.tls_dir / "ca.pem").read_bytes()
    nc = ca.extensions.get_extension_for_class(x509.NameConstraints)
    assert nc.critical
    permitted = {str(x.value) for x in nc.value.permitted_subtrees}
    assert permitted == {f"{LAN}/32", f"{LAN2}/32", "127.0.0.1/32"}
    assert nc.value.excluded_subtrees is None
    info = tlsutil.ca_info(s.tls_dir)
    assert info["name_constraints_critical"] is True
    leaf = _load(s.tls_dir / "server.pem")
    for ip in (LAN, "127.0.0.1", LAN2):
        _verify(ca, leaf, ip)
    with pytest.raises(VerificationError):
        _verify(ca, leaf, "192.168.50.11")


def test_ip_only_config_keeps_the_pre_t6_ca_shape(s, tmp_path):
    """Regression guard for the live deployment: an IP-only configuration yields exactly the CA/server shape the
    hub issued before DNS names were supported (IP subtrees only, IP SANs only, no DNS names anywhere)."""
    tlsutil.init_tls(s.tls_dir, s.data_dir, [LAN], ca_key_dir=tmp_path / "off", dns_sans=[])
    ca = _load(s.tls_dir / "ca.pem")
    nc = ca.extensions.get_extension_for_class(x509.NameConstraints).value
    assert all(isinstance(g, x509.IPAddress) for g in nc.permitted_subtrees)
    sans = _load(s.tls_dir / "server.pem").extensions.get_extension_for_class(x509.SubjectAlternativeName).value
    assert sans.get_values_for_type(x509.DNSName) == []
    assert tlsutil.server_cert_info(s.tls_dir)["dns_sans"] == []


def test_ca_cannot_mint_cert_for_other_ip(s, tmp_path):
    off = tmp_path / "ca-offline"
    tlsutil.init_tls(s.tls_dir, s.data_dir, [LAN], ca_key_dir=off)
    ca = _load(s.tls_dir / "ca.pem")
    ca_key = serialization.load_pem_private_key((off / "ca.key").read_bytes(), password=None)
    forged, _ = _forge(ca, ca_key, x509.IPAddress(ipaddress.ip_address("10.9.9.9")))
    with pytest.raises(VerificationError):
        _verify(ca, forged, "10.9.9.9")


def test_dns_sans_and_derived_name_constraints(s, tmp_path):
    off = tmp_path / "ca-offline"
    tlsutil.init_tls(s.tls_dir, s.data_dir, [LAN], ca_key_dir=off, dns_sans=[NAME, "Photos.LAN"])
    ca = _load(s.tls_dir / "ca.pem")
    nc = ca.extensions.get_extension_for_class(x509.NameConstraints)
    assert nc.critical
    assert {str(x.value) for x in nc.value.permitted_subtrees} == {f"{LAN}/32", "127.0.0.1/32", NAME, "photos.lan"}
    leaf = _load(s.tls_dir / "server.pem")
    info = tlsutil.server_cert_info(s.tls_dir)
    assert info["dns_sans"] == [NAME, "photos.lan"] and set(info["ip_sans"]) == {LAN, "127.0.0.1"}
    _verify_dns(ca, leaf, NAME)
    _verify_dns(ca, leaf, "photos.lan")
    _verify(ca, leaf, LAN)
    assert tlsutil.server_cert_covers(s.tls_dir, NAME) and tlsutil.server_cert_covers(s.tls_dir, LAN)
    assert not tlsutil.server_cert_covers(s.tls_dir, "other.home.arpa")
    # A stolen CA key cannot mint a certificate for any other DNS name, nor for a sibling or parent name.
    ca_key = serialization.load_pem_private_key((off / "ca.key").read_bytes(), password=None)
    for evil in ("evil.example", "home.arpa", "evil-hub.home.arpa"):
        forged, _ = _forge(ca, ca_key, x509.DNSName(evil))
        with pytest.raises(VerificationError):
            _verify_dns(ca, forged, evil)


def test_dns_constraint_enforced_by_openssl_handshake(s, tmp_path):
    """The real client path: an OpenSSL handshake (Python ssl) accepts the hub's DNS name and refuses a certificate
    the CA key mints for another name (name constraints enforced during chain building)."""
    off = tmp_path / "ca-offline"
    tlsutil.init_tls(s.tls_dir, s.data_dir, [LAN], ca_key_dir=off, dns_sans=[NAME])
    p = tlsutil.paths(s.tls_dir)
    _handshake(p["server_cert"], p["server_key"], p["ca_cert"], NAME)  # accepted

    ca = _load(p["ca_cert"])
    ca_key = serialization.load_pem_private_key((off / "ca.key").read_bytes(), password=None)
    forged, fkey = _forge(ca, ca_key, x509.DNSName("evil.example"))
    fc, fk = tmp_path / "forged.pem", tmp_path / "forged.key"
    fc.write_bytes(forged.public_bytes(serialization.Encoding.PEM))
    fk.write_bytes(fkey.private_bytes(serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8,
                                      serialization.NoEncryption()))
    with pytest.raises(ssl.SSLCertVerificationError):
        _handshake(fc, fk, p["ca_cert"], "evil.example")


def _handshake(cert, key, cafile, hostname: str) -> None:
    sctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    sctx.load_cert_chain(str(cert), str(key))
    cctx = ssl.create_default_context(cafile=str(cafile))
    a, b = socket.socketpair()
    a.settimeout(5)
    b.settimeout(5)

    def serve():
        try:
            with sctx.wrap_socket(a, server_side=True) as ss:
                ss.recv(1)
        except (ssl.SSLError, OSError):
            pass

    t = threading.Thread(target=serve, daemon=True)
    t.start()
    try:
        with cctx.wrap_socket(b, server_hostname=hostname) as cs:
            cs.sendall(b"x")
    finally:
        b.close()
        t.join(5)


def test_invalid_names_are_refused_before_anything_is_written(s, tmp_path):
    off = tmp_path / "ca-offline"
    for bad_ip, bad_dns in ((["hub.lan"], None), (["0.0.0.0"], None), ([LAN], ["*.home.arpa"]),
                            ([LAN], ["single"]), ([LAN], ["bad_label.lan"]), ([LAN], ["-x.lan"])):
        with pytest.raises(tlsutil.TLSError):
            tlsutil.init_tls(s.tls_dir, s.data_dir, bad_ip, ca_key_dir=off, dns_sans=bad_dns)
        assert not (s.tls_dir / "ca.pem").exists() and not (off / "ca.key").exists()


def test_ipv6_ula_san(s, tmp_path):
    tlsutil.init_tls(s.tls_dir, s.data_dir, ["fd7a:115c:a1e0::10"], ca_key_dir=tmp_path / "off")
    ca = tlsutil.ca_info(s.tls_dir)
    assert "fd7a:115c:a1e0::10/128" in ca["name_constraints"]
    _verify(_load(s.tls_dir / "ca.pem"), _load(s.tls_dir / "server.pem"), "fd7a:115c:a1e0::10")


def test_rotate_server_refuses_names_outside_the_ca(s, tmp_path):
    """Adding a name after the CA exists needs a CA rotation (a deliberate operator step): the server cert never carries a
    name its CA's constraints do not describe."""
    off = tmp_path / "ca-offline"
    tlsutil.init_tls(s.tls_dir, s.data_dir, [LAN], ca_key_dir=off)
    before = (s.tls_dir / "server.pem").read_bytes()
    with pytest.raises(tlsutil.TLSError, match="rotate-ca"):
        tlsutil.init_tls(s.tls_dir, s.data_dir, [LAN, LAN2], rotate_server=True, ca_key=off / "ca.key")
    with pytest.raises(tlsutil.TLSError, match="rotate-ca"):  # DNS under an IP-only CA
        tlsutil.init_tls(s.tls_dir, s.data_dir, [LAN], rotate_server=True, ca_key=off / "ca.key", dns_sans=[NAME])
    assert (s.tls_dir / "server.pem").read_bytes() == before
    # A subset of the CA's names is fine.
    tlsutil.init_tls(s.tls_dir, s.data_dir, [], rotate_server=True, ca_key=off / "ca.key")
    assert tlsutil.server_cert_info(s.tls_dir)["ip_sans"] == ["127.0.0.1"]


def test_server_rotation_needs_offline_key(s, tmp_path):
    off = tmp_path / "ca-offline"
    tlsutil.init_tls(s.tls_dir, s.data_dir, [LAN], ca_key_dir=off)
    fp = tlsutil.ca_fingerprint(s.tls_dir)
    old_leaf = (s.tls_dir / "server.pem").read_bytes()
    with pytest.raises(tlsutil.TLSError):
        tlsutil.init_tls(s.tls_dir, s.data_dir, [LAN], rotate_server=True)
    with pytest.raises(tlsutil.TLSError):
        tlsutil.init_tls(s.tls_dir, s.data_dir, [LAN], rotate_server=True, ca_key=off / "missing.key")
    other = tmp_path / "other-ca"
    scratch_tls = tmp_path / "scratch-tls"
    scratch_tls.mkdir()
    tlsutil.create_ca(scratch_tls, other, s.data_dir, [LAN])
    with pytest.raises(tlsutil.TLSError):  # key of a different CA
        tlsutil.init_tls(s.tls_dir, s.data_dir, [LAN], rotate_server=True, ca_key=other / "ca.key")
    tlsutil.init_tls(s.tls_dir, s.data_dir, [LAN], rotate_server=True, ca_key=off / "ca.key")
    assert tlsutil.ca_fingerprint(s.tls_dir) == fp  # pin unchanged
    assert (s.tls_dir / "server.pem").read_bytes() != old_leaf
    _verify(_load(s.tls_dir / "ca.pem"), _load(s.tls_dir / "server.pem"), LAN)


def test_rotate_ca_removes_legacy_key(s, tmp_path):
    # simulate a v0.1.0 data volume with the CA key inside /data/tls
    (s.tls_dir / "ca.key").write_bytes(b"legacy")
    (s.tls_dir / "ca.pem").write_bytes(b"legacy")
    acts = tlsutil.init_tls(s.tls_dir, s.data_dir, [LAN], ca_key_dir=tmp_path / "ca-offline",
                            rotate_ca=True)
    assert "removed legacy CA key from the data volume" in acts
    assert not (s.tls_dir / "ca.key").exists()


def test_cli_serve_refuses_without_tls(tmp_path, monkeypatch):
    from cloudbridge_hub import cli
    monkeypatch.setenv("CB_DATA_DIR", str(tmp_path / "data"))
    assert cli.main(["serve"]) == 2


def test_cli_rotate_server_with_ca_key(tmp_path, monkeypatch, capsys):
    from cloudbridge_hub import cli
    monkeypatch.setenv("CB_DATA_DIR", str(tmp_path / "data"))
    monkeypatch.setenv("CB_PUBLIC_HOST", LAN)
    off = tmp_path / "ca-offline"
    assert cli.main(["init-tls", "--ca-key-dir", str(off)]) == 0
    assert cli.main(["init-tls", "--rotate-server"]) == 2
    assert cli.main(["init-tls", "--rotate-server", "--ca-key", str(off / "ca.key")]) == 0
    out = capsys.readouterr().out
    assert "critical=True" in out and f"{LAN}/32" in out
    assert "BEGIN" not in out  # no key or certificate material printed


def test_cli_init_tls_needs_a_configured_name(tmp_path, monkeypatch, capsys):
    from cloudbridge_hub import cli
    monkeypatch.setenv("CB_DATA_DIR", str(tmp_path / "data"))
    monkeypatch.delenv("CB_PUBLIC_HOST", raising=False)
    monkeypatch.delenv("CB_TLS_IP_SANS", raising=False)
    monkeypatch.delenv("CB_TLS_DNS_SANS", raising=False)
    assert cli.main(["init-tls", "--ca-key-dir", str(tmp_path / "off")]) == 2
    assert "CB_PUBLIC_HOST" in capsys.readouterr().err
    assert not (tmp_path / "off" / "ca.key").exists()


def test_cli_init_tls_with_a_dns_public_host(tmp_path, monkeypatch, capsys):
    from cloudbridge_hub import cli
    monkeypatch.setenv("CB_DATA_DIR", str(tmp_path / "data"))
    monkeypatch.setenv("CB_PUBLIC_HOST", NAME)
    monkeypatch.setenv("CB_TLS_IP_SANS", LAN)
    assert cli.main(["init-tls", "--ca-key-dir", str(tmp_path / "off")]) == 0
    out = capsys.readouterr().out
    assert f"server cert DNS SANs: {NAME}" in out and f"{LAN}/32" in out and NAME in out
    assert cli.main(["pair", "--role", "device", "--name", "Phone", "--no-qr"]) == 0
    assert f"host={NAME}&port=8640" in capsys.readouterr().out
