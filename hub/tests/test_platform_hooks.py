# SPDX-FileCopyrightText: 2026 CloudBridge contributors
# SPDX-License-Identifier: AGPL-3.0-only

"""Platform hooks: HubContext + module factory with the visibility gate, purge-hook
registry, schema v5 task queue and assets columns, v4 -> v5 migration and rollback. All data is synthetic."""

from __future__ import annotations

import hashlib
import io
import logging
import shutil
import sqlite3
import time

import pytest
from fastapi import APIRouter

from cloudbridge_hub import db as dbmod
from cloudbridge_hub.modules import HubModule, ModuleRegistry, PurgeHook
from cloudbridge_hub.tasks import TaskError, fail_client_tasks
from cloudbridge_hub.visibility import PURGE_KINDS, Visibility
from conftest import Hub, asset_id, synth_assets
from demo_module import demo_registry


def _gen() -> int:
    _gen.n = max(getattr(_gen, "n", 0) + 1, int(time.time() * 1000))
    return _gen.n


class W:
    """A hub with the demo module, a device, a connector and 4 indexed assets."""

    def __init__(self, tmp_path, verified=True, settings=None, **kw):
        self.state = {"dir": tmp_path / "data" / "demo"}
        self.hub = Hub(tmp_path, modules=demo_registry(self.state, **kw), verified=verified, **(settings or {}))
        self.c = self.hub.client
        self.dev_id, self.dev = self.hub.pair("device")
        _, self.conn = self.hub.pair("connector")
        self.A = [asset_id(i) for i in range(4)]
        r = self.c.post("/api/v1/connector/index", headers=self.conn, json={"assets": synth_assets(4)})
        assert r.status_code == 200, r.text

    def close(self):
        self.c.close()
        self.hub.db.close()

    def announce(self, available=True):
        r = self.c.post("/api/v1/connector/heartbeat", headers=self.conn, json={
            "version": "t", "photos_authorized": True, "library_available": True,
            "modules": {"demo": {"available": available, "authorized": True, "version": "1"}}})
        assert r.status_code == 200, r.text
        return r.json()

    def hide(self, *ids):
        r = self.c.post("/api/v1/connector/visibility/delta", headers=self.conn,
                        json={"hidden_add": list(ids), "hidden_remove": [], "generation": _gen()})
        assert r.status_code == 200, r.text

    def item(self, aid):
        assert self.c.put(f"/api/v1/connector/m/demo/items/{aid}", headers=self.conn).status_code == 200

    def task(self, aid, key="key-000001", action="favorite", headers=None):
        return self.c.post(f"/api/v1/m/demo/tasks/{action}/{aid}?key={key}", headers=headers or self.dev)

    def poll(self):
        r = self.c.get("/api/v1/connector/jobs?wait=0", headers=self.conn)
        assert r.status_code == 200, r.text
        return r.json()["jobs"]

    def n(self, sql, params=()):
        return self.hub.db.one(sql, params)[0]


@pytest.fixture
def w(tmp_path):
    x = W(tmp_path)
    yield x
    x.close()


def _audit_capture():
    buf = io.StringIO()
    h = logging.StreamHandler(buf)
    logging.getLogger("cloudbridge.audit").addHandler(h)
    return buf, h


# ---- HubContext, factory, visual gate -------------------------------------------------------------------------
def test_build_receives_context(w):
    ctx = w.state["ctx"]
    assert ctx.module_id == "demo" and ctx.db is w.hub.db and ctx.vis is w.hub.app.state.visibility
    assert ctx.tasks is w.hub.app.state.tasks and ctx.settings is w.hub.settings
    assert ctx.not_tombstoned("x.id").startswith("NOT EXISTS")
    assert w.hub.app.state.hub_context.module_id == ""


def test_visual_module_router_gated_by_expiry(tmp_path):
    x = W(tmp_path, verified=False)
    try:
        x.item(x.A[0])  # connector routes are never gated
        assert x.c.get("/api/v1/m/demo/items").status_code == 401           # auth first
        assert x.c.get("/api/v1/m/demo/items", headers=x.conn).status_code == 403  # then role
        r = x.c.get("/api/v1/m/demo/items", headers=x.dev)
        assert r.status_code == 423 and r.json()["error"]["code"] == "visibility_expired"
        assert x.task(x.A[0]).status_code == 423                            # every device route of the module
        x.hub.db.kv_set("visibility_verified_at", repr(time.time()))
        assert x.c.get("/api/v1/m/demo/items", headers=x.dev).json() == {"ids": [x.A[0]]}
    finally:
        x.close()


