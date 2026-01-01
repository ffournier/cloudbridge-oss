# SPDX-FileCopyrightText: 2026 CloudBridge contributors
# SPDX-License-Identifier: AGPL-3.0-only

"""Self-hosting: exposure policy, config without site-specific values, doctor, upgrade preflight with the
automatic pre-migration backup, api_features, local metrics, and the encrypted backup/restore drill.

All data is synthetic: documentation/private addresses, generated asset ids, a synthetic JPEG marker."""

from __future__ import annotations

import io
import json
import os
import re
import sqlite3
import tarfile
import time

import pytest

from cloudbridge_hub import backupcrypt, cli, doctor, netpolicy, preflight, tlsutil
from cloudbridge_hub.backups import BackupError, schema_version_of
from cloudbridge_hub.config import Settings
from cloudbridge_hub.db import SCHEMA_VERSION, Database
from conftest import JPEG, Hub, make_settings, synth_assets

LAN = "192.168.50.10"
MARK = b"SYNTHETIC-PLAINTEXT-MARKER-7f3a"


@pytest.fixture
def no_container(monkeypatch):
    monkeypatch.setattr(Settings, "in_container", property(lambda self: False))


@pytest.fixture
def in_container(monkeypatch):
    monkeypatch.setattr(Settings, "in_container", property(lambda self: True))


# ---- netpolicy ----------------------------------------------------------------------------------------------------

@pytest.mark.parametrize("host,kind", [
    ("192.168.1.10", "private"), ("10.20.30.40", "private"), ("172.31.255.255", "private"),
    ("172.32.0.1", "public"), ("100.64.0.1", "private"), ("100.127.255.254", "private"), ("100.128.0.1", "public"),
    ("127.0.0.1", "private"), ("169.254.3.4", "private"), ("8.8.8.8", "public"), ("192.0.2.10", "public"),
    ("0.0.0.0", "wildcard"), ("::", "wildcard"), ("[::]", "wildcard"), ("::1", "private"), ("fe80::1", "private"),
    ("fd7a:115c:a1e0::1", "private"), ("2001:db8::1", "public"), ("::ffff:192.168.1.2", "private"),
    ("::ffff:8.8.8.8", "public"), ("hub.lan", "private"), ("photos.local", "private"), ("hub.home.arpa", "private"),
    ("nas.internal", "private"), ("localhost", "private"), ("HUB.LAN.", "private"), ("hub.example.com", "public"),
    ("hub.tailnet.ts.net", "public"), ("lan", "public"), ("evil-lan", "public"),
])
def test_classify_host(host, kind):
    assert netpolicy.classify_host(host) == kind


def test_dns_name_validation():
    assert netpolicy.is_valid_dns_name("hub.home.arpa")
    for bad in ("hub", "*.lan", "Hub.lan", "hub.lan.", "a_b.lan", "-a.lan", "a-.lan", "a" * 64 + ".lan", ""):
        assert not netpolicy.is_valid_dns_name(bad)


# ---- config: no site-specific defaults ----------------------------------------------------------------------------

def test_settings_have_no_site_specific_defaults(monkeypatch):
    for k in ("CB_PUBLIC_HOST", "CB_TLS_IP_SANS", "CB_TLS_DNS_SANS", "CB_BIND_HOST"):
        monkeypatch.delenv(k, raising=False)
    s = Settings()
    assert s.public_host == "" and s.tls_ip_san_list == [] and s.tls_dns_san_list == []
    assert s.bind_host == "127.0.0.1"
    import cloudbridge_hub
    root = os.path.dirname(cloudbridge_hub.__file__)
    for fn in os.listdir(root):
        if fn.endswith(".py"):
            with open(os.path.join(root, fn)) as f:
                text = f.read()
            # No user's home directory is built in (Linux or macOS).
            assert "/home/" not in text and "/Users/" not in text, fn


