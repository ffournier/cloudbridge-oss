# SPDX-FileCopyrightText: 2026 CloudBridge contributors
# SPDX-License-Identifier: AGPL-3.0-only

"""Fixes from the independent review of hub 0.3.0: misbehaving purge hooks never block hiding, orphaned task content
after a retried tasks hook, task retention and quota, no asset ids outside task_assets, leaseholder-only task calls,
rate-limited hook audit lines. All data is synthetic."""

from __future__ import annotations

import hashlib
import io
import logging
import secrets
import time

import pytest

from cloudbridge_hub import visibility
from cloudbridge_hub.modules import HubModule, ModuleRegistry, run_migrations
from cloudbridge_hub.tasks import TaskError, contains_asset_id, fail_client_tasks
from conftest import Hub, asset_id
from test_platform_hooks import W, _gen, w  # noqa: F401 - `w` is the shared fixture


def _content(w, tid, body=b"content", headers=None):
    return w.c.put(f"/api/v1/connector/tasks/{tid}/content", headers={**(headers or w.conn),
                   "X-Content-SHA256": hashlib.sha256(body).hexdigest(), "Content-Type": "image/jpeg"}, content=body)


def _leased_task(w, aid, key="key-000001"):
    tid = w.task(aid, key=key).json()["task_id"]
    w.announce()
    assert [j["task_id"] for j in w.poll()] == [tid]
    return tid


# ---- 1. misbehaving hooks never block hiding ------------------------------------------------------------------------
MISBEHAVIOURS = ["rollback", "rollback_begin", "commit", "release", "systemexit"]


def _assert_hidden(w, aid):
    vis = w.hub.app.state.visibility
    assert vis.is_tombstoned(aid)
    assert w.n("SELECT COUNT(*) FROM assets WHERE id=?", (aid,)) == 0                 # core purge done
    assert w.n("SELECT COUNT(*) FROM revocations WHERE asset_id=?", (aid,)) == 1
    assert w.c.get(f"/api/v1/assets/{aid}", headers=w.dev).status_code == 404
    assert w.c.get("/api/v1/m/demo/items", headers=w.dev).json() == {"ids": []}
    assert not w.hub.db.conn.in_transaction                                            # nothing left open


@pytest.mark.parametrize("bad", MISBEHAVIOURS)
def test_misbehaving_hook_delta_still_hides(tmp_path, bad):
    w = W(tmp_path)
    try:
        w.item(w.A[0])
        w.state["misbehave"] = bad
        buf = io.StringIO()
        h = logging.StreamHandler(buf)
        logging.getLogger("cloudbridge.audit").addHandler(h)
        try:
            r = w.c.post("/api/v1/connector/visibility/delta", headers=w.conn,
                         json={"hidden_add": [w.A[0]], "hidden_remove": [], "generation": _gen()})
        finally:
            logging.getLogger("cloudbridge.audit").removeHandler(h)
        assert r.status_code == 200, r.text
        _assert_hidden(w, w.A[0])
        assert '"purge_hook_error"' in buf.getvalue() and w.A[0] not in buf.getvalue()
        row = w.hub.db.one("SELECT * FROM purge_queue WHERE asset_id=?", (w.A[0],))
        if bad in ("rollback", "rollback_begin", "systemexit"):
            # its delete was undone and it keeps misbehaving in the worker: the id stays queued, never forgotten
            assert row is not None and row["last_error_category"] == "module_hook"
            assert w.n("SELECT COUNT(*) FROM demo_items") == 1
        else:  # commit / release: its delete stuck (it cannot be undone), so the rows are verifiably gone
            assert w.n("SELECT COUNT(*) FROM demo_items") == 0
        # once the hook behaves, the worker finishes the purge
        w.state["misbehave"] = None
        w.hub.db.run("UPDATE purge_queue SET next_attempt_at='2000-01-01T00:00:00.000Z'")
        w.hub.app.state.process_purge_queue()
        assert w.n("SELECT COUNT(*) FROM demo_items") == 0 and w.n("SELECT COUNT(*) FROM purge_queue") == 0
    finally:
        w.close()


@pytest.mark.parametrize("bad", MISBEHAVIOURS)
def test_misbehaving_hook_final_sweep_still_hides(tmp_path, bad):
    w = W(tmp_path, verified=False)
    try:
        w.item(w.A[1])
        w.hub.heartbeat(w.conn)
        w.state["misbehave"] = bad
        r = w.c.post("/api/v1/connector/visibility/sweep", headers=w.conn, json={
            "sweep_id": secrets.token_hex(16), "seq": 0, "hidden_ids": [w.A[1]], "final": True,
            "generation": _gen()})
        assert r.status_code == 200, r.text
        assert r.json()["complete"] is True and r.json()["tombstones"] == 1
        w.state["misbehave"] = None
        _assert_hidden(w, w.A[1])
    finally:
        w.close()