def test_non_visual_module_is_not_gated(tmp_path):
    x = W(tmp_path, verified=False, visual=False)
    try:
        assert x.c.get("/api/v1/m/demo/items", headers=x.dev).status_code == 200
    finally:
        x.close()


def test_visual_is_the_default():
    assert HubModule(id="xx").visual is True


def test_visual_module_excludes_tombstoned_and_hook_purges(w):
    for a in w.A[:3]:
        w.item(a)
    w.hide(w.A[0])
    assert w.c.get("/api/v1/m/demo/items", headers=w.dev).json() == {"ids": sorted(w.A[1:3])}
    assert w.n("SELECT COUNT(*) FROM demo_items WHERE asset_id=?", (w.A[0],)) == 0
    assert not (w.state["dir"] / f"{w.A[0]}.bin").exists()               # artifact removed by the purge queue
    assert (w.state["dir"] / f"{w.A[1]}.bin").exists()
    assert w.n("SELECT COUNT(*) FROM purge_queue") == 0
    # the trigger keeps a tombstoned id out of the module table, whatever writes it
    w.hub.db.run("INSERT INTO demo_items(asset_id, note) VALUES(?, 'x')", (w.A[0],))
    assert w.n("SELECT COUNT(*) FROM demo_items WHERE asset_id=?", (w.A[0],)) == 0
    assert w.c.put(f"/api/v1/connector/m/demo/items/{w.A[0]}", headers=w.conn).status_code == 404


# ---- purge hooks ------------------------------------------------------------------------------------------------
def test_purge_hook_runs_inside_the_tombstone_transaction(w):
    w.item(w.A[0])
    w.state["calls"].clear()
    w.hide(w.A[0])
    first = w.state["calls"][0]
    # same connection, inside an open transaction, and the tombstone row is already visible to it (not committed yet)
    assert first["conn"] is w.hub.db.conn and first["in_tx"] is True and first["tombstoned"] == [True]


def test_failing_hook_never_blocks_the_tombstone_and_is_retried(w):
    w.item(w.A[1])
    w.state["fail"] = True
    buf, h = _audit_capture()
    try:
        w.hide(w.A[1])
    finally:
        logging.getLogger("cloudbridge.audit").removeHandler(h)
    vis = w.hub.app.state.visibility
    assert vis.is_tombstoned(w.A[1])                                   # the tombstone committed
    assert w.n("SELECT COUNT(*) FROM demo_items WHERE asset_id=?", (w.A[1],)) == 1  # hook changes rolled back
    assert w.c.get("/api/v1/m/demo/items", headers=w.dev).json() == {"ids": []}     # still never served
    assert w.c.get(f"/api/v1/assets/{w.A[1]}", headers=w.dev).status_code == 404
    assert '"purge_hook_error"' in buf.getvalue() and w.A[1] not in buf.getvalue()
    row = w.hub.db.one("SELECT * FROM purge_queue WHERE asset_id=?", (w.A[1],))
    assert row is not None and row["last_error_category"] == "module_hook"
    w.state["fail"] = False
    w.hub.db.run("UPDATE purge_queue SET next_attempt_at='2000-01-01T00:00:00.000Z'")
    w.hub.app.state.process_purge_queue()
    assert w.n("SELECT COUNT(*) FROM demo_items WHERE asset_id=?", (w.A[1],)) == 0
    assert w.n("SELECT COUNT(*) FROM purge_queue") == 0


def test_purge_kinds_core_plus_registered(w):
    vis = w.hub.app.state.visibility
    assert vis.purge_kinds == PURGE_KINDS + ",tasks,demo"
    vis.delta([w.A[2]], [], _gen())                                     # no worker pass: the row stays queued
    assert w.hub.db.one("SELECT kinds FROM purge_queue WHERE asset_id=?", (w.A[2],))[0] == vis.purge_kinds
    # without hooks the core string is unchanged
    assert Visibility(w.hub.db).purge_kinds == PURGE_KINDS == "thumb,preview,original,cache_entries,photos_asset_id"