def test_san_lists_derive_from_public_host(monkeypatch):
    monkeypatch.delenv("CB_TLS_IP_SANS", raising=False)
    monkeypatch.delenv("CB_TLS_DNS_SANS", raising=False)
    monkeypatch.setenv("CB_PUBLIC_HOST", LAN)
    s = Settings()
    assert s.tls_ip_san_list == [LAN] and s.tls_dns_san_list == []
    monkeypatch.setenv("CB_PUBLIC_HOST", "Hub.Home.Arpa")
    s = Settings()
    assert s.tls_ip_san_list == [] and s.tls_dns_san_list == ["hub.home.arpa"]
    monkeypatch.setenv("CB_TLS_IP_SANS", f"{LAN}, 192.168.50.11 {LAN}")
    monkeypatch.setenv("CB_TLS_DNS_SANS", "a.lan,b.lan")
    s = Settings()
    assert s.tls_ip_san_list == [LAN, "192.168.50.11"] and s.tls_dns_san_list == ["a.lan", "b.lan"]


# ---- serve exposure guard -----------------------------------------------------------------------------------------

def test_serve_refuses_public_and_host_wildcard_binds(tmp_path, monkeypatch, no_container, capsys):
    monkeypatch.setenv("CB_DATA_DIR", str(tmp_path / "data"))
    for bind in ("8.8.8.8", "0.0.0.0", "::", "hub.example.com"):
        monkeypatch.setenv("CB_BIND_HOST", bind)
        assert cli.main(["serve"]) == 2
        assert "refusing to serve" in capsys.readouterr().err
    assert not (tmp_path / "data").exists()  # refused before touching the data dir


def test_bind_problem_allows_wildcard_only_in_container(tmp_path, monkeypatch):
    s = make_settings(tmp_path)
    s.bind_host = "0.0.0.0"
    monkeypatch.setattr(Settings, "in_container", property(lambda self: True))
    assert preflight.bind_problem(s) is None
    monkeypatch.setattr(Settings, "in_container", property(lambda self: False))
    assert "every interface" in preflight.bind_problem(s)
    s.bind_host = LAN
    assert preflight.bind_problem(s) is None
    s.bind_host = "203.0.113.5"
    assert "public" in preflight.bind_problem(s)


# ---- doctor -------------------------------------------------------------------------------------------------------

def _healthy(tmp_path, monkeypatch, **over):
    s = make_settings(tmp_path, public_host=LAN, tls_ip_sans=LAN, bind_host="0.0.0.0", publish_addr=LAN, **over)
    s.ensure_dirs()
    tlsutil.init_tls(s.tls_dir, s.data_dir, s.tls_ip_san_list, ca_key_dir=tmp_path / "ca-offline")
    Database(s.db_path).close()
    from cloudbridge_hub.backups import online_db_copy
    online_db_copy(s.db_path, s.data_dir / "backups" / "b.db")
    key = tmp_path / "keys" / "backup.key"
    s.backup_recipient = backupcrypt.keygen(key, s.data_dir)
    monkeypatch.setenv("OTEL_SDK_DISABLED", "true")
    return s


def _by_name(checks):
    return {c.name: c for c in checks}


def test_doctor_healthy_deployment_passes(tmp_path, monkeypatch, in_container):
    s = _healthy(tmp_path, monkeypatch)
    checks = doctor.run(s)
    bad = [c for c in checks if c.level in (doctor.WARN, doctor.FAIL)]
    assert bad == [], bad
    assert doctor.exit_code(checks) == 0


@pytest.mark.parametrize("field,value,check", [
    ("public_host", "8.8.8.8", "public_host"),
    ("public_host", "hub.example.com", "public_host"),
    ("public_host", "", "public_host"),
    ("public_host", "0.0.0.0", "public_host"),
    ("publish_addr", "0.0.0.0", "publish"),
    ("publish_addr", "203.0.113.7", "publish"),
    ("bind_host", "198.51.100.1", "bind"),
])
def test_doctor_fails_public_exposure(tmp_path, monkeypatch, in_container, field, value, check):
    s = _healthy(tmp_path, monkeypatch)
    setattr(s, field, value)
    c = _by_name(doctor.run(s))[check]
    assert c.level == doctor.FAIL, c
    assert doctor.exit_code(doctor.run(s)) == 2


def test_doctor_fails_host_wildcard_outside_container(tmp_path, monkeypatch, no_container):
    s = _healthy(tmp_path, monkeypatch)
    assert _by_name(doctor.run(s))["bind"].level == doctor.FAIL
    s.bind_host = LAN
    assert _by_name(doctor.run(s))["bind"].level == doctor.OK