def test_misbehaving_hook_in_startup_purge(tmp_path):
    x = W(tmp_path)
    x.item(x.A[2])
    x.hub.db.run("INSERT INTO hidden_tombstones(id,revoke_seq,created_at,generation) VALUES(?,?,?,?)",
                 (x.A[2], 99, "2026-11-27T00:00:00.000Z", 1))
    x.close()
    from demo_module import demo_registry
    state = {**x.state, "misbehave": "rollback"}
    y = Hub(tmp_path, modules=demo_registry(state), verified=False)  # starts despite the hook
    try:
        assert y.db.one("SELECT COUNT(*) FROM assets WHERE id=?", (x.A[2],))[0] == 0
        assert y.db.one("SELECT last_error_category FROM purge_queue WHERE asset_id=?", (x.A[2],))[0] == "module_hook"
    finally:
        y.client.close()
        y.db.close()


def test_hook_audit_is_rate_limited(monkeypatch):
    lines = []
    monkeypatch.setattr(visibility, "audit", lambda *a, **k: lines.append(k))
    clock = [1000.0]
    monkeypatch.setattr(visibility.time, "monotonic", lambda: clock[0])
    for _ in range(5):
        visibility._hook_audit("demo", "error")
    assert lines == [{"kind": "demo", "reason": "error", "count": 1}]
    clock[0] += 61
    visibility._hook_audit("demo", "error")
    assert lines[-1] == {"kind": "demo", "reason": "error", "count": 5}   # the 4 folded in + this one
    visibility._hook_audit("demo", "slow")                                # a different reason is not suppressed
    assert len(lines) == 3


# ---- 2. orphaned task content after a retried tasks hook ------------------------------------------------------------
def test_retried_tasks_hook_removes_task_content(w):
    tid = _leased_task(w, w.A[0])
    assert _content(w, tid).status_code == 200
    path = w.hub.app.state.tasks.content_path(tid)
    with w.hub.db.lock:  # a tombstone written without the trigger or the hook (older code), queued for the worker
        w.hub.db.conn.execute("DROP TRIGGER tomb_purge_tasks")
        w.hub.db.conn.execute("INSERT INTO hidden_tombstones(id,revoke_seq,created_at,generation) VALUES(?,?,?,?)",
                              (w.A[0], 77, "2026-11-27T00:00:00.000Z", 1))
    w.hub.app.state.visibility.enqueue([w.A[0]])
    assert path.exists()
    w.hub.app.state.process_purge_queue()       # the tasks hook deletes the task in the loop; its file goes too
    assert w.n("SELECT COUNT(*) FROM tasks WHERE id=?", (tid,)) == 0
    assert not path.exists() and w.n("SELECT COUNT(*) FROM purge_queue") == 0


# ---- 3. retention and quota -----------------------------------------------------------------------------------------
def test_failed_task_content_deleted(w):
    tid = _leased_task(w, w.A[0])
    assert _content(w, tid).status_code == 200
    w.c.post(f"/api/v1/connector/tasks/{tid}/complete", headers=w.conn, json={"ok": False, "error": "x"})
    assert not w.hub.app.state.tasks.content_path(tid).exists()


def test_keep_task_content_module_keeps_it_until_reaped(tmp_path, monkeypatch):
    w = W(tmp_path, keep_task_content=True)
    try:
        tid = _leased_task(w, w.A[0])
        assert _content(w, tid).status_code == 200
        w.c.post(f"/api/v1/connector/tasks/{tid}/complete", headers=w.conn, json={"ok": True})
        path = w.hub.app.state.tasks.content_path(tid)
        assert path.exists()
        w.hub.app.state.visibility_housekeeping()                      # not old enough yet
        assert path.exists()
        real = visibility._now
        monkeypatch.setattr(visibility, "_now", lambda: real() + 8 * 86400)
        w.hub.app.state.visibility_housekeeping()                      # default retention: 7 days
        assert w.n("SELECT COUNT(*) FROM tasks WHERE id=?", (tid,)) == 0 and not path.exists()
        assert w.n("SELECT COUNT(*) FROM task_assets") == 0
    finally:
        w.close()


def test_reaper_keeps_unfinished_tasks(w, monkeypatch):
    tid = w.task(w.A[0]).json()["task_id"]
    real = visibility._now
    monkeypatch.setattr(visibility, "_now", lambda: real() + 30 * 86400)
    w.hub.app.state.visibility_housekeeping()
    assert w.n("SELECT COUNT(*) FROM tasks WHERE id=?", (tid,)) == 1