def test_queue_keeps_id_until_hook_artifact_is_gone(w):
    w.item(w.A[0])
    art = w.state["dir"] / f"{w.A[0]}.bin"
    art.unlink()
    art.mkdir()                     # unlink() of a directory fails: the artifact cannot be removed
    (art / "x").write_bytes(b"1")
    w.hide(w.A[0])
    row = w.hub.db.one("SELECT * FROM purge_queue WHERE asset_id=?", (w.A[0],))
    assert row is not None and row["last_error_category"] == "os_error"
    shutil.rmtree(art)
    w.hub.db.run("UPDATE purge_queue SET next_attempt_at='2000-01-01T00:00:00.000Z'")
    w.hub.app.state.process_purge_queue()
    assert w.n("SELECT COUNT(*) FROM purge_queue") == 0


def test_startup_defensive_purge_runs_hooks(tmp_path):
    x = W(tmp_path)
    x.item(x.A[3])
    # a tombstone written without the hook (as an older hub after a rollback would)
    x.hub.db.run("INSERT INTO hidden_tombstones(id,revoke_seq,created_at,generation) VALUES(?,?,?,?)",
                 (x.A[3], 99, "2026-11-27T00:00:00.000Z", 1))
    assert x.n("SELECT COUNT(*) FROM demo_items WHERE asset_id=?", (x.A[3],)) == 1
    x.close()
    y = Hub(tmp_path, modules=demo_registry(x.state), verified=False)
    try:
        assert y.db.one("SELECT COUNT(*) FROM demo_items WHERE asset_id=?", (x.A[3],))[0] == 0
        assert not (x.state["dir"] / f"{x.A[3]}.bin").exists()
    finally:
        y.client.close()
        y.db.close()


def test_hook_naming_visible_ids_cannot_purge_them(w):
    """A buggy stale_ids that names a visible asset must never delete that asset's rows."""
    w.item(w.A[0])
    vis = w.hub.app.state.visibility
    bad = PurgeHook(kind="bad", columns=(("demo_items", "asset_id"),),
                    purge_rows=lambda c, ids: c.execute(f"DELETE FROM demo_items WHERE asset_id IN "
                                                         f"({','.join('?' * len(ids))})", ids),
                    rows_present=lambda c, a: False, stale_ids=lambda c: [w.A[0]])
    with w.hub.db.tx() as c:
        assert Visibility._purge_all_tombstoned(c, (bad,)) == []
    assert w.n("SELECT COUNT(*) FROM demo_items WHERE asset_id=?", (w.A[0],)) == 1


def _hook(kind, columns):
    return PurgeHook(kind=kind, columns=columns, purge_rows=lambda c, i: None, rows_present=lambda c, a: False,
                     stale_ids=lambda c: [])


def test_registry_validation():
    reg = ModuleRegistry()
    with pytest.raises(ValueError):
        reg.register(HubModule(id="aa", build=lambda ctx: (None, None), device_router=APIRouter()))
    with pytest.raises(ValueError):
        reg.register(HubModule(id="ab", task_actions=frozenset({"Bad-Action"})))
    for kind in ("tasks", "thumb", "cache_entries", "X"):
        with pytest.raises(ValueError):
            reg.register(HubModule(id="ac", purge=(_hook(kind, (("ac_t", "asset_id"),)),)))
    with pytest.raises(ValueError):
        reg.register(HubModule(id="ad", purge=(_hook("nocols", ()),)))
    # naming rule: the module's own <id>_ table, and an asset_id / <name>_asset_id column
    for cols in ((("other_t", "asset_id"),), (("ag_t", "ref"),), (("ag_t", "asset_ids"),), (("ag", "asset_id"),)):
        with pytest.raises(ValueError):
            reg.register(HubModule(id="ag", purge=(_hook("naming", cols),)))
    with pytest.raises(ValueError):  # stale_ids is required
        reg.register(HubModule(id="ah", purge=(PurgeHook(kind="nostale", columns=(("ah_t", "asset_id"),),
                                                         purge_rows=lambda c, i: None,
                                                         rows_present=lambda c, a: False, stale_ids=None),)))
    hook = _hook("xyz", (("ae_t", "asset_id"), ("ae_t", "cover_asset_id")))
    reg.register(HubModule(id="ae", purge=(hook,), task_actions=frozenset({"sync"})))
    with pytest.raises(ValueError):
        reg.register(HubModule(id="af", purge=(_hook("xyz", (("af_t", "asset_id"),)),)))  # duplicate kind
    assert reg.split_task_kind("ae.sync") == ("ae", "sync")
    for bad in ("ae.other", "zz.sync", "ae", "ae.sync.x", None):
        assert reg.split_task_kind(bad) is None


