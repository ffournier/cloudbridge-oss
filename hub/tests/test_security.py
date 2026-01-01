# SPDX-FileCopyrightText: 2026 CloudBridge contributors
# SPDX-License-Identifier: AGPL-3.0-only

"""Regression tests for the security review findings (M1-M3, M5, L2-L8, thumbnail bucket)."""

import time

import pytest

from cloudbridge_hub.security import media_mime, parse_uint, valid_id, valid_sha256
from conftest import JPEG, Hub, rand_bytes, sha, synth_assets
from test_uploads import put, start, upload_all


# ---- M1: upload quota, reaper, revoke cleanup ----------------------------------------------------------------
def test_m1_queue_counts_received_bytes_not_declared(tmp_path):
    h = Hub(tmp_path, backup_queue_limit_bytes=10_000)
    _, d1 = h.pair("device")
    _, d2 = h.pair("device")
    a, b = rand_bytes(9000, seed=1), rand_bytes(9000, seed=2)
    u1 = start(h, d1, a).json()["upload_id"]
    # an untouched 9000-byte declaration reserves nothing globally, so another client can start
    r2 = start(h, d2, b)
    assert r2.status_code == 201
    assert h.client.get("/api/v1/status", headers=d1).json()["storage"]["backup_queue_bytes"] == 0
    assert put(h, d1, u1, 0, a[:2000]).status_code == 200
    assert h.client.get("/api/v1/status", headers=d1).json()["storage"]["backup_queue_bytes"] == 2000
    # 2000 received + a 9000-byte chunk would exceed the 10000-byte queue
    r = put(h, d2, r2.json()["upload_id"], 0, b)
    assert r.status_code == 507 and r.json()["error"]["code"] == "insufficient_storage"


def test_m1_per_client_open_upload_cap(tmp_path):
    h = Hub(tmp_path, max_open_uploads_per_client=2)
    _, dev = h.pair("device")
    assert start(h, dev, rand_bytes(10, seed=1)).status_code == 201
    assert start(h, dev, rand_bytes(10, seed=2)).status_code == 201
    r = start(h, dev, rand_bytes(10, seed=3))
    assert r.status_code == 409 and r.json()["error"]["code"] == "conflict"
    _, other = h.pair("device")
    assert start(h, other, rand_bytes(10, seed=3)).status_code == 201


def test_m1_reaper_fails_idle_uploads(tmp_path):
    h = Hub(tmp_path, upload_idle_timeout_s=0)
    cid, dev = h.pair("device")
    data = rand_bytes(5000, seed=4)
    uid = start(h, dev, data).json()["upload_id"]
    assert put(h, dev, uid, 0, data[:1000]).status_code == 200
    part = h.app.state.storage.backup_part(cid, uid)
    assert part.exists()
    time.sleep(0.02)
    reaped = h.app.state.reap_abandoned()
    assert (cid, uid) in reaped
    u = h.client.get(f"/api/v1/uploads/{uid}", headers=dev).json()
    assert u["state"] == "failed" and u["error"] == "abandoned" and u["received_bytes"] == 0
    assert not part.exists()
    assert h.db.one("SELECT file_deleted FROM uploads WHERE id=?", (uid,))["file_deleted"] == 1
    assert uid not in h.app.state.upload_locks
    # chunk to a reaped upload is refused; re-POST restarts it
    assert put(h, dev, uid, 0, data[:1000]).status_code == 409
    r = start(h, dev, data)
    assert r.json()["upload_id"] == uid and r.json()["state"] == "uploading"


def test_m1_reaper_leaves_recent_uploads(tmp_path):
    h = Hub(tmp_path, upload_idle_timeout_s=3600)
    _, dev = h.pair("device")
    uid = start(h, dev, rand_bytes(100, seed=5)).json()["upload_id"]
    assert h.app.state.reap_abandoned() == []
    assert h.client.get(f"/api/v1/uploads/{uid}", headers=dev).json()["state"] == "uploading"