def test_doctor_tls_problems(tmp_path, monkeypatch, in_container):
    s = _healthy(tmp_path, monkeypatch)
    s.public_host = "192.168.50.99"  # not in the certificate
    assert _by_name(doctor.run(s))["tls_san"].level == doctor.FAIL
    (s.tls_dir / "ca.key").write_bytes(b"legacy")
    assert _by_name(doctor.run(s))["tls_ca_key"].level == doctor.FAIL
    for f in ("server.pem", "server.key"):
        (s.tls_dir / f).unlink()
    assert _by_name(doctor.run(s))["tls"].level == doctor.FAIL


def test_doctor_permissions_disk_backups_and_keys(tmp_path, monkeypatch, in_container):
    s = _healthy(tmp_path, monkeypatch)
    os.chmod(s.data_dir, 0o755)
    os.chmod(s.db_path, 0o644)
    c = _by_name(doctor.run(s))["permissions"]
    assert c.level == doctor.FAIL and "0755" in c.detail.replace("0o", "0") and "hub.db" in c.detail
    os.chmod(s.data_dir, 0o700)
    os.chmod(s.db_path, 0o600)
    s.min_free_disk_bytes = 1 << 62
    assert _by_name(doctor.run(s))["disk"].level == doctor.FAIL
    s.min_free_disk_bytes = 0
    old = time.time() - 30 * 86400
    os.utime(s.data_dir / "backups" / "b.db", (old, old))
    assert _by_name(doctor.run(s))["backups"].level == doctor.WARN
    s.backup_recipient = "cbbk1:garbage"
    assert _by_name(doctor.run(s))["backup_key"].level == doctor.FAIL
    s.backup_recipient = ""
    assert _by_name(doctor.run(s))["backup_key"].level == doctor.WARN
    # The backup SECRET key must never be in the data volume.
    (s.data_dir / "backups" / "oops.key").write_bytes((tmp_path / "keys" / "backup.key").read_bytes())
    assert _by_name(doctor.run(s))["backup_secret_key"].level == doctor.FAIL


def test_doctor_schema_states(tmp_path, monkeypatch, in_container):
    s = _healthy(tmp_path, monkeypatch)
    assert _by_name(doctor.run(s))["schema"].level == doctor.OK
    _set_version(s.db_path, SCHEMA_VERSION - 1)
    assert _by_name(doctor.run(s))["schema"].level == doctor.INFO
    s.premigration_backup = False
    assert _by_name(doctor.run(s))["schema"].level == doctor.WARN
    _set_version(s.db_path, SCHEMA_VERSION + 1)
    assert _by_name(doctor.run(s))["schema"].level == doctor.WARN


@pytest.mark.parametrize("enabled,scope,level,needle", [
    (False, "off", None, None),
    (False, "synthetic", None, None),  # master switch off: routes absent, nothing to report
    (True, "off", doctor.OK, "not mounted"),
    (True, "synthetic", doctor.INFO, "only CloudBridge-generated test assets"),
    (True, "all", doctor.WARN, "real hidden library"),  # always visible: exit code 1
    (True, "bogus", doctor.OK, "not mounted"),  # unknown scope fails closed to off
])
def test_doctor_private_gallery_is_scope_aware_and_valid_on_production(tmp_path, monkeypatch, in_container,
                                                                       enabled, scope, level, needle):
    # Release 0.4.0 runs the Hidden album on the production hub (scope synthetic first): doctor must report the scope
    # without calling the hub a Beta hub, and a correctly configured production hub still exits 0.
    s = _healthy(tmp_path, monkeypatch, private_gallery_enabled=enabled, private_scope_raw=scope)
    checks = doctor.run(s)
    c = _by_name(checks).get("private_gallery")
    if level is None:
        assert c is None
    else:
        assert c.level == level and needle in c.detail
    assert not any("beta" in x.detail.lower() for x in checks)
    # A correctly configured production hub at scope synthetic is green; scope all is deliberately a warning.
    assert doctor.exit_code(checks) == (1 if level == doctor.WARN else 0)