# ---- task lifecycle --------------------------------------------------------------------------------------------
def test_task_lifecycle(w):
    r = w.task(w.A[0])
    assert r.status_code == 200 and r.json()["created"] is True and r.json()["kind"] == "demo.favorite"
    tid = r.json()["task_id"]
    assert w.c.get(f"/api/v1/tasks/{tid}", headers=w.dev).json() == {
        "task_id": tid, "kind": "demo.favorite", "state": "pending", "error": None}
    _, other = w.hub.pair("device")
    assert w.c.get(f"/api/v1/tasks/{tid}", headers=other).status_code == 404   # scoped to its creator
    assert w.c.get(f"/api/v1/tasks/{tid}", headers=w.conn).status_code == 403
    assert w.c.get("/api/v1/tasks/not-a-task", headers=w.dev).status_code == 404

    assert w.poll() == []                         # the connector has not announced the module: nothing handed out
    hb = w.announce()
    assert hb["jobs_pending"] == 1
    jobs = w.poll()
    assert jobs == [{"job_id": tid, "task_id": tid, "kind": "demo.favorite", "module": "demo",
                     "payload": {"value": True}, "asset_ids": [w.A[0]]}]
    assert w.poll() == []                         # leased
    assert w.c.get(f"/api/v1/tasks/{tid}", headers=w.dev).json()["state"] == "running"

    body = b"synthetic task content"
    r = w.c.put(f"/api/v1/connector/tasks/{tid}/content", headers={**w.conn, "X-Content-SHA256": "0" * 64,
                                                                    "Content-Type": "application/json"}, content=body)
    assert r.status_code == 400
    r = w.c.put(f"/api/v1/connector/tasks/{tid}/content", headers={**w.conn,
                "X-Content-SHA256": hashlib.sha256(body).hexdigest(), "Content-Type": "image/jpeg"}, content=body)
    assert r.status_code == 200 and r.json()["size"] == len(body)
    assert w.hub.app.state.tasks.content_path(tid).read_bytes() == body
    assert w.c.put(f"/api/v1/connector/tasks/{tid}/content", headers={**w.dev, "X-Content-SHA256": "0" * 64},
                   content=b"x").status_code == 403

    r = w.c.post(f"/api/v1/connector/tasks/{tid}/complete", headers=w.conn,
                 json={"ok": True, "result": {"favorite": True}, "error": None})
    assert r.json() == {"ok": True, "state": "done"}
    row = w.hub.db.one("SELECT * FROM tasks WHERE id=?", (tid,))
    assert row["state"] == "done" and row["result"] == '{"favorite":true}' and row["lease_expires_at"] is None
    # content is not kept once the task is finished (the demo module does not declare keep_task_content)
    assert not w.hub.app.state.tasks.content_path(tid).exists() and row["content_size"] is None
    assert w.c.post(f"/api/v1/connector/tasks/{tid}/complete", headers=w.conn,
                    json={"ok": False, "error": "late"}).json() == {"ok": True, "state": "done"}  # idempotent retry
    assert w.c.get(f"/api/v1/tasks/{tid}", headers=w.dev).json()["state"] == "done"
    assert w.c.put(f"/api/v1/connector/tasks/{tid}/content", headers={**w.conn, "X-Content-SHA256": "0" * 64,
                   "Content-Type": "image/jpeg"}, content=b"x").status_code == 409


def test_task_failure_never_echoes_connector_text(w):
    tid = w.task(w.A[0]).json()["task_id"]
    w.announce()
    w.poll()
    w.c.post(f"/api/v1/connector/tasks/{tid}/complete", headers=w.conn, json={"ok": False, "error": "SECRET-TEXT"})
    out = w.c.get(f"/api/v1/tasks/{tid}", headers=w.dev).json()
    assert out["state"] == "failed" and out["error"] == "task_failed" and "SECRET" not in str(out)