def test_m1_revoke_cancels_and_deletes_pending_uploads(tmp_path, monkeypatch):
    from cloudbridge_hub import cli
    h = Hub(tmp_path)
    monkeypatch.setenv("CB_DATA_DIR", str(h.settings.data_dir))
    cid, dev = h.pair("device")
    _, conn = h.pair("connector")
    full = rand_bytes(3000, seed=6)
    uid_full = upload_all(h, dev, full)
    assert h.client.post(f"/api/v1/uploads/{uid_full}/complete", headers=dev).json()["state"] == "import_queued"
    partial = rand_bytes(3000, seed=7)
    uid_part = start(h, dev, partial).json()["upload_id"]
    put(h, dev, uid_part, 0, partial[:1000])
    st = h.app.state.storage
    assert st.backup_bin(cid, uid_full).exists() and st.backup_part(cid, uid_part).exists()
    jobs = h.client.get("/api/v1/connector/jobs?wait=0", headers=conn).json()["jobs"]
    assert jobs and jobs[0]["upload_id"] == uid_full
    assert cli.main(["revoke", cid]) == 0
    for uid in (uid_full, uid_part):
        row = h.db.one("SELECT state,error,file_deleted FROM uploads WHERE id=?", (uid,))
        assert (row["state"], row["error"], row["file_deleted"]) == ("failed", "client_revoked", 1)
    assert not st.backup_bin(cid, uid_full).exists() and not st.backup_part(cid, uid_part).exists()
    assert h.db.one("SELECT state FROM jobs WHERE id=?", (jobs[0]["job_id"],))["state"] == "failed"
    # the connector can neither fetch nor confirm the cancelled import
    assert h.client.get(f"/api/v1/connector/uploads/{uid_full}/content", headers=conn).status_code == 409
    assert h.client.post(f"/api/v1/connector/jobs/{jobs[0]['job_id']}/complete", headers=conn,
                         json={"ok": True, "photos_asset_id": "X1"}).status_code == 409


# ---- M2: per-route JSON limits and parser hardening ----------------------------------------------------------
def test_m2_pair_body_limit_4k(hub):
    big = {"code": "X", "platform": "android", "client_name": "", "app_version": "", "pad": "A" * 5000}
    r = hub.client.post("/api/v1/pair", json=big)
    assert r.status_code == 413 and r.json()["error"]["code"] == "payload_too_large"


def test_m2_streamed_body_without_content_length(hub):
    def gen():
        yield b'{"code":"X","platform":"android","pad":"'
        yield b"A" * 6000
        yield b'"}'
    r = hub.client.post("/api/v1/pair", content=gen())
    assert r.status_code == 413


def test_m2_small_routes_64k(paired):
    hub, dev, conn = paired
    r = hub.client.post("/api/v1/connector/heartbeat", headers=conn, json={"version": "x" * 70_000})
    assert r.status_code == 413
    r = hub.client.post("/api/v1/uploads", headers=dev, json={"sha256": "0" * 64, "size": 1, "pad": "x" * 70_000})
    assert r.status_code == 413
    # the index route keeps its large limit
    r = hub.client.post("/api/v1/connector/index", headers=conn, json={"assets": synth_assets(500)})
    assert r.status_code == 200


def test_m2_deep_nesting_and_nan_are_400(paired):
    hub, _, conn = paired
    deep = b'{"assets":' + b"[" * 100_000 + b"]" * 100_000 + b"}"
    r = hub.client.post("/api/v1/connector/index", headers=conn, content=deep)
    assert r.status_code == 400 and r.json()["error"]["code"] == "invalid"
    r = hub.client.post("/api/v1/connector/heartbeat", headers=conn,
                        content=b'{"version":"x","photos_authorized":NaN}')
    assert r.status_code == 400
    r = hub.client.post("/api/v1/connector/heartbeat", headers=conn, content=b"\xff\xfe")
    assert r.status_code == 400


# ---- M3: global pairing limit -------------------------------------------------------------------------------
def test_m3_global_pair_limit(tmp_path):
    h = Hub(tmp_path, rate_pair_per_min=100, rate_pair_global_per_2min=3)
    codes = [h.client.post("/api/v1/pair", json={"code": "NNNNNNNNNN", "platform": "android"}).status_code
             for _ in range(5)]
    assert codes[:3] == [401] * 3 and codes[3:] == [429, 429]


# ---- M5: fullmatch validation, normalised captured_at --------------------------------------------------------
def test_m5_trailing_newline_rejected():
    assert valid_id("ABCDEF") and not valid_id("ABCDEF\n") and not valid_id("ABC/..")
    assert valid_sha256("0" * 64) and not valid_sha256("0" * 63 + "\n") and not valid_sha256("0" * 64 + "\n")