def test_doctor_cli_json_and_exit_codes(tmp_path, monkeypatch, capsys, no_container):
    monkeypatch.setenv("CB_DATA_DIR", str(tmp_path / "data"))
    monkeypatch.setenv("CB_PUBLIC_HOST", "8.8.8.8")
    assert cli.main(["doctor", "--json"]) == 2
    out = json.loads(capsys.readouterr().out)
    assert out["exit_code"] == 2
    assert any(c["name"] == "public_host" and c["level"] == "FAIL" for c in out["checks"])


def test_doctor_is_read_only(tmp_path, monkeypatch, in_container):
    s = _healthy(tmp_path, monkeypatch)
    _set_version(s.db_path, SCHEMA_VERSION - 1)
    before = sorted((p.relative_to(s.data_dir).as_posix(), p.stat().st_size) for p in s.data_dir.rglob("*")
                    if p.is_file() and not p.name.startswith("hub.db-"))
    doctor.run(s)
    after = sorted((p.relative_to(s.data_dir).as_posix(), p.stat().st_size) for p in s.data_dir.rglob("*")
                   if p.is_file() and not p.name.startswith("hub.db-"))
    assert before == after and schema_version_of(s.db_path) == SCHEMA_VERSION - 1  # never migrated by doctor


# ---- upgrade preflight and the automatic pre-migration backup -----------------------------------------------------

def _set_version(db_path, v: int) -> None:
    c = sqlite3.connect(str(db_path))
    c.execute(f"PRAGMA user_version={v}")
    c.commit()
    c.close()


def _old_db(tmp_path, monkeypatch):
    monkeypatch.setenv("CB_DATA_DIR", str(tmp_path / "data"))
    monkeypatch.setenv("CB_PUBLIC_HOST", LAN)
    monkeypatch.setenv("CB_MIN_FREE_DISK_BYTES", "0")
    monkeypatch.setenv("CB_BIND_HOST", "127.0.0.1")
    s = Settings()
    s.ensure_dirs()
    db = Database(s.db_path)
    db.run("INSERT INTO kv(key,value) VALUES('synthetic','x')")
    db.close()
    _set_version(s.db_path, SCHEMA_VERSION - 1)
    assert cli.main(["init-tls", "--ca-key-dir", str(tmp_path / "ca-offline")]) == 0
    return s


def test_serve_backs_up_before_migrating(tmp_path, monkeypatch, capsys):
    import uvicorn
    s = _old_db(tmp_path, monkeypatch)
    ran = []
    monkeypatch.setattr(uvicorn.Server, "run", lambda self, *a, **k: ran.append(True))
    assert cli.main(["serve"]) == 0 and ran
    backups = list((s.data_dir / "backups").glob(f"pre-migrate-v{SCHEMA_VERSION - 1}-to-v{SCHEMA_VERSION}-*.db"))
    assert len(backups) == 1
    assert backups[0].stat().st_mode & 0o777 == 0o600
    assert schema_version_of(backups[0]) == SCHEMA_VERSION - 1          # the untouched old database
    assert schema_version_of(s.db_path) == SCHEMA_VERSION               # then migrated by the app
    c = sqlite3.connect(str(backups[0]))
    assert c.execute("SELECT value FROM kv WHERE key='synthetic'").fetchone()[0] == "x"
    c.close()
    assert "pre-migration backup written" in capsys.readouterr().out
    # A second start has nothing to migrate and takes no further backup.
    assert cli.main(["serve"]) == 0
    assert len(list((s.data_dir / "backups").glob("pre-migrate-*.db"))) == 1


def test_serve_refuses_to_migrate_when_the_backup_fails(tmp_path, monkeypatch, capsys):
    import uvicorn
    s = _old_db(tmp_path, monkeypatch)
    monkeypatch.setattr(uvicorn.Server, "run", lambda self, *a, **k: pytest.fail("must not serve"))
    monkeypatch.setenv("CB_MIN_FREE_DISK_BYTES", str(1 << 62))  # no room for a backup
    assert cli.main(["serve"]) == 2
    assert "refusing to migrate" in capsys.readouterr().err
    assert schema_version_of(s.db_path) == SCHEMA_VERSION - 1          # not migrated
    assert not list((s.data_dir / "backups").glob("pre-migrate-*"))


