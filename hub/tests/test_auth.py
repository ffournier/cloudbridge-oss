# SPDX-FileCopyrightText: 2026 CloudBridge contributors
# SPDX-License-Identifier: AGPL-3.0-only

import time

from cloudbridge_hub import tlsutil
from conftest import Hub


def test_healthz_and_ca_no_auth(hub, tmp_path):
    assert hub.client.get("/healthz").json() == {"ok": True}
    assert hub.client.get("/api/v1/ca").status_code == 503  # TLS not initialised in this data dir
    tlsutil.init_tls(hub.settings.tls_dir, hub.settings.data_dir, ["192.168.50.10"],
                     ca_key_dir=tmp_path / "ca-offline")
    r = hub.client.get("/api/v1/ca")
    assert r.status_code == 200
    assert r.headers["content-type"].startswith("application/x-pem-file")
    assert b"BEGIN CERTIFICATE" in r.content
    for name in ("ca.pem", "server.key", "server.pem"):
        assert (hub.settings.tls_dir / name).stat().st_mode & 0o777 == 0o600
    assert not (hub.settings.tls_dir / "ca.key").exists()
    info = tlsutil.server_cert_info(hub.settings.tls_dir)
    assert set(info["ip_sans"]) == {"192.168.50.10", "127.0.0.1"}
    assert len(tlsutil.ca_fingerprint(hub.settings.tls_dir)) == 64


def test_pair_success_and_me(hub):
    cid, h = hub.pair("device")
    r = hub.client.get("/api/v1/me", headers=h)
    assert r.status_code == 200
    assert r.json()["client_id"] == cid and r.json()["role"] == "device"
    # Token stored only as a hash.
    row = hub.db.one("SELECT token_hash FROM clients WHERE id=?", (cid,))
    assert len(row["token_hash"]) == 64
    assert h["Authorization"].split()[1] not in row["token_hash"]


def test_pair_token_format(hub):
    code = hub.code("device")
    r = hub.client.post("/api/v1/pair", json={"code": code, "platform": "android"})
    tok = r.json()["token"]
    import base64
    assert len(base64.urlsafe_b64decode(tok + "=" * (-len(tok) % 4))) == 32


def test_pair_single_use(hub):
    code = hub.code("device")
    body = {"code": code, "client_name": "x", "platform": "android", "app_version": "1"}
    assert hub.client.post("/api/v1/pair", json=body).status_code == 201
    r = hub.client.post("/api/v1/pair", json=body)
    assert r.status_code == 401
    assert r.json()["error"]["code"] == "unauthorized"


def test_pair_wrong_code(hub):
    hub.code("device")
    r = hub.client.post("/api/v1/pair", json={"code": "WRONGCODE1", "platform": "android"})
    assert r.status_code == 401


def test_pair_expired(hub):
    code = hub.code("device", ttl=-1)
    r = hub.client.post("/api/v1/pair", json={"code": code, "platform": "android"})
    assert r.status_code == 401


def test_pair_code_case_insensitive(hub):
    code = hub.code("device", code="ABCDE12345")
    r = hub.client.post("/api/v1/pair", json={"code": "abcde-12345", "platform": "android"})
    assert r.status_code == 201


def test_pair_rate_limit(tmp_path):
    h = Hub(tmp_path, rate_pair_per_min=5)
    for _ in range(5):
        assert h.client.post("/api/v1/pair", json={"code": "NOPE000000", "platform": "android"}).status_code == 401
    r = h.client.post("/api/v1/pair", json={"code": "NOPE000000", "platform": "android"})
    assert r.status_code == 429
    assert r.json()["error"]["code"] == "rate_limited"
    assert int(r.headers["Retry-After"]) >= 1


def test_pair_invalid_body(hub):
    assert hub.client.post("/api/v1/pair", content=b"not json").status_code == 400
    assert hub.client.post("/api/v1/pair", json={"code": "X", "platform": "windows"}).status_code == 422


def test_missing_and_bad_token(hub):
    assert hub.client.get("/api/v1/me").status_code == 401
    r = hub.client.get("/api/v1/me", headers={"Authorization": "Bearer nope"})
    assert r.status_code == 401
    assert r.json() == {"error": {"code": "unauthorized", "message": "missing, invalid or revoked token"}}


def test_role_scoping(paired):
    hub, dev, conn = paired
    assert hub.client.get("/api/v1/status", headers=dev).status_code == 200
    assert hub.client.get("/api/v1/status", headers=conn).status_code == 200
    device_only = [("GET", "/api/v1/assets"), ("GET", "/api/v1/albums"), ("GET", "/api/v1/assets/summary/by-month"),
                   ("GET", "/api/v1/uploads"), ("POST", "/api/v1/uploads")]
    connector_only = [("POST", "/api/v1/connector/heartbeat"), ("POST", "/api/v1/connector/index"),
                      ("GET", "/api/v1/connector/index/state"), ("GET", "/api/v1/connector/thumbs/missing"),
                      ("GET", "/api/v1/connector/jobs?wait=0")]
    for m, p in device_only:
        r = hub.client.request(m, p, headers=conn, json={})
        assert r.status_code == 403, (m, p, r.status_code)
        assert r.json()["error"]["code"] == "forbidden"
    for m, p in connector_only:
        r = hub.client.request(m, p, headers=dev, json={})
        assert r.status_code == 403, (m, p, r.status_code)