def test_task_idempotency(w):
    a = w.task(w.A[0], key="same-key-1").json()
    b = w.task(w.A[0], key="same-key-1").json()
    assert a["task_id"] == b["task_id"] and b["created"] is False
    r = w.task(w.A[0], key="same-key-1", action="album_add")
    assert r.status_code == 409 and r.json()["error"]["code"] == "conflict"
    _, other = w.hub.pair("device")              # keys are namespaced per creator
    c = w.task(w.A[0], key="same-key-1", headers=other).json()
    assert c["created"] is True and c["task_id"] != a["task_id"]
    assert w.task(w.A[0], key="short").status_code == 422
    assert w.n("SELECT COUNT(*) FROM tasks") == 2


def test_task_lease_expiry_requeues(w):
    tid = w.task(w.A[0]).json()["task_id"]
    w.announce()
    assert len(w.poll()) == 1
    w.hub.db.run("UPDATE tasks SET lease_expires_at=1 WHERE id=?", (tid,))
    jobs = w.poll()
    assert [j["task_id"] for j in jobs] == [tid]
    assert w.hub.db.one("SELECT state FROM tasks WHERE id=?", (tid,))[0] == "running"


def test_tasks_merge_after_jobs(w):
    tid = w.task(w.A[0]).json()["task_id"]
    w.announce()
    r = w.c.get(f"/api/v1/assets/{w.A[1]}/preview", headers=w.dev)
    assert r.status_code == 202
    kinds = [j["kind"] for j in w.poll()]
    assert kinds == ["fetch_preview", "demo.favorite"]
    assert w.announce(available=False)["jobs_pending"] == 0
    w.hub.db.run("UPDATE tasks SET state='pending', lease_expires_at=NULL WHERE id=?", (tid,))
    assert w.poll() == []                         # module no longer available: not handed out


def test_tombstone_purges_task_and_its_content(w):
    tid = w.task(w.A[0]).json()["task_id"]
    other = w.task(w.A[1], key="key-000002").json()["task_id"]
    w.announce()
    w.poll()
    body = b"content"
    assert w.c.put(f"/api/v1/connector/tasks/{tid}/content", headers={**w.conn,
                   "X-Content-SHA256": hashlib.sha256(body).hexdigest(), "Content-Type": "image/jpeg"},
                   content=body).status_code == 200
    path = w.hub.app.state.tasks.content_path(tid)
    w.hide(w.A[0])
    assert w.n("SELECT COUNT(*) FROM tasks WHERE id=?", (tid,)) == 0
    assert w.n("SELECT COUNT(*) FROM task_assets WHERE asset_id=?", (w.A[0],)) == 0
    assert w.n("SELECT COUNT(*) FROM tasks WHERE id=?", (other,)) == 1       # unrelated task untouched
    assert not path.exists()                                                # orphaned content removed
    assert w.c.get(f"/api/v1/tasks/{tid}", headers=w.dev).status_code == 404
    assert w.c.put(f"/api/v1/connector/tasks/{tid}/content", headers={**w.conn, "X-Content-SHA256": "0" * 64,
                   "Content-Type": "image/jpeg"}, content=b"x").status_code == 404
    assert w.c.post(f"/api/v1/connector/tasks/{tid}/complete", headers=w.conn, json={"ok": True}).status_code == 404
    # creating a task for a tombstoned asset is refused without echoing the id
    r = w.task(w.A[0], key="key-000003")
    assert r.status_code == 404 and w.A[0] not in r.text


def test_task_with_stale_tombstoned_link_is_refused_and_dropped(w):
    """Defense in depth: even a task whose link survived (e.g. written before the trigger existed) is never leased,
    shown or completed once its asset is tombstoned."""
    tid = w.task(w.A[2]).json()["task_id"]
    w.announce()
    conn = w.hub.db.conn
    with w.hub.db.lock:
        conn.execute("DROP TRIGGER tomb_purge_tasks")
        conn.execute("INSERT INTO hidden_tombstones(id,revoke_seq,created_at,generation) VALUES(?,?,?,?)",
                     (w.A[2], 50, "2026-11-27T00:00:00.000Z", 1))
    assert w.n("SELECT COUNT(*) FROM tasks WHERE id=?", (tid,)) == 1
    assert w.poll() == []
    assert w.c.get(f"/api/v1/tasks/{tid}", headers=w.dev).status_code == 404
    assert w.c.post(f"/api/v1/connector/tasks/{tid}/complete", headers=w.conn, json={"ok": True}).status_code == 404
    assert w.n("SELECT COUNT(*) FROM tasks WHERE id=?", (tid,)) == 0


