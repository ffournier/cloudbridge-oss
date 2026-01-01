# SPDX-FileCopyrightText: 2026 CloudBridge contributors
# SPDX-License-Identifier: AGPL-3.0-only

from conftest import Hub, rand_bytes, sha


def start(hub, dev, data, **extra):
    body = {"sha256": sha(data), "size": len(data), "filename": "synthetic.bin", "mime": "image/jpeg",
            "captured_at": "2026-11-25T10:00:00Z", "media_type": "image", "device_media_id": "m1", **extra}
    return hub.client.post("/api/v1/uploads", headers=dev, json=body)


def put(hub, dev, uid, offset, chunk, digest=None):
    return hub.client.put(f"/api/v1/uploads/{uid}/chunk?offset={offset}", headers={
        **dev, "X-Chunk-SHA256": digest or sha(chunk), "Content-Type": "application/octet-stream"}, content=chunk)


def upload_all(hub, dev, data, chunk=1 << 20):
    r = start(hub, dev, data)
    uid = r.json()["upload_id"]
    off = r.json()["received_bytes"]
    while off < len(data):
        c = data[off:off + chunk]
        rr = put(hub, dev, uid, off, c)
        assert rr.status_code == 200, rr.text
        off = rr.json()["received_bytes"]
    return uid


def test_full_upload_happy_path(paired):
    hub, dev, _ = paired
    data = rand_bytes(3 * (1 << 20) + 123, seed=1)
    r = start(hub, dev, data)
    assert r.status_code == 201
    assert r.json()["state"] == "uploading" and r.json()["received_bytes"] == 0
    uid = upload_all(hub, dev, data)
    r = hub.client.post(f"/api/v1/uploads/{uid}/complete", headers=dev)
    assert r.status_code == 200 and r.json()["state"] == "import_queued"
    cid = hub.client.get("/api/v1/me", headers=dev).json()["client_id"]
    st = hub.app.state.storage
    assert st.backup_bin(cid, uid).exists() and not st.backup_part(cid, uid).exists()
    assert st.backup_bin(cid, uid).stat().st_mode & 0o777 == 0o600
    assert st.backup_bin(cid, uid).read_bytes() == data
    g = hub.client.get(f"/api/v1/uploads/{uid}", headers=dev).json()
    assert set(g) >= {"upload_id", "state", "received_bytes", "photos_asset_id", "error", "updated_at"}


def test_idempotent_repost(paired):
    hub, dev, _ = paired
    data = rand_bytes(5000, seed=2)
    r1 = start(hub, dev, data)
    assert r1.status_code == 201
    uid = r1.json()["upload_id"]
    assert put(hub, dev, uid, 0, data[:2000]).status_code == 200
    r2 = start(hub, dev, data)
    assert r2.status_code == 200
    assert r2.json()["upload_id"] == uid and r2.json()["received_bytes"] == 2000
    # another device with the same file gets its own record
    _, dev2 = hub.pair("device")
    assert start(hub, dev2, data).status_code == 201


def test_resume_wrong_offset_409(paired):
    hub, dev, _ = paired
    data = rand_bytes(10_000, seed=3)
    uid = start(hub, dev, data).json()["upload_id"]
    assert put(hub, dev, uid, 0, data[:4000]).status_code == 200
    r = put(hub, dev, uid, 0, data[:4000])
    assert r.status_code == 409 and r.json()["received_bytes"] == 4000
    assert r.json()["error"]["code"] == "conflict"
    r = put(hub, dev, uid, 6000, data[6000:])
    assert r.status_code == 409 and r.json()["received_bytes"] == 4000
    assert put(hub, dev, uid, 4000, data[4000:]).status_code == 200
    assert hub.client.post(f"/api/v1/uploads/{uid}/complete", headers=dev).json()["state"] == "import_queued"


def test_chunk_hash_mismatch_rolls_back(paired):
    hub, dev, _ = paired
    data = rand_bytes(8000, seed=4)
    uid = start(hub, dev, data).json()["upload_id"]
    assert put(hub, dev, uid, 0, data[:3000]).status_code == 200
    r = put(hub, dev, uid, 3000, data[3000:6000], digest="0" * 64)
    assert r.status_code == 400 and "chunk_sha256_mismatch" in r.json()["error"]["message"]
    assert hub.client.get(f"/api/v1/uploads/{uid}", headers=dev).json()["received_bytes"] == 3000
    cid = hub.client.get("/api/v1/me", headers=dev).json()["client_id"]
    assert hub.app.state.storage.backup_part(cid, uid).stat().st_size == 3000
    assert put(hub, dev, uid, 3000, data[3000:]).status_code == 200
    assert hub.client.post(f"/api/v1/uploads/{uid}/complete", headers=dev).json()["state"] == "import_queued"
    # missing header
    r = hub.client.put(f"/api/v1/uploads/{uid}/chunk?offset=0", headers=dev, content=b"x")
    assert r.status_code == 400