def test_m5_api_rejects_newline_ids(paired):
    hub, dev, conn = paired
    a = synth_assets(1)
    a[0]["id"] = "ABCDEF\n"
    assert hub.client.post("/api/v1/connector/index", headers=conn, json={"assets": a}).status_code == 422
    r = hub.client.post("/api/v1/uploads", headers=dev, json={"sha256": "a" * 63 + "\n", "size": 10})
    assert r.status_code == 400
    r = hub.client.put("/api/v1/uploads/x/chunk?offset=0", headers={**dev, "X-Chunk-SHA256": "a" * 63 + "\n"},
                       content=b"x")
    assert r.status_code in (400, 404)


def test_m5_captured_at_normalised(paired):
    hub, dev, _ = paired
    uid = start(hub, dev, rand_bytes(10, seed=9), captured_at="2026-11-25T12:00:00+02:00").json()["upload_id"]
    assert hub.db.one("SELECT captured_at FROM uploads WHERE id=?", (uid,))["captured_at"] == "2026-11-25T10:00:00.000Z"
    assert start(hub, dev, rand_bytes(10, seed=10), captured_at="yesterday").status_code == 400


# ---- L2 / L3: strict integers and bounds --------------------------------------------------------------------
@pytest.mark.parametrize("bad", ["-1", "1e3", " 12", "12\n", "٣", "", "1" * 19, "0x10"])
def test_l2_parse_uint_rejects(bad):
    with pytest.raises(ValueError):
        parse_uint(bad)


def test_l2_parse_uint_ok():
    assert parse_uint("0") == 0 and parse_uint("8388608") == 8388608 and parse_uint(None) is None


def test_l3_size_bounds(paired):
    hub, dev, conn = paired
    r = hub.client.post("/api/v1/uploads", headers=dev, json={"sha256": "0" * 64, "size": 2 ** 53 + 1})
    assert r.status_code == 422
    a = synth_assets(1)
    a[0]["width"] = 2 ** 53 + 1
    assert hub.client.post("/api/v1/connector/index", headers=conn, json={"assets": a}).status_code == 422
    a[0]["width"] = -5
    assert hub.client.post("/api/v1/connector/index", headers=conn, json={"assets": a}).status_code == 422
    assert hub.client.put(f"/api/v1/uploads/x/chunk?offset={2 ** 53 + 1}", headers=dev,
                          content=b"x").status_code == 400


# ---- L4 and the thumbnail bucket ---------------------------------------------------------------------------
def test_l4_ip_bucket_applies_before_auth(tmp_path):
    h = Hub(tmp_path, rate_ip_per_min=5)
    codes = [h.client.get("/healthz").status_code for _ in range(7)]
    assert codes[:5] == [200] * 5 and codes[-1] == 429


def test_l4_token_bucket_keyed_by_client(tmp_path):
    h = Hub(tmp_path, rate_general_per_min=3)
    _, a = h.pair("device")
    _, b = h.pair("device")
    assert [h.client.get("/api/v1/me", headers=a).status_code for _ in range(4)] == [200, 200, 200, 429]
    assert h.client.get("/api/v1/me", headers=b).status_code == 200
    # unverified tokens do not get a fresh general bucket: they hit the auth-failure path
    assert h.client.get("/api/v1/me", headers={"Authorization": "Bearer random"}).status_code == 401


def test_thumb_bucket_separate_from_general(tmp_path):
    h = Hub(tmp_path, rate_general_per_min=5, rate_thumb_per_min=1000)
    _, dev = h.pair("device")
    _, conn = h.pair("connector")
    a = synth_assets(1)
    h.client.post("/api/v1/connector/index", headers=conn, json={"assets": a})
    h.client.put(f"/api/v1/connector/assets/{a[0]['id']}/thumb", headers=conn, content=JPEG)
    assert all(h.client.get(f"/api/v1/assets/{a[0]['id']}/thumb", headers=dev).status_code == 200
               for _ in range(40))
    codes = [h.client.get("/api/v1/me", headers=dev).status_code for _ in range(7)]
    assert codes[:5] == [200] * 5 and 429 in codes