def test_task_hook_purges_without_the_trigger(w):
    tid = w.task(w.A[3]).json()["task_id"]
    with w.hub.db.lock:
        w.hub.db.conn.execute("DROP TRIGGER tomb_purge_tasks")
    w.hide(w.A[3])                                # only the tasks purge hook can remove it now
    assert w.n("SELECT COUNT(*) FROM tasks WHERE id=?", (tid,)) == 0
    assert w.n("SELECT COUNT(*) FROM task_assets") == 0


def test_task_creation_validation(w):
    tq = w.hub.app.state.tasks
    with pytest.raises(TaskError) as e:
        tq.create("demo", "delete", {}, [w.A[0]], "key-000001")
    assert e.value.status == 422
    with pytest.raises(TaskError) as e:
        tq.create("demo", "favorite", {}, [asset_id(999)], "key-000001")       # not in the index
    assert e.value.status == 404
    with pytest.raises(TaskError):
        tq.create("demo", "favorite", {}, ["NOT-AN-ID"], "key-000001")
    with pytest.raises(TaskError):
        tq.create("demo", "favorite", {"x": float("nan")}, [w.A[0]], "key-000001")
    with pytest.raises(TaskError) as e:
        tq.create("demo", "favorite", {"x": "y" * 40000}, [w.A[0]], "key-000001")
    assert e.value.status == 413
    assert w.n("SELECT COUNT(*) FROM tasks") == 0
    out, created = tq.create("demo", "favorite", None, [], "hub-key-1")  # hub-originated, no assets
    assert created and tuple(w.hub.db.one("SELECT client_id, idempotency_key FROM tasks")) == (None, "hub:hub-key-1")


def test_unregistered_or_revoked_tasks_are_not_handed_out(w):
    tid = w.task(w.A[0]).json()["task_id"]
    w.announce()
    now = "2026-11-27T00:00:00.000Z"
    w.hub.db.run("INSERT INTO tasks(id,kind,module,idempotency_key,state,created_at,updated_at) "
                 "VALUES(?,?,?,?,?,?,?)", ("f" * 32, "gone.sync", "gone", "hub:x-000001", "pending", now, now))
    w.hub.db.run("UPDATE clients SET revoked_at=? WHERE id=?", (now, w.dev_id))
    assert w.poll() == []
    assert fail_client_tasks(w.hub.db, w.dev_id) == 1
    assert tuple(w.hub.db.one("SELECT state, error FROM tasks WHERE id=?", (tid,))) == ("failed", "client_revoked")
    r = w.c.post(f"/api/v1/connector/tasks/{'f' * 32}/complete", headers=w.conn, json={"ok": True})
    assert r.status_code == 409


# ---- assets columns ----------------------------------------------------------------------------------------------
def test_index_accepts_optional_v5_asset_fields(paired):
    hub, dev, conn = paired
    a = synth_assets(2)
    a[0].update({"modified_at": "2026-11-20T10:00:00.5Z", "has_adjustments": True,
                 "adjustment_format": "com.apple.photo", "burst_id": "b-1", "represents_burst": False,
                 "playback_style": "live_photo", "source_type": "user_library", "has_live_video": True,
                 "place_id": "geo:123"})
    assert hub.client.post("/api/v1/connector/index", headers=conn, json={"assets": a}).status_code == 200
    r = hub.db.one("SELECT modified_at, has_adjustments, adjustment_format, burst_id, represents_burst, "
                   "playback_style, source_type, has_live_video, place_id FROM assets WHERE id=?", (a[0]["id"],))
    assert tuple(r) == ("2026-11-20T10:00:00.500Z", 1, "com.apple.photo", "b-1", 0, "live_photo", "user_library",
                        1, "geo:123")
    # an older connector (no v5 fields) keeps the stored values (COALESCE upsert)
    old = synth_assets(1)
    assert hub.client.post("/api/v1/connector/index", headers=conn, json={"assets": old}).status_code == 200
    assert hub.db.one("SELECT burst_id FROM assets WHERE id=?", (a[0]["id"],))[0] == "b-1"
    assert hub.db.one("SELECT burst_id FROM assets WHERE id=?", (a[1]["id"],))[0] is None
    for field, bad in (("playback_style", "Live Photo"), ("burst_id", "x\n"), ("modified_at", "yesterday"),
                       ("place_id", "a" * 129), ("source_type", "x" * 33)):
        b = synth_assets(1)
        b[0][field] = bad
        r = hub.client.post("/api/v1/connector/index", headers=conn, json={"assets": b})
        assert r.status_code == 422, field
    # the device summary is unchanged
    assert set(hub.client.get("/api/v1/assets", headers=dev).json()["items"][0]) == {
        "id", "created_at", "media_type", "subtypes", "width", "height", "duration_s", "favorite", "has_thumb",
        "original_cached"}


