# SPDX-FileCopyrightText: 2026 CloudBridge contributors
# SPDX-License-Identifier: AGPL-3.0-only

from conftest import Hub, rand_bytes, sha, synth_assets
from test_uploads import upload_all


def setup_asset(hub, conn, n=1):
    a = synth_assets(n)
    r = hub.client.post("/api/v1/connector/index", headers=conn, json={"assets": a})
    assert r.status_code == 200
    return [x["id"] for x in a]


def fulfil(hub, conn, job, data, ctype="image/jpeg", filename="IMG_1.JPG"):
    return hub.client.put(f"/api/v1/connector/jobs/{job['job_id']}/content", headers={
        **conn, "Content-Type": ctype, "X-Content-SHA256": sha(data), "X-Filename": filename}, content=data)


def test_preview_offline_503(paired):
    hub, dev, conn = paired
    aid = setup_asset(hub, conn)[0]
    r = hub.client.get(f"/api/v1/assets/{aid}/preview", headers=dev)
    assert r.status_code == 503 and r.json()["error"]["code"] == "connector_offline"
    assert hub.client.get(f"/api/v1/assets/{aid}/original", headers=dev).status_code == 503
    assert hub.client.get("/api/v1/assets/NOPE/preview", headers=dev).status_code == 404


def test_preview_job_end_to_end(paired):
    hub, dev, conn = paired
    aid = setup_asset(hub, conn)[0]
    hub.heartbeat(conn)
    r = hub.client.get(f"/api/v1/assets/{aid}/preview", headers=dev)
    assert r.status_code == 202
    job_id = r.json()["job_id"]
    assert r.json()["retry_after_s"] >= 1 and "retry-after" in r.headers
    # a repeat request reuses the same job
    assert hub.client.get(f"/api/v1/assets/{aid}/preview", headers=dev).json()["job_id"] == job_id
    assert hub.client.get(f"/api/v1/jobs/{job_id}", headers=dev).json()["state"] == "pending"
    assert hub.heartbeat(conn)["jobs_pending"] == 1
    jobs = hub.client.get("/api/v1/connector/jobs?wait=1", headers=conn).json()["jobs"]
    assert jobs == [{"job_id": job_id, "kind": "fetch_preview", "asset_id": aid, "upload_id": None}]
    assert hub.client.get(f"/api/v1/jobs/{job_id}", headers=dev).json()["state"] == "running"
    # not handed out twice
    assert hub.client.get("/api/v1/connector/jobs?wait=0", headers=conn).json()["jobs"] == []
    data = b"\xff\xd8\xff" + rand_bytes(50_000, seed=1)
    bad = hub.client.put(f"/api/v1/connector/jobs/{job_id}/content",
                         headers={**conn, "X-Content-SHA256": "0" * 64}, content=data)
    assert bad.status_code == 400
    assert fulfil(hub, conn, jobs[0], data).status_code == 200
    assert hub.client.post(f"/api/v1/connector/jobs/{job_id}/complete", headers=conn,
                           json={"ok": True, "photos_asset_id": None, "error": None}).status_code == 200
    assert hub.client.get(f"/api/v1/jobs/{job_id}", headers=dev).json() == {"state": "done", "error": None}
    r = hub.client.get(f"/api/v1/assets/{aid}/preview", headers=dev)
    assert r.status_code == 200 and r.content == data and r.headers["content-type"] == "image/jpeg"
    assert r.headers["x-content-sha256"] == sha(data)
    # cache hit works even with the connector offline
    hub.db.kv_set("connector_last_heartbeat", 0)
    assert hub.client.get(f"/api/v1/assets/{aid}/preview", headers=dev).status_code == 200