def test_revocation_immediate(paired):
    hub, dev, _ = paired
    cid = hub.client.get("/api/v1/me", headers=dev).json()["client_id"]
    hub.db.run("UPDATE clients SET revoked_at='2026-11-25T00:00:00Z' WHERE id=?", (cid,))
    r = hub.client.get("/api/v1/me", headers=dev)
    assert r.status_code == 401


def test_cli_revoke_and_pair(tmp_path, monkeypatch, capsys):
    from cloudbridge_hub import cli
    h = Hub(tmp_path)
    monkeypatch.setenv("CB_DATA_DIR", str(h.settings.data_dir))
    monkeypatch.setenv("CB_PUBLIC_HOST", "192.168.50.10")  # synthetic LAN address
    assert cli.main(["init-tls"]) == 2  # refuses to create a CA without an offline key dir
    assert cli.main(["init-tls", "--ca-key-dir", str(tmp_path / "ca-offline")]) == 0
    assert cli.main(["pair", "--role", "device", "--name", "Phone", "--no-qr"]) == 0
    out = capsys.readouterr().out
    code = out.split("Pairing code")[1].split(":")[1].split()[0]
    fp = tlsutil.ca_fingerprint(h.settings.tls_dir)
    assert f"cloudbridge://pair?v=1&host=192.168.50.10&port=8640&code={code}&ca={fp}" in out
    assert len(code) == 10
    r = h.client.post("/api/v1/pair", json={"code": code, "platform": "android"})
    assert r.status_code == 201
    cid = r.json()["client_id"]
    hdr = {"Authorization": f"Bearer {r.json()['token']}"}
    assert h.client.get("/api/v1/me", headers=hdr).status_code == 200
    assert cli.main(["revoke", cid]) == 0
    assert h.client.get("/api/v1/me", headers=hdr).status_code == 401
    assert cli.main(["clients"]) == 0
    assert "revoked" in capsys.readouterr().out


def test_general_rate_limit(tmp_path):
    h = Hub(tmp_path, rate_general_per_min=10)
    _, dev = h.pair("device")
    codes = [h.client.get("/api/v1/me", headers=dev).status_code for _ in range(15)]
    assert 429 in codes
    assert codes[:5] == [200] * 5


def test_authfail_rate_limit_per_ip_and_token_prefix(tmp_path):
    h = Hub(tmp_path, rate_authfail_per_min=3, rate_authfail_ip_per_min=100)
    bad = {"Authorization": "Bearer same-bad-token"}
    codes = [h.client.get("/api/v1/me", headers=bad).status_code for _ in range(4)]
    assert codes == [401, 401, 401, 429]
    # a different presented token from the same IP has its own bucket (shared NAT / Twingate address)
    assert h.client.get("/api/v1/me", headers={"Authorization": "Bearer other"}).status_code == 401


def test_authfail_rate_limit_per_ip_spray(tmp_path):
    h = Hub(tmp_path, rate_authfail_per_min=100, rate_authfail_ip_per_min=4)
    codes = [h.client.get("/api/v1/me", headers={"Authorization": f"Bearer bad{i}"}).status_code for i in range(6)]
    assert codes[:4] == [401] * 4 and codes[-1] == 429


def test_json_body_limit(tmp_path):
    h = Hub(tmp_path, max_json_bytes=1000)
    _, conn = h.pair("connector")
    r = h.client.post("/api/v1/connector/index", headers=conn, content=b"{" + b" " * 2000 + b"}")
    assert r.status_code == 413
    assert r.json()["error"]["code"] == "payload_too_large"


def test_audit_log_has_no_sensitive_fields(paired):
    import json
    import logging

    hub, dev, conn = paired
    records = []

    class Grab(logging.Handler):
        def emit(self, record):
            records.append(record.getMessage())

    lg = logging.getLogger("cloudbridge.audit")
    g = Grab()
    lg.addHandler(g)
    try:
        from conftest import synth_assets
        a = synth_assets(1)[0]
        a["filename"] = "SECRET_NAME.HEIC"
        a["location"] = {"lat": 12.3456, "lon": 65.4321}
        hub.client.post("/api/v1/connector/index", headers=conn, json={"assets": [a]})
        hub.client.get(f"/api/v1/assets/{a['id']}", headers=dev)
        hub.client.get("/api/v1/me", headers={"Authorization": "Bearer wrong-token-value"})
    finally:
        lg.removeHandler(g)
    out = "\n".join(records)
    assert records, "audit lines expected"
    for line in records:
        rec = json.loads(line)
        assert {"event", "client_id", "status"} <= rec.keys()
    token = dev["Authorization"].split()[1]
    for bad in ("SECRET_NAME", token, "wrong-token-value", "12.3456", "65.4321"):
        assert bad not in out