def test_serve_can_skip_the_backup_explicitly(tmp_path, monkeypatch, capsys):
    import uvicorn
    s = _old_db(tmp_path, monkeypatch)
    monkeypatch.setattr(uvicorn.Server, "run", lambda self, *a, **k: None)
    monkeypatch.setenv("CB_PREMIGRATION_BACKUP", "false")
    assert cli.main(["serve"]) == 0
    assert "WITHOUT a backup" in capsys.readouterr().err
    assert not list((s.data_dir / "backups").glob("pre-migrate-*"))


def test_preflight_command(tmp_path, monkeypatch, capsys, no_container):
    s = _old_db(tmp_path, monkeypatch)
    assert cli.main(["preflight"]) == 0
    out = capsys.readouterr().out
    assert f"migration: v{SCHEMA_VERSION - 1} -> v{SCHEMA_VERSION}" in out and "preflight: ready" in out
    assert not list((s.data_dir / "backups").glob("pre-migrate-*"))     # report only
    assert cli.main(["preflight", "--backup"]) == 0
    assert len(list((s.data_dir / "backups").glob("pre-migrate-*.db"))) == 1
    assert schema_version_of(s.db_path) == SCHEMA_VERSION - 1          # preflight never migrates
    monkeypatch.setenv("CB_PUBLIC_HOST", "8.8.8.8")
    assert cli.main(["preflight"]) == 2
    assert "NOT ready" in capsys.readouterr().out


# ---- api_features and metrics -------------------------------------------------------------------------------------

def test_status_reports_api_features(paired):
    hub, dev, conn = paired
    st = hub.client.get("/api/v1/status", headers=dev).json()
    feats = st["api_features"]
    assert feats == sorted(feats)
    for f in ("pairing_v1", "visibility_v1", "tasks_v1", "dns_sans", "premigration_backup"):
        assert f in feats
    assert "private_gallery_v1" not in feats  # suspended


def test_metrics_are_aggregate_only(tmp_path, monkeypatch, capsys):
    h = Hub(tmp_path)
    _, conn = h.pair("connector")
    _, dev = h.pair("device")
    assets = synth_assets(5)
    assert h.client.post("/api/v1/connector/index", headers=conn, json={"assets": assets}).status_code == 200
    assert h.client.put(f"/api/v1/connector/assets/{assets[0]['id']}/thumb", headers=conn,
                        content=JPEG).status_code == 200
    h.heartbeat(conn)
    monkeypatch.setenv("CB_DATA_DIR", str(h.settings.data_dir))
    assert cli.main(["metrics"]) == 0
    text = capsys.readouterr().out
    assert "cloudbridge_assets 5" in text and "cloudbridge_thumbs 1" in text
    assert 'cloudbridge_clients{role="device",state="active"} 1' in text
    assert "cloudbridge_connector_online 1" in text and f"cloudbridge_schema_version {SCHEMA_VERSION}" in text
    for a in assets:
        assert a["id"] not in text
    for row in h.db.all("SELECT id FROM clients"):
        assert row["id"] not in text
    dest = tmp_path / "textfile" / "cloudbridge.prom"
    dest.parent.mkdir()
    assert cli.main(["metrics", "--textfile", str(dest)]) == 0
    assert dest.read_text().startswith("# HELP cloudbridge_build_info")
    assert not list(dest.parent.glob(".*tmp"))


# ---- encrypted backup / restore -----------------------------------------------------------------------------------