# ---- migration v4 -> v5 and rollback ------------------------------------------------------------------------------
V4_SCHEMA = dbmod.SCHEMA.split("\n-- v5: module task queue")[0]
OLD_UPSERT = ("INSERT INTO assets(id,created_at,media_type,subtypes,subtype_mask,width,height,duration_s,favorite,"
              "filename,uti,file_size,exif,lat,lon,updated_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?) "
              "ON CONFLICT(id) DO UPDATE SET favorite=excluded.favorite, updated_at=excluded.updated_at")


def _make_v4(path, token):
    """A v4 database exactly as hub 0.2.2 creates it (its SCHEMA is the v5 one up to the v5 section)."""
    c = sqlite3.connect(str(path))
    assert "CREATE TABLE IF NOT EXISTS tasks" not in V4_SCHEMA and "tomb_block_assets_ins" in V4_SCHEMA
    c.executescript(V4_SCHEMA)
    dbmod._seed_v3(c)
    c.execute("PRAGMA user_version=4")
    c.execute("INSERT INTO clients(id,role,name,token_hash,created_at) VALUES('c1','device','d',?,?)",
              (hashlib.sha256(token.encode()).hexdigest(), "2026-11-01T00:00:00.000Z"))
    for i in range(3):
        c.execute(OLD_UPSERT, (asset_id(i), "2026-11-01T00:00:00Z", "image", "[]", 0, 1, 1, None, 1, None, None,
                               None, None, None, None, "2026-11-01T00:00:00.000Z"))
    c.execute("INSERT INTO hidden_tombstones(id,revoke_seq,created_at,generation) VALUES(?,?,?,?)",
              (asset_id(50), 2, "2026-11-01T00:00:00.000Z", 1))
    c.execute("INSERT INTO purge_queue(asset_id,kinds,attempts,next_attempt_at,created_at) VALUES(?,?,0,?,?)",
              (asset_id(50), PURGE_KINDS, "2026-11-01T00:00:00.000Z", "2026-11-01T00:00:00.000Z"))
    c.execute("INSERT INTO kv(key,value) VALUES('cursor_token','tok-v4')")
    c.commit()
    c.close()


def _schema(path):
    c = sqlite3.connect(str(path))
    try:
        names = {r[0] for r in c.execute("SELECT name FROM sqlite_master")}
        cols = {r[1] for r in c.execute("PRAGMA table_info(assets)")}
        return names, cols, c.execute("PRAGMA user_version").fetchone()[0]
    finally:
        c.close()