def test_revoke_deletes_task_content(w):
    tid = _leased_task(w, w.A[0])
    assert _content(w, tid).status_code == 200
    tq = w.hub.app.state.tasks
    assert fail_client_tasks(w.hub.db, w.dev_id, tq.tasks_dir) == 1
    assert not tq.content_path(tid).exists()
    assert tuple(w.hub.db.one("SELECT state, content_size FROM tasks WHERE id=?", (tid,))) == ("failed", None)


def test_task_content_quota(tmp_path):
    w = W(tmp_path, settings={"task_content_quota_bytes": 10})
    try:
        a = _leased_task(w, w.A[0])
        r = _content(w, a, b"x" * 11)
        assert r.status_code == 507 and r.json()["error"]["code"] == "insufficient_storage"
        assert _content(w, a, b"x" * 8).status_code == 200
        assert _content(w, a, b"y" * 10).status_code == 200      # replacing its own content does not double count
        b = _leased_task(w, w.A[1], key="key-000002")
        assert _content(w, b, b"z").status_code == 507           # quota used up by task a
        assert not w.hub.app.state.tasks.content_path(b).exists()
    finally:
        w.close()


# ---- 4. asset ids only via task_assets ------------------------------------------------------------------------------
def test_asset_ids_rejected_in_payload_and_result(w):
    tq = w.hub.app.state.tasks
    aid = w.A[1]
    for payload in ({"note": aid}, {"list": [1, {"deep": [aid]}]}, {aid: True}, {"ref": f"asset:{aid}"}):
        with pytest.raises(TaskError) as e:
            tq.create("demo", "favorite", payload, [w.A[0]], "key-000009")
        assert e.value.status == 422 and aid not in e.value.message
    assert w.n("SELECT COUNT(*) FROM tasks") == 0
    assert not contains_asset_id({"value": True, "text": "a" * 27, "n": 26, "word": "x" + aid})
    tid = _leased_task(w, w.A[0])
    r = w.c.post(f"/api/v1/connector/tasks/{tid}/complete", headers=w.conn, json={"ok": True, "result": {"x": [aid]}})
    assert r.status_code == 422 and aid not in r.text
    assert w.hub.db.one("SELECT state FROM tasks WHERE id=?", (tid,))[0] == "running"


def test_module_migration_may_only_create_prefixed_tables(tmp_path):
    reg = ModuleRegistry()
    reg.register(HubModule(id="zz", schema_version=1,
                           migrate=lambda c, v: c.execute("CREATE TABLE notes (asset_id TEXT)")))
    with pytest.raises(ValueError):
        Hub(tmp_path, modules=reg)


def test_migration_rule_rolls_back(tmp_path):
    h = Hub(tmp_path)
    try:
        reg = ModuleRegistry()
        reg.register(HubModule(id="zz", schema_version=1,
                               migrate=lambda c, v: c.execute("CREATE TABLE stray (x TEXT)")))
        with pytest.raises(ValueError):
            run_migrations(h.db, reg)
        assert h.db.one("SELECT name FROM sqlite_master WHERE name='stray'") is None
        assert h.db.kv_get("module_schema:zz") is None
    finally:
        h.client.close()
        h.db.close()


# ---- 5. leaseholder only ---------------------------------------------------------------------------------------------
def test_only_the_leaseholder_may_upload_or_complete(w):
    tid = w.task(w.A[0]).json()["task_id"]
    r = w.c.post(f"/api/v1/connector/tasks/{tid}/complete", headers=w.conn, json={"ok": True})
    assert r.status_code == 403                                   # pending: leased to nobody
    w.announce()
    w.poll()
    _, other = w.hub.pair("connector")
    assert _content(w, tid, headers=other).status_code == 403
    assert w.c.post(f"/api/v1/connector/tasks/{tid}/complete", headers=other, json={"ok": True}).status_code == 403
    assert _content(w, tid).status_code == 200
    assert w.c.post(f"/api/v1/connector/tasks/{tid}/complete", headers=w.conn, json={"ok": True}).json() == {
        "ok": True, "state": "done"}
    assert w.c.post(f"/api/v1/connector/tasks/{tid}/complete", headers=other, json={"ok": True}).status_code == 403
    # after a lease expiry the task is leased afresh (possibly to another connector)
    tid2 = w.task(w.A[1], key="key-000002").json()["task_id"]
    w.poll()
    w.hub.db.run("UPDATE tasks SET lease_expires_at=1 WHERE id=?", (tid2,))
    w.c.get("/api/v1/connector/jobs?wait=0", headers=other)
    assert w.hub.db.one("SELECT state FROM tasks WHERE id=?", (tid2,))[0] == "running"
    assert w.c.post(f"/api/v1/connector/tasks/{tid2}/complete", headers=w.conn, json={"ok": True}).status_code == 403
    assert w.c.post(f"/api/v1/connector/tasks/{tid2}/complete", headers=other, json={"ok": True}).status_code == 200