def test_original_range_requests(paired):
    hub, dev, conn = paired
    aid = setup_asset(hub, conn)[0]
    hub.heartbeat(conn)
    job_id = hub.client.get(f"/api/v1/assets/{aid}/original", headers=dev).json()["job_id"]
    job = hub.client.get("/api/v1/connector/jobs?wait=0", headers=conn).json()["jobs"][0]
    assert job["job_id"] == job_id and job["kind"] == "fetch_original"
    data = rand_bytes(300_000, seed=2)
    assert fulfil(hub, conn, job, data, ctype="image/heic", filename="IMG_0002.HEIC").status_code == 200
    r = hub.client.get(f"/api/v1/assets/{aid}/original", headers=dev)
    assert r.status_code == 200 and r.content == data
    assert r.headers["content-type"] == "image/heic"
    assert r.headers["x-content-sha256"] == sha(data)
    assert "IMG_0002.HEIC" in r.headers["content-disposition"]
    assert r.headers["accept-ranges"] == "bytes"
    r = hub.client.get(f"/api/v1/assets/{aid}/original", headers={**dev, "Range": "bytes=100-199"})
    assert r.status_code == 206 and r.content == data[100:200]
    assert r.headers["content-range"] == f"bytes 100-199/{len(data)}"
    assert r.headers["content-length"] == "100"
    r = hub.client.get(f"/api/v1/assets/{aid}/original", headers={**dev, "Range": "bytes=299000-"})
    assert r.status_code == 206 and r.content == data[299000:]
    r = hub.client.get(f"/api/v1/assets/{aid}/original", headers={**dev, "Range": "bytes=-500"})
    assert r.status_code == 206 and r.content == data[-500:]
    r = hub.client.get(f"/api/v1/assets/{aid}/original", headers={**dev, "Range": "bytes=999999-"})
    assert r.status_code == 416 and r.headers["content-range"] == f"bytes */{len(data)}"
    # summary reflects the cached original
    item = hub.client.get("/api/v1/assets", headers=dev).json()["items"][0]
    assert item["original_cached"] is True


def test_lru_eviction(tmp_path):
    h = Hub(tmp_path, preview_cache_limit_bytes=250_000)
    _, dev = h.pair("device")
    _, conn = h.pair("connector")
    ids = setup_asset(h, conn, 4)
    h.heartbeat(conn)
    blobs = {}
    for i, aid in enumerate(ids[:3]):
        assert h.client.get(f"/api/v1/assets/{aid}/preview", headers=dev).status_code == 202
        job = h.client.get("/api/v1/connector/jobs?wait=0", headers=conn).json()["jobs"][0]
        blobs[aid] = b"\xff\xd8\xff" + rand_bytes(100_000, seed=10 + i)
        assert fulfil(h, conn, job, blobs[aid]).status_code == 200
    st = h.app.state.storage
    # 3 x 100 KB > 250 KB: the oldest (ids[0]) was evicted
    assert st.cache_get("preview", ids[0]) is None
    assert st.cache_bytes("preview") <= 250_000
    # touch ids[1] so ids[2] becomes least recently used
    assert h.client.get(f"/api/v1/assets/{ids[1]}/preview", headers=dev).status_code == 200
    h.client.get(f"/api/v1/assets/{ids[3]}/preview", headers=dev)
    job = h.client.get("/api/v1/connector/jobs?wait=0", headers=conn).json()["jobs"][0]
    assert fulfil(h, conn, job, b"\xff\xd8\xff" + rand_bytes(100_000, seed=20)).status_code == 200
    assert st.cache_get("preview", ids[2]) is None
    assert st.cache_get("preview", ids[1]) is not None and st.cache_get("preview", ids[3]) is not None
    assert not st.cache_path("preview", ids[2]).exists()
    # evicted preview → device gets 202 again
    assert h.client.get(f"/api/v1/assets/{ids[0]}/preview", headers=dev).status_code == 202


def test_lease_expiry_requeues(tmp_path):
    h = Hub(tmp_path, job_lease_s=0)
    _, dev = h.pair("device")
    _, conn = h.pair("connector")
    aid = setup_asset(h, conn)[0]
    h.heartbeat(conn)
    jid = h.client.get(f"/api/v1/assets/{aid}/preview", headers=dev).json()["job_id"]
    first = h.client.get("/api/v1/connector/jobs?wait=0", headers=conn).json()["jobs"]
    assert first[0]["job_id"] == jid
    import time
    time.sleep(0.05)
    again = h.client.get("/api/v1/connector/jobs?wait=0", headers=conn).json()["jobs"]
    assert again and again[0]["job_id"] == jid