@pytest.fixture
def populated(tmp_path, monkeypatch):
    """A hub with synthetic data on disk: index rows, a thumbnail, TLS, a pending upload file, a tombstone."""
    h = Hub(tmp_path, public_host=LAN, tls_ip_sans=LAN)
    _, conn = h.pair("connector")
    h.pair("device")
    assets = synth_assets(3)
    assets[1]["filename"] = MARK.decode() + ".jpg"
    assert h.client.post("/api/v1/connector/index", headers=conn, json={"assets": assets}).status_code == 200
    thumb = JPEG + MARK
    assert h.client.put(f"/api/v1/connector/assets/{assets[0]['id']}/thumb", headers=conn,
                        content=thumb).status_code == 200
    tlsutil.init_tls(h.settings.tls_dir, h.settings.data_dir, [LAN], ca_key_dir=tmp_path / "ca-offline")
    up = h.settings.data_dir / "backup" / "client1" / "u1.bin"
    up.parent.mkdir(parents=True, mode=0o700)
    up.write_bytes(MARK * 4000)  # > one 64 KiB chunk
    (h.settings.data_dir / "cache" / "preview" / "skip.bin").write_bytes(b"cache is never archived")
    key = tmp_path / "offline-keys" / "backup.key"
    rec = backupcrypt.keygen(key, h.settings.data_dir)
    monkeypatch.setenv("CB_DATA_DIR", str(h.settings.data_dir))
    monkeypatch.setenv("CB_BACKUP_RECIPIENT", rec)
    monkeypatch.setenv("CB_PUBLIC_HOST", LAN)
    monkeypatch.setenv("CB_MIN_FREE_DISK_BYTES", "0")
    yield h, key, thumb, assets
    h.client.close()
    h.db.close()


def _archive(h, tmp_path, name="a.cbbk", extra=()):
    out = tmp_path / "offsite" / name
    assert cli.main(["backup-create", "--out", str(out), *extra]) == 0
    return out


def test_keygen_never_prints_the_secret_and_refuses_bad_locations(tmp_path, capsys, monkeypatch):
    data = tmp_path / "data"
    data.mkdir()
    monkeypatch.setenv("CB_DATA_DIR", str(data))
    assert cli.main(["backup-keygen", "--out", str(data / "k.key")]) == 2       # inside the data volume
    assert not (data / "k.key").exists()
    key = tmp_path / "keys" / "k.key"
    assert cli.main(["backup-keygen", "--out", str(key)]) == 0
    assert cli.main(["backup-keygen", "--out", str(key)]) == 2                   # never overwritten
    out = capsys.readouterr().out
    secret_line = [ln for ln in key.read_text().splitlines() if ln.startswith(backupcrypt.SECRET_PREFIX)][0]
    assert secret_line.split(":", 1)[1] not in out
    assert key.stat().st_mode & 0o777 == 0o600
    rec = out.split("CB_BACKUP_RECIPIENT on the hub): ")[1].split()[0]
    backupcrypt.parse_recipient(rec)
    with pytest.raises(BackupError, match="checksum"):
        backupcrypt.parse_recipient(rec[:-2] + ("A" if rec[-2] != "A" else "B") + rec[-1])


def test_restore_drill_round_trip(populated, tmp_path, capsys):
    h, key, thumb, assets = populated
    archive = _archive(h, tmp_path)
    assert archive.stat().st_mode & 0o777 == 0o600
    raw = archive.read_bytes()
    assert MARK not in raw and b"hub.db" not in raw and b"server.key" not in raw   # nothing readable
    assert not list((h.settings.data_dir / "tmp").iterdir())                      # plaintext DB copy removed
    # Drill: decrypt and check everything without restoring.
    assert cli.main(["backup-verify", "--archive", str(archive), "--identity", str(key)]) == 0
    out = capsys.readouterr().out
    assert "backup-verify: OK" in out and "assets 3" in out and "clients 2" in out
    assert not list((h.settings.data_dir / "tmp").iterdir())
    # Restore into a fresh data dir and compare.
    fresh = tmp_path / "restored"
    os.environ["CB_DATA_DIR"] = str(fresh)
    try:
        assert cli.main(["restore", "--archive", str(archive), "--identity", str(key)]) == 0
    finally:
        os.environ["CB_DATA_DIR"] = str(h.settings.data_dir)
    src, dst = h.settings.data_dir, fresh
    for rel in ("tls/ca.pem", "tls/server.key", "tls/server.pem", "backup/client1/u1.bin"):
        assert (src / rel).read_bytes() == (dst / rel).read_bytes(), rel
    tp = h.app.state.storage.thumb_path(assets[0]["id"]).relative_to(src)
    assert (dst / tp).read_bytes() == thumb
    assert not (dst / "cache" / "preview" / "skip.bin").exists() and not (dst / "backups").exists()
    assert (dst / "hub.db").stat().st_mode & 0o777 == 0o600 and dst.stat().st_mode & 0o777 == 0o700
    a = sqlite3.connect(str(src / "hub.db"))
    b = sqlite3.connect(str(dst / "hub.db"))
    q = "SELECT id, filename FROM assets ORDER BY id"
    assert a.execute(q).fetchall() == b.execute(q).fetchall()
    q = "SELECT id, token_hash FROM clients ORDER BY id"
    assert a.execute(q).fetchall() == b.execute(q).fetchall()
    a.close()
    b.close()
    # post-restore ran automatically: policy back to the default, revocation feed reset (every phone purges once).
    out = capsys.readouterr().out
    assert "restored " in out and "visibility policy reset" in out and "revocation feed reset" in out


