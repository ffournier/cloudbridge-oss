# SPDX-FileCopyrightText: 2026 CloudBridge contributors
# SPDX-License-Identifier: AGPL-3.0-only

"""Module capability reporting, forward compatibility (extra fields ignored), module router registry."""

import pytest
from fastapi import APIRouter

from cloudbridge_hub.modules import REGISTRY, HubModule, ModuleRegistry, run_migrations
from conftest import Hub, rand_bytes, sha, synth_assets


def hb(hub, conn, **extra):
    return hub.client.post("/api/v1/connector/heartbeat", headers=conn,
                           json={"version": "2", "photos_authorized": True, "library_available": True, **extra})


# ---- 1. heartbeat modules map -> /status ---------------------------------------------------------------------
def test_modules_reported_and_merged(paired):
    hub, dev, conn = paired
    r = hb(hub, conn, modules={
        "drive": {"available": True, "authorized": True, "reason": None, "version": "1"},
        "calendar": {"available": False, "authorized": False, "reason": "not_authorized", "version": "1"},
        "photos": {"available": True, "authorized": True, "reason": None, "version": "3"},
        "newthing": {"available": True, "authorized": True, "version": "1", "future_field": {"x": 1}},
    })
    assert r.status_code == 200
    m = hub.client.get("/api/v1/status", headers=dev).json()["modules"]
    assert m["drive"] == {"available": True, "authorized": True, "reason": None, "version": "1",
                          "source": "live", "last_sync_at": None}
    # calendar is a hub module switched off on this hub (CB_MODULES_ENABLED empty): the hub's state wins over the
    # connector's report, whose authorization details are not disclosed.
    assert m["calendar"]["available"] is False and m["calendar"]["reason"] == "module_disabled"
    assert m["calendar"]["authorized"] is False
    assert m["newthing"]["available"] is True  # unknown-but-valid ids are kept
    # photos keeps its fields, gains source/last_sync_at and the connector's report
    assert m["photos"]["browse"] is True and m["photos"]["import"] is True
    assert m["photos"]["version"] == "3" and m["photos"]["source"] == "live"
    assert m["notes"] == {"available": False, "source": "none", "last_sync_at": None}


def test_modules_latest_report_wins_and_offline(paired):
    hub, dev, conn = paired
    hub.client.post("/api/v1/connector/index", headers=conn, json={"assets": synth_assets(3)})
    hb(hub, conn, modules={"drive": {"available": True, "authorized": True, "version": "1"}})
    hb(hub, conn, modules={"drive": {"available": False, "authorized": True, "reason": "disabled", "version": "1"}})
    assert hub.client.get("/api/v1/status", headers=dev).json()["modules"]["drive"]["reason"] == "disabled"
    hb(hub, conn, modules={"drive": {"available": True, "authorized": True, "version": "1"}})
    hb(hub, conn)  # a heartbeat without the map keeps the last report
    assert hub.client.get("/api/v1/status", headers=dev).json()["modules"]["drive"]["available"] is True
    hub.db.kv_set("connector_last_heartbeat", 0)  # connector goes offline
    m = hub.client.get("/api/v1/status", headers=dev).json()["modules"]
    assert m["drive"]["available"] is False and m["drive"]["source"] == "none"
    assert m["drive"]["reason"] == "connector_offline"
    assert m["photos"]["source"] == "cache" and m["photos"]["last_sync_at"] is not None