# ---- L5: upload locks pruned on terminal states --------------------------------------------------------------
def test_l5_locks_pruned(paired):
    hub, dev, conn = paired
    data = rand_bytes(2000, seed=11)
    r = hub.client.post("/api/v1/uploads", headers=dev, json={"sha256": sha(b"other"), "size": len(data)})
    uid = r.json()["upload_id"]
    put(hub, dev, uid, 0, data)
    assert hub.client.post(f"/api/v1/uploads/{uid}/complete", headers=dev).json()["state"] == "failed"
    assert uid not in hub.app.state.upload_locks
    uid2 = upload_all(hub, dev, rand_bytes(2000, seed=12))
    hub.client.post(f"/api/v1/uploads/{uid2}/complete", headers=dev)
    job = hub.client.get("/api/v1/connector/jobs?wait=0", headers=conn).json()["jobs"][0]
    hub.client.post(f"/api/v1/connector/jobs/{job['job_id']}/complete", headers=conn,
                    json={"ok": True, "photos_asset_id": "P1"})
    assert uid2 not in hub.app.state.upload_locks


# ---- L6: headers and MIME -----------------------------------------------------------------------------------
def test_l6_security_headers(paired):
    hub, dev, conn = paired
    r = hub.client.get("/api/v1/me", headers=dev)
    assert r.headers["x-content-type-options"] == "nosniff" and r.headers["cache-control"] == "no-store"
    r = hub.client.get("/api/v1/me")
    assert r.status_code == 401 and r.headers["x-content-type-options"] == "nosniff"
    assert r.headers["cache-control"] == "no-store"
    a = synth_assets(1)
    hub.client.post("/api/v1/connector/index", headers=conn, json={"assets": a})
    hub.client.put(f"/api/v1/connector/assets/{a[0]['id']}/thumb", headers=conn, content=JPEG)
    r = hub.client.get(f"/api/v1/assets/{a[0]['id']}/thumb", headers=dev)
    assert r.headers["x-content-type-options"] == "nosniff"
    assert r.headers["cache-control"].startswith("private")


def test_l6_original_mime_forced(paired):
    hub, dev, conn = paired
    a = synth_assets(1)
    hub.client.post("/api/v1/connector/index", headers=conn, json={"assets": a})
    hub.heartbeat(conn)
    hub.client.get(f"/api/v1/assets/{a[0]['id']}/original", headers=dev)
    job = hub.client.get("/api/v1/connector/jobs?wait=0", headers=conn).json()["jobs"][0]
    body = b"<html><script>alert(1)</script></html>"
    hub.client.put(f"/api/v1/connector/jobs/{job['job_id']}/content",
                   headers={**conn, "Content-Type": "text/html", "X-Content-SHA256": sha(body)}, content=body)
    r = hub.client.get(f"/api/v1/assets/{a[0]['id']}/original", headers=dev)
    assert r.status_code == 200 and r.headers["content-type"] == "application/octet-stream"
    assert r.headers["x-content-type-options"] == "nosniff"
    assert media_mime("image/heic") == "image/heic" and media_mime("video/quicktime") == "video/quicktime"
    assert media_mime("application/javascript") == "application/octet-stream"
    assert media_mime("image/svg+xml") == "image/svg+xml"


# ---- L8: job status scoped and generic ----------------------------------------------------------------------
def test_l8_job_status_scoped_to_requester(paired):
    hub, dev, conn = paired
    _, dev2 = hub.pair("device")
    a = synth_assets(1)
    hub.client.post("/api/v1/connector/index", headers=conn, json={"assets": a})
    hub.heartbeat(conn)
    jid = hub.client.get(f"/api/v1/assets/{a[0]['id']}/preview", headers=dev).json()["job_id"]
    assert hub.client.get(f"/api/v1/jobs/{jid}", headers=dev).status_code == 200
    assert hub.client.get(f"/api/v1/jobs/{jid}", headers=dev2).status_code == 404
    # requesting the same asset makes dev2 a watcher of the same job
    assert hub.client.get(f"/api/v1/assets/{a[0]['id']}/preview", headers=dev2).json()["job_id"] == jid
    assert hub.client.get(f"/api/v1/jobs/{jid}", headers=dev2).status_code == 200
    hub.client.get("/api/v1/connector/jobs?wait=0", headers=conn)
    hub.client.post(f"/api/v1/connector/jobs/{jid}/complete", headers=conn,
                    json={"ok": False, "error": "/Users/someone/Pictures/secret.heic not found"})
    assert hub.client.get(f"/api/v1/jobs/{jid}", headers=dev).json() == {"state": "failed", "error": "job_failed"}