def test_whole_file_mismatch(paired):
    hub, dev, _ = paired
    data = rand_bytes(4000, seed=5)
    wrong = sha(b"something else")
    r = hub.client.post("/api/v1/uploads", headers=dev, json={"sha256": wrong, "size": len(data),
                                                               "media_type": "image"})
    uid = r.json()["upload_id"]
    assert put(hub, dev, uid, 0, data).status_code == 200
    r = hub.client.post(f"/api/v1/uploads/{uid}/complete", headers=dev)
    assert r.json()["state"] == "failed" and r.json()["error"] == "sha256_mismatch"
    cid = hub.client.get("/api/v1/me", headers=dev).json()["client_id"]
    st = hub.app.state.storage
    assert not st.backup_part(cid, uid).exists() and not st.backup_bin(cid, uid).exists()
    # re-POST of a failed upload restarts it from zero with the same id
    r = hub.client.post("/api/v1/uploads", headers=dev, json={"sha256": wrong, "size": len(data),
                                                               "media_type": "image"})
    assert r.status_code == 200 and r.json()["upload_id"] == uid
    assert r.json()["state"] == "uploading" and r.json()["received_bytes"] == 0


def test_complete_before_all_bytes(paired):
    hub, dev, _ = paired
    data = rand_bytes(4000, seed=6)
    uid = start(hub, dev, data).json()["upload_id"]
    put(hub, dev, uid, 0, data[:100])
    r = hub.client.post(f"/api/v1/uploads/{uid}/complete", headers=dev)
    assert r.status_code == 409 and r.json()["received_bytes"] == 100


def test_size_limits(tmp_path):
    h = Hub(tmp_path, max_upload_bytes=10_000, max_chunk_bytes=1000, max_reserved_bytes_per_client=15_000)
    _, dev = h.pair("device")
    assert start(h, dev, rand_bytes(10_001)).status_code == 413
    data = rand_bytes(9000, seed=7)
    uid = start(h, dev, data).json()["upload_id"]
    r = put(h, dev, uid, 0, data[:1001])
    assert r.status_code == 413 and r.json()["error"]["code"] == "payload_too_large"
    assert h.client.get(f"/api/v1/uploads/{uid}", headers=dev).json()["received_bytes"] == 0
    # beyond declared size
    small = rand_bytes(500, seed=8)
    uid2 = start(h, dev, small).json()["upload_id"]
    assert put(h, dev, uid2, 0, rand_bytes(600, seed=9)).status_code == 400
    # per-client reserved bytes: 9000 + 500 open; another 9000 would exceed 15000
    r = start(h, dev, rand_bytes(9000, seed=10))
    assert r.status_code == 507 and r.json()["error"]["code"] == "insufficient_storage"


def test_min_free_disk_refuses_writes(tmp_path):
    h = Hub(tmp_path, min_free_disk_bytes=1 << 62)
    _, dev = h.pair("device")
    _, conn = h.pair("connector")
    assert start(h, dev, rand_bytes(100)).status_code == 507
    from conftest import JPEG, synth_assets
    a = synth_assets(1)
    h.client.post("/api/v1/connector/index", headers=conn, json={"assets": a})
    r = h.client.put(f"/api/v1/connector/assets/{a[0]['id']}/thumb", headers=conn, content=JPEG)
    assert r.status_code == 507


def test_uploads_since_and_isolation(paired):
    hub, dev, _ = paired
    d1 = rand_bytes(100, seed=11)
    start(hub, dev, d1)
    t = hub.client.get("/api/v1/uploads", headers=dev).json()
    assert len(t["uploads"]) == 1
    since = t["server_time"]
    assert hub.client.get("/api/v1/uploads", headers=dev, params={"since": since}).json()["uploads"] == []
    start(hub, dev, rand_bytes(100, seed=12))
    assert len(hub.client.get("/api/v1/uploads", headers=dev, params={"since": since}).json()["uploads"]) == 1
    _, dev2 = hub.pair("device")
    assert hub.client.get("/api/v1/uploads", headers=dev2).json()["uploads"] == []
    uid = t["uploads"][0]["upload_id"]
    assert hub.client.get(f"/api/v1/uploads/{uid}", headers=dev2).status_code == 404
    assert put(hub, dev2, uid, 0, d1).status_code == 404