def test_migration_v4_to_v5_on_a_copy_and_rollback(tmp_path):
    token = "synthetic-token-v4"
    original = tmp_path / "v4-original.db"
    _make_v4(original, token)
    data = tmp_path / "data"
    data.mkdir()
    shutil.copy(original, data / "hub.db")
    buf, h = _audit_capture()
    try:
        hub = Hub(tmp_path, verified=False)
    finally:
        logging.getLogger("cloudbridge.audit").removeHandler(h)
    try:
        assert hub.db.migrated == (4, 5) and "v4->v5" in buf.getvalue()
        names, cols, version = _schema(data / "hub.db")
        assert version == 5
        assert {"tasks", "task_assets", "tomb_block_task_assets_ins", "tomb_block_task_assets_upd", "tomb_purge_tasks",
                "tomb_null_uploads_pid_ins", "tomb_null_jobs_pid_upd"} <= names
        assert {c for c, _ in dbmod.ASSET_V5_COLUMNS} <= cols
        # data preserved
        assert hub.client.get("/api/v1/me", headers={"Authorization": f"Bearer {token}"}).json()["client_id"] == "c1"
        assert hub.db.one("SELECT COUNT(*) FROM assets")[0] == 3
        assert hub.db.one("SELECT COUNT(*) FROM assets WHERE burst_id IS NULL AND modified_at IS NULL")[0] == 3
        assert hub.db.kv_get("cursor_token") == "tok-v4" and hub.app.state.visibility.count() == 1
        assert hub.db.one("SELECT COUNT(*) FROM purge_queue")[0] == 0   # the start-up pass resumed and cleared it
    finally:
        hub.client.close()
        hub.db.close()
    assert _schema(original)[2] == 4 and "tasks" not in _schema(original)[0]   # the original copy is untouched

    # Re-opening a v5 database is a no-op.
    hub2 = Hub(tmp_path, verified=False)
    assert hub2.db.migrated is None
    now ="2026-11-27T00:00:00.000Z"
    hub2.db.run("INSERT INTO tasks(id,kind,module,idempotency_key,state,created_at,updated_at) VALUES(?,?,?,?,?,?,?)",
                ("a" * 32, "demo.favorite", "demo", "hub:k-000001", "pending", now, now))
    hub2.db.run("INSERT INTO task_assets(task_id,asset_id) VALUES(?,?)", ("a" * 32, asset_id(1)))
    hub2.client.close()
    hub2.db.close()

    # Rollback to 0.2.x: it runs its own CREATE ... IF NOT EXISTS script, writes with its 16-column upsert, tombstones
    # an asset through hidden_tombstones (its _tombstone), and sets user_version back to 4.
    c = sqlite3.connect(str(data / "hub.db"))
    c.executescript(V4_SCHEMA)
    c.execute(OLD_UPSERT, (asset_id(0), "2026-11-01T00:00:00Z", "image", "[]", 0, 1, 1, None, 0, None, None, None,
                           None, None, None, now))
    row = c.execute("SELECT * FROM assets WHERE id=?", (asset_id(0),)).fetchone()
    assert row is not None
    c.execute("INSERT INTO hidden_tombstones(id,revoke_seq,created_at,generation) VALUES(?,?,?,?)",
              (asset_id(1), 3, now, 2))
    # the v5 trigger removed the task even though the old code knows nothing about tasks
    assert c.execute("SELECT COUNT(*) FROM tasks").fetchone()[0] == 0
    assert c.execute("SELECT COUNT(*) FROM task_assets").fetchone()[0] == 0
    c.execute("PRAGMA user_version=4")
    c.commit()
    c.close()

    # Re-upgrade: migrates v4 -> v5 again (idempotent), data intact.
    hub3 = Hub(tmp_path, verified=False)
    try:
        assert hub3.db.migrated == (4, 5)
        assert hub3.db.one("SELECT COUNT(*) FROM assets")[0] == 2           # asset 1 purged by the start-up pass
        assert hub3.app.state.visibility.count() == 2
        assert {c for c, _ in dbmod.ASSET_V5_COLUMNS} <= _schema(data / "hub.db")[1]
    finally:
        hub3.client.close()
        hub3.db.close()


def test_pid_triggers_null_tombstoned_pointers(paired):
    hub, _, _ = paired
    hidden = asset_id(77)
    hub.db.run("INSERT INTO hidden_tombstones(id,revoke_seq,created_at,generation) VALUES(?,?,?,?)",
               (hidden, 9, "2026-11-27T00:00:00.000Z", 1))
    now = "2026-11-27T00:00:00.000Z"
    hub.db.run("INSERT INTO uploads(id,client_id,sha256,size,state,photos_asset_id,created_at,updated_at) "
               "VALUES('u1','c','" + "0" * 64 + "',1,'imported',?,?,?)", (hidden, now, now))
    hub.db.run("INSERT INTO jobs(id,kind,upload_id,state,created_at,updated_at) VALUES('j1','import_upload','u1',"
               "'running',?,?)", (now, now))
    hub.db.run("UPDATE jobs SET photos_asset_id=? WHERE id='j1'", (hidden,))
    assert hub.db.one("SELECT photos_asset_id FROM uploads WHERE id='u1'")[0] is None
    assert hub.db.one("SELECT photos_asset_id FROM jobs WHERE id='j1'")[0] is None