def test_long_poll_returns_empty_after_wait(paired):
    import time
    hub, _, conn = paired
    t0 = time.monotonic()
    r = hub.client.get("/api/v1/connector/jobs?wait=1", headers=conn)
    assert r.json() == {"jobs": []} and time.monotonic() - t0 >= 0.9
    assert hub.client.get("/api/v1/connector/jobs?wait=26", headers=conn).status_code == 400


def test_long_poll_wakes_when_job_arrives(paired):
    import threading
    import time
    hub, dev, conn = paired
    aid = setup_asset(hub, conn)[0]
    hub.heartbeat(conn)
    result = {}

    def poll():
        t0 = time.monotonic()
        result["jobs"] = hub.client.get("/api/v1/connector/jobs?wait=10", headers=conn).json()["jobs"]
        result["elapsed"] = time.monotonic() - t0

    t = threading.Thread(target=poll)
    t.start()
    time.sleep(0.6)
    jid = hub.client.get(f"/api/v1/assets/{aid}/preview", headers=dev).json()["job_id"]
    t.join(15)
    assert result["jobs"][0]["job_id"] == jid
    assert 0.5 <= result["elapsed"] < 5


def test_import_upload_flow_deletes_backup_only_after_confirm(paired):
    hub, dev, conn = paired
    data = rand_bytes(2_500_000, seed=3)
    uid = upload_all(hub, dev, data)
    assert hub.client.post(f"/api/v1/uploads/{uid}/complete", headers=dev).json()["state"] == "import_queued"
    jobs = hub.client.get("/api/v1/connector/jobs?wait=0", headers=conn).json()["jobs"]
    assert jobs[0]["kind"] == "import_upload" and jobs[0]["upload_id"] == uid
    r = hub.client.get(f"/api/v1/connector/uploads/{uid}/content", headers=conn)
    assert r.status_code == 200 and r.content == data and r.headers["x-content-sha256"] == sha(data)
    assert hub.client.get(f"/api/v1/uploads/{uid}", headers=dev).json()["state"] == "importing"
    # devices cannot pull backup content
    assert hub.client.get(f"/api/v1/connector/uploads/{uid}/content", headers=dev).status_code == 403
    cid = hub.client.get("/api/v1/me", headers=dev).json()["client_id"]
    bin_path = hub.app.state.storage.backup_bin(cid, uid)
    # failed import keeps the backup file
    jid = jobs[0]["job_id"]
    assert hub.client.post(f"/api/v1/connector/jobs/{jid}/complete", headers=conn,
                           json={"ok": False, "error": "photokit_error"}).status_code == 200
    u = hub.client.get(f"/api/v1/uploads/{uid}", headers=dev).json()
    assert u["state"] == "failed" and u["error"] == "photokit_error" and bin_path.exists()
    # device retries → re-queued import without re-uploading
    r = hub.client.post("/api/v1/uploads", headers=dev, json={"sha256": sha(data), "size": len(data),
                                                               "media_type": "image"})
    assert r.json()["state"] == "import_queued"
    job2 = hub.client.get("/api/v1/connector/jobs?wait=0", headers=conn).json()["jobs"][0]
    assert hub.client.post(f"/api/v1/connector/jobs/{job2['job_id']}/complete", headers=conn,
                           json={"ok": True, "photos_asset_id": "NEWASSET01", "error": None}).status_code == 200
    u = hub.client.get(f"/api/v1/uploads/{uid}", headers=dev).json()
    assert u["state"] == "asset_confirmed" and u["photos_asset_id"] == "NEWASSET01"
    assert not bin_path.exists()
    assert hub.client.get("/api/v1/status", headers=dev).json()["storage"]["backup_queue_bytes"] == 0
    # completing twice is a conflict
    assert hub.client.post(f"/api/v1/connector/jobs/{job2['job_id']}/complete", headers=conn,
                           json={"ok": True}).status_code == 409


def test_import_range_resume(paired):
    hub, dev, conn = paired
    data = rand_bytes(100_000, seed=4)
    uid = upload_all(hub, dev, data)
    hub.client.post(f"/api/v1/uploads/{uid}/complete", headers=dev)
    r = hub.client.get(f"/api/v1/connector/uploads/{uid}/content", headers={**conn, "Range": "bytes=50000-"})
    assert r.status_code == 206 and r.content == data[50000:]