def test_restore_refuses_existing_data_unless_forced(populated, tmp_path, capsys):
    h, key, _, _ = populated
    archive = _archive(h, tmp_path)
    target = tmp_path / "target"
    target.mkdir(mode=0o700)
    (target / "hub.db").write_bytes(b"current")
    os.environ["CB_DATA_DIR"] = str(target)
    try:
        assert cli.main(["restore", "--archive", str(archive), "--identity", str(key)]) == 2
        assert (target / "hub.db").read_bytes() == b"current"
        assert cli.main(["restore", "--archive", str(archive), "--identity", str(key), "--force",
                         "--no-post-restore"]) == 0
    finally:
        os.environ["CB_DATA_DIR"] = str(h.settings.data_dir)
    kept = list(target.glob(".pre-restore-*"))
    assert len(kept) == 1 and (kept[0] / "hub.db").read_bytes() == b"current"
    assert (target / "hub.db").read_bytes() != b"current"
    assert not list(target.glob(".restore-*"))


def test_tampered_truncated_or_foreign_archives_are_refused(populated, tmp_path):
    h, key, _, _ = populated
    archive = _archive(h, tmp_path)
    raw = archive.read_bytes()
    scratch = tmp_path / "scratch"
    scratch.mkdir()

    def verify(blob: bytes, ident=key):
        p = tmp_path / "offsite" / "t.cbbk"
        p.write_bytes(blob)
        return backupcrypt.verify_archive(p, ident, scratch, data_dir=h.settings.data_dir)

    hdr_end = len(backupcrypt.MAGIC) + 4 + int.from_bytes(raw[len(backupcrypt.MAGIC):len(backupcrypt.MAGIC) + 4],
                                                          "big")
    flipped = bytearray(raw)
    flipped[hdr_end + 70000] ^= 1                                   # inside the second chunk
    header_edit = raw.replace(b'"schema":', b'"schemb":', 1)
    cases = [bytes(flipped), raw[:hdr_end + (backupcrypt.CHUNK + backupcrypt.TAG)],   # cut at a chunk boundary
             raw[:-1], raw[:hdr_end], raw[:10], header_edit, b"not an archive"]
    for blob in cases:
        with pytest.raises(BackupError):
            verify(blob)
    assert verify(raw)["counts"]["assets"] == 3
    other = tmp_path / "other-keys" / "k.key"
    backupcrypt.keygen(other, h.settings.data_dir)
    with pytest.raises(BackupError, match="different backup key"):
        verify(raw, other)
    assert not [p for p in scratch.iterdir()]                       # staging always removed


def test_identity_location_rules(populated, tmp_path):
    h, key, _, _ = populated
    archive = _archive(h, tmp_path)
    scratch = tmp_path / "scratch"
    scratch.mkdir()
    beside = archive.parent / "backup.key"
    beside.write_bytes(key.read_bytes())
    os.chmod(beside, 0o600)
    with pytest.raises(BackupError, match="next to the backup"):
        backupcrypt.verify_archive(archive, beside, scratch)
    inside = h.settings.data_dir / "backup.key"
    inside.write_bytes(key.read_bytes())
    os.chmod(inside, 0o600)
    with pytest.raises(BackupError, match="inside the hub data volume"):
        backupcrypt.verify_archive(archive, inside, scratch, data_dir=h.settings.data_dir)
    os.chmod(key, 0o644)
    with pytest.raises(BackupError, match="group/other"):
        backupcrypt.verify_archive(archive, key, scratch)