def test_modules_validation(paired):
    hub, _, conn = paired
    for bad in ("Drive", "d", "drive1", "a" * 17, "dr-ive", "drive\n"):
        r = hb(hub, conn, modules={bad: {"available": True}})
        assert r.status_code == 422, bad
    many = {("m" + chr(97 + i // 26) + chr(97 + i % 26)): {"available": False} for i in range(17)}
    assert hb(hub, conn, modules=many).status_code == 422
    assert hb(hub, conn, modules=dict(list(many.items())[:16])).status_code == 200
    assert hb(hub, conn, modules={"drive": {"available": "yes please"}}).status_code == 422
    assert hb(hub, conn, modules={"drive": {"available": True, "reason": "x" * 201}}).status_code == 422


# ---- 2. unknown extra JSON fields are ignored ----------------------------------------------------------------
def test_extra_fields_ignored_everywhere(paired):
    hub, dev, conn = paired
    code = hub.code("device")
    r = hub.client.post("/api/v1/pair", json={"code": code, "platform": "android", "role": "connector",
                                               "future": [1, 2]})
    assert r.status_code == 201 and r.json()["role"] == "device"  # role comes from the code, never the body
    assert hb(hub, conn, future_flag=True, nested={"a": 1}).status_code == 200
    a = synth_assets(1)
    a[0]["future_field"] = "x"
    a[0]["exif"] = {"make": "A", "gps_raw": "should-not-be-stored"}
    r = hub.client.post("/api/v1/connector/index", headers=conn, json={
        "assets": a, "albums": [{"id": "AL1", "title": "t", "kind": "album", "future": 1}],
        "album_members": {"AL1": [a[0]["id"]]}, "future_top": {"k": "v"}})
    assert r.status_code == 200
    d = hub.client.get(f"/api/v1/assets/{a[0]['id']}", headers=dev).json()
    assert "future_field" not in d and "gps_raw" not in d["exif"]
    data = rand_bytes(100, seed=1)
    r = hub.client.post("/api/v1/uploads", headers=dev, json={"sha256": sha(data), "size": 100,
                                                               "future": "x", "media_type": "image"})
    assert r.status_code == 201
    hub.heartbeat(conn)
    jid = hub.client.get(f"/api/v1/assets/{a[0]['id']}/preview", headers=dev).json()["job_id"]
    hub.client.get("/api/v1/connector/jobs?wait=0", headers=conn)
    r = hub.client.post(f"/api/v1/connector/jobs/{jid}/complete", headers=conn,
                        json={"ok": False, "error": "e", "future": True})
    assert r.status_code == 200


# ---- 3. module router registry ------------------------------------------------------------------------------
def test_builtin_registry():
    # Track 2: the hub's own `library` module (task actions only: no tables, no routers, no purge hooks), plus the
    # read-only Apple modules (docs/modules/APPLE_MODULES.md), all OFF by default (tests/test_apple_modules.py).
    assert REGISTRY.ids() == ["calendar", "contacts", "library", "reminders"]
    lib = REGISTRY.get("library")
    assert lib.task_actions == {"fetch_live", "fetch_variant"} and lib.purge == () and lib.migrate is None
    assert lib.device_router is None and lib.connector_router is None and lib.build is None


def test_unknown_module_404_with_role_scoping(paired):
    hub, dev, conn = paired
    for path in ("/api/v1/m/drive", "/api/v1/m/drive/files", "/api/v1/m/nope/a/b"):
        assert hub.client.get(path).status_code == 401
        r = hub.client.get(path, headers=dev)
        assert r.status_code == 404 and r.json()["error"]["code"] == "not_found"
        assert hub.client.post(path, headers=conn, json={}).status_code == 403
    for path in ("/api/v1/connector/m/drive", "/api/v1/connector/m/drive/sync"):
        assert hub.client.get(path, headers=conn).status_code == 404
        assert hub.client.get(path, headers=dev).status_code == 403


def _test_registry(calls):
    reg = ModuleRegistry()
    dev_r, conn_r = APIRouter(), APIRouter()

    @dev_r.get("/ping")
    async def ping():
        return {"module": "demo", "side": "device"}

    @conn_r.post("/push")
    async def push():
        return {"module": "demo", "side": "connector"}

    def migrate(c, from_version):
        calls.append(from_version)
        c.execute("CREATE TABLE IF NOT EXISTS demo_items (id TEXT PRIMARY KEY)")

    reg.register(HubModule(id="demo", device_router=dev_r, connector_router=conn_r, schema_version=1,
                           migrate=migrate))
    return reg


def test_registered_module_routes_and_scoping(tmp_path):
    calls = []
    h = Hub(tmp_path, modules=_test_registry(calls))
    _, dev = h.pair("device")
    _, conn = h.pair("connector")
    assert h.client.get("/api/v1/m/demo/ping", headers=dev).json() == {"module": "demo", "side": "device"}
    assert h.client.get("/api/v1/m/demo/ping", headers=conn).status_code == 403
    assert h.client.get("/api/v1/m/demo/ping").status_code == 401
    assert h.client.post("/api/v1/connector/m/demo/push", headers=conn).json()["side"] == "connector"
    assert h.client.post("/api/v1/connector/m/demo/push", headers=dev).status_code == 403
    assert h.client.get("/api/v1/m/demo/missing", headers=dev).status_code == 404
    assert h.client.get("/api/v1/m/other/ping", headers=dev).status_code == 404
    # photos routes are unaffected
    assert h.client.get("/api/v1/assets", headers=dev).status_code == 200


def test_module_migration_hook_runs_once_per_version(tmp_path):
    calls = []
    reg = _test_registry(calls)
    h = Hub(tmp_path, modules=reg)
    assert calls == [0]
    assert h.db.one("SELECT name FROM sqlite_master WHERE name='demo_items'") is not None
    assert h.db.kv_get("module_schema:demo") == "1"
    assert run_migrations(h.db, reg) == []  # already applied
    reg.get("demo").schema_version = 2
    assert run_migrations(h.db, reg) == [("demo", 1, 2)]
    assert calls == [0, 1]


def test_registry_rejects_bad_ids():
    reg = ModuleRegistry()
    for bad in ("Drive", "x", "photos", "with-dash"):
        with pytest.raises(ValueError):
            reg.register(HubModule(id=bad))
    reg.register(HubModule(id="drive"))
    with pytest.raises(ValueError):
        reg.register(HubModule(id="drive"))


# ---- connector rate bucket ----------------------------------------------------------------------------------
def test_connector_not_in_general_bucket(tmp_path):
    h = Hub(tmp_path, rate_general_per_min=3, rate_connector_per_min=1000)
    _, dev = h.pair("device")
    _, conn = h.pair("connector")
    a = synth_assets(1)
    h.client.post("/api/v1/connector/index", headers=conn, json={"assets": a})
    assert all(h.client.get("/api/v1/connector/thumbs/missing", headers=conn).status_code == 200 for _ in range(30))
    from conftest import JPEG
    assert all(h.client.put(f"/api/v1/connector/assets/{a[0]['id']}/thumb", headers=conn,
                            content=JPEG).status_code == 200 for _ in range(30))
    codes = [h.client.get("/api/v1/me", headers=dev).status_code for _ in range(5)]
    assert codes[:3] == [200] * 3 and 429 in codes


def test_connector_bucket_still_limits(tmp_path):
    h = Hub(tmp_path, rate_connector_per_min=5)
    _, conn = h.pair("connector")
    codes = [h.client.get("/api/v1/connector/index/state", headers=conn).status_code for _ in range(7)]
    assert codes[:5] == [200] * 5 and codes[-1] == 429