def test_create_needs_a_recipient_and_never_overwrites(populated, tmp_path, monkeypatch):
    h, key, _, _ = populated
    archive = _archive(h, tmp_path)
    assert cli.main(["backup-create", "--out", str(archive)]) == 2
    monkeypatch.delenv("CB_BACKUP_RECIPIENT")
    assert cli.main(["backup-create", "--out", str(tmp_path / "offsite" / "b.cbbk")]) == 2
    # --no-uploads leaves pending uploads out.
    monkeypatch.setenv("CB_BACKUP_RECIPIENT", backupcrypt.recipient_string(
        backupcrypt.load_identity(key).public_key()))
    small = _archive(h, tmp_path, "small.cbbk", ["--no-uploads"])
    scratch = tmp_path / "scratch"
    scratch.mkdir()
    assert backupcrypt.verify_archive(small, key, scratch)["files"] < \
        backupcrypt.verify_archive(archive, key, scratch)["files"]
    # --out-dir (the compose backup service) names the archive itself; --out and --out-dir are exclusive.
    target = tmp_path / "backup-target"
    assert cli.main(["backup-create", "--out-dir", str(target)]) == 0
    assert len(list(target.glob("cloudbridge-*.cbbk"))) == 1
    assert cli.main(["backup-create", "--out-dir", str(target), "--out", str(target / "x.cbbk")]) == 2
    # Default location is the data volume's backups/, and prune-backups expires archives there too.
    assert cli.main(["backup-create"]) == 0
    made = list((h.settings.data_dir / "backups").glob("cloudbridge-*.cbbk"))
    assert len(made) == 1
    old = time.time() - 30 * 86400
    os.utime(made[0], (old, old))
    assert cli.main(["prune-backups", "--older-than", "14"]) == 0
    assert not made[0].exists()


def _evil_archive(tmp_path, key, members: list[tuple[str, bytes]], linkname: str | None = None):
    ident = backupcrypt.load_identity(key)
    p = tmp_path / "offsite" / "evil.cbbk"
    p.parent.mkdir(exist_ok=True)
    with open(p, "wb") as raw:
        enc = backupcrypt._Encryptor(raw, ident.public_key(), {"created_at": "x", "hub_version": "x", "schema": 5})
        with tarfile.open(fileobj=enc, mode="w|") as tar:
            for name, data in members:
                ti = tarfile.TarInfo(name)
                if linkname:
                    ti.type, ti.linkname = tarfile.SYMTYPE, linkname
                    tar.addfile(ti)
                else:
                    ti.size = len(data)
                    tar.addfile(ti, io.BytesIO(data))
        enc.finish()
    return p


@pytest.mark.parametrize("members,link", [
    ([("../escape", b"x")], None), ([("/abs", b"x")], None), ([("thumbs/../../x", b"x")], None),
    ([("tls/ca.key", b"x")], None), ([("random.txt", b"x")], None), ([("thumbs/aa/x.jpg", b"")], "/etc/passwd"),
    ([("hub.db", b"x"), ("hub.db", b"y")], None),
])
def test_restore_rejects_malicious_archive_entries(populated, tmp_path, members, link):
    h, key, _, _ = populated
    p = _evil_archive(tmp_path, key, members, link)
    target = tmp_path / "target"
    with pytest.raises(BackupError):
        backupcrypt.restore_archive(p, key, target)
    assert not (tmp_path / "escape").exists() and not (tmp_path / "offsite" / "escape").exists()
    assert not target.exists() or list(target.iterdir()) == []


def test_restore_rejects_manifest_mismatch(populated, tmp_path):
    h, key, _, _ = populated
    db = tmp_path / "x.db"
    sqlite3.connect(str(db)).close()
    manifest = json.dumps({"format": 1, "files": {"hub.db": {"sha256": "0" * 64, "size": 0}}}).encode()
    p = _evil_archive(tmp_path, key, [("hub.db", db.read_bytes()), ("manifest.json", manifest)])
    with pytest.raises(BackupError, match="manifest"):
        backupcrypt.restore_archive(p, key, tmp_path / "target")
