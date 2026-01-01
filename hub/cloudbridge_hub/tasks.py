# SPDX-FileCopyrightText: 2026 CloudBridge contributors
# SPDX-License-Identifier: AGPL-3.0-only

"""Module task queue (schema v5, docs/api-reference.md section 5c).

Connector work for modules goes into `tasks` rather than `jobs` (whose kind CHECK is closed). A task is created by hub
code (a module route, through `HubContext.tasks`), never directly by a device. Kinds are `<module>.<action>` and must be
registered (`HubModule.task_actions`). Every asset a task touches is listed in `task_assets`:

- a tombstoned or unknown asset is refused at creation (404, never echoing the id);
- `tomb_block_task_assets_*` stop any code from linking a tombstoned id later;
- a new tombstone deletes every task that references it (trigger `tomb_purge_tasks`, plus the `tasks` purge hook in
  the same transaction and in the defensive purge);
- tasks referencing a tombstoned id are never leased, and their content/complete calls answer 404 and drop the task.

Task content files live in `data/tasks/<task_id>.bin`. A purged task leaves its file orphaned (the row that named it is
gone); `remove_orphan_content` deletes every file without a live task, and the purge queue does not forget any id while
an orphan remains.

Write-back (docs/api-reference.md section 7) is reserved and disabled: no write-back action is registered by the hub.
"""

from __future__ import annotations

import json
import os
import re
import sqlite3
from pathlib import Path
from typing import Any, Iterable

from datetime import datetime, timezone

from .db import Database, _fmt, utcnow
from .modules import ModuleRegistry, PurgeHook
from .security import new_id
from .visibility import ASSET_ID_RE, Visibility

TASK_ID_RE = re.compile(r"[0-9a-f]{32}")
IDEMPOTENCY_KEY_RE = re.compile(r"[A-Za-z0-9_.:-]{8,128}")
MAX_TASK_ASSETS = 1000
MAX_PAYLOAD_BYTES = 32 * 1024
MAX_RESULT_BYTES = 32 * 1024
_SQL_IN_CHUNK = 500


def _fmt_ts(ago_s: float) -> str:
    """RFC 3339 (the tasks.updated_at format) of `ago_s` seconds ago, on the visibility clock (tests move it)."""
    from . import visibility
    return _fmt(datetime.fromtimestamp(visibility._now() - ago_s, tz=timezone.utc))


class TaskError(Exception):
    def __init__(self, status: int, code: str, message: str):
        super().__init__(message)
        self.status, self.code, self.message = status, code, message


def _chunks(seq: list[str], n: int = _SQL_IN_CHUNK):
    for i in range(0, len(seq), n):
        yield seq[i:i + n]


# Anything shaped like an asset id (26 chars of lowercase base32) standing on its own inside a string. Asset ids belong
# in task_assets only (that is what tombstones and purges act on), never in payload or result JSON.
_EMBEDDED_ASSET_ID_RE = re.compile(r"(?<![A-Za-z0-9])[a-z2-7]{26}(?![A-Za-z0-9])")


def contains_asset_id(value: Any) -> bool:
    """True if any string (key or value, at any depth) in a JSON value contains an asset-id-shaped token."""
    stack = [value]
    while stack:
        v = stack.pop()
        if isinstance(v, str):
            if _EMBEDDED_ASSET_ID_RE.search(v):
                return True
        elif isinstance(v, dict):
            stack.extend(v.keys())
            stack.extend(v.values())
        elif isinstance(v, (list, tuple)):
            stack.extend(v)
    return False


def _json(value: Any, max_bytes: int, what: str) -> str:
    try:
        text = json.dumps(value, separators=(",", ":"), allow_nan=False, sort_keys=True)
    except (TypeError, ValueError):
        raise TaskError(422, "invalid", f"{what} must be JSON-serialisable without NaN/Infinity")
    if len(text.encode("utf-8")) > max_bytes:
        raise TaskError(413, "payload_too_large", f"{what} exceeds {max_bytes} bytes")
    return text


# ---- purge hook (core, registered before any module hook) ----------------------------------------------------------
def purge_task_rows(c: sqlite3.Connection, ids: list[str]) -> None:
    """Delete every task that references any of `ids`, and all links of those tasks."""
    for part in _chunks(list(ids)):
        q = ",".join("?" * len(part))
        tids = [r[0] for r in c.execute(f"SELECT DISTINCT task_id FROM task_assets WHERE asset_id IN ({q})", part)]
        for tpart in _chunks(tids):
            tq = ",".join("?" * len(tpart))
            c.execute(f"DELETE FROM tasks WHERE id IN ({tq})", tpart)
            c.execute(f"DELETE FROM task_assets WHERE task_id IN ({tq})", tpart)


def task_rows_present(c: sqlite3.Connection, asset_id: str) -> bool:
    return c.execute("SELECT 1 FROM task_assets WHERE asset_id=? LIMIT 1", (asset_id,)).fetchone() is not None


def task_stale_ids(c: sqlite3.Connection) -> list[str]:
    return [r[0] for r in c.execute(
        "SELECT DISTINCT ta.asset_id FROM task_assets ta JOIN hidden_tombstones t ON t.id=ta.asset_id")]


TASKS_PURGE_HOOK = PurgeHook(kind="tasks", columns=(("task_assets", "asset_id"),), purge_rows=purge_task_rows,
                             rows_present=task_rows_present, stale_ids=task_stale_ids)

# SQL fragment: the task (alias t) references no tombstoned asset.
_NOT_BLOCKED = ("NOT EXISTS (SELECT 1 FROM task_assets ta JOIN hidden_tombstones h ON h.id=ta.asset_id "
                "WHERE ta.task_id=t.id)")


def fail_client_tasks(db: Database, client_id: str, tasks_dir: Path | None = None,
                      reason: str = "client_revoked") -> int:
    """Revocation: fail every unfinished task created by the client, so nothing it asked for runs afterwards, and
    delete the content files of all of its tasks. Returns the number of tasks failed."""
    with db.tx() as c:
        n = c.execute("UPDATE tasks SET state='failed', error=?, lease_expires_at=NULL, updated_at=? "
                      "WHERE client_id=? AND state IN ('pending','running')", (reason, utcnow(), client_id)).rowcount
        ids = [r[0] for r in c.execute("SELECT id FROM tasks WHERE client_id=? AND content_sha256 IS NOT NULL",
                                       (client_id,))]
        c.execute("UPDATE tasks SET content_sha256=NULL, content_size=NULL, content_type=NULL WHERE client_id=?",
                  (client_id,))
    if tasks_dir is not None:
        for tid in ids:
            if TASK_ID_RE.fullmatch(tid):
                (tasks_dir / f"{tid}.bin").unlink(missing_ok=True)
    return n


class TaskQueue:
    def __init__(self, db: Database, registry: ModuleRegistry, tasks_dir: Path):
        self.db, self.registry, self.tasks_dir = db, registry, tasks_dir

    # ---- creation (hub code only) ----------------------------------------------------------------------------
    def create(self, module_id: str, action: str, payload: dict | None, asset_ids: Iterable[str],
               idempotency_key: str, client_id: str | None = None) -> tuple[dict, bool]:
        """Create a pending task, or return the existing one for the same creator and idempotency key.
        Returns ({task_id, kind, state}, created). Refuses unknown kinds (422), bad keys (422), and any asset id that
        is tombstoned or not in the index (404, the id is never echoed)."""
        kind = f"{module_id}.{action}"
        if self.registry.split_task_kind(kind) is None:
            raise TaskError(422, "invalid", "unknown task kind")
        if not isinstance(idempotency_key, str) or not IDEMPOTENCY_KEY_RE.fullmatch(idempotency_key):
            raise TaskError(422, "invalid", "idempotency_key must match [A-Za-z0-9_.:-]{8,128}")
        if payload is None:
            payload = {}
        if not isinstance(payload, dict):
            raise TaskError(422, "invalid", "payload must be a JSON object")
        payload_text = _json(payload, MAX_PAYLOAD_BYTES, "payload")
        if contains_asset_id(payload):
            raise TaskError(422, "invalid", "asset ids belong in asset_ids, never in the payload")
        ids = list(dict.fromkeys(asset_ids))
        if len(ids) > MAX_TASK_ASSETS:
            raise TaskError(413, "payload_too_large", f"at most {MAX_TASK_ASSETS} assets per task")
        for i in ids:
            if not isinstance(i, str) or not ASSET_ID_RE.fullmatch(i):
                raise TaskError(422, "invalid", "invalid asset id")
        ns_key = f"{client_id or 'hub'}:{idempotency_key}"
        with self.db.tx() as c:
            ex = c.execute("SELECT id, kind, state FROM tasks WHERE idempotency_key=?", (ns_key,)).fetchone()
            if ex is not None:
                if ex["kind"] != kind:
                    raise TaskError(409, "conflict", "idempotency_key already used for a different task")
                return {"task_id": ex["id"], "kind": ex["kind"], "state": ex["state"]}, False
            present = 0
            for part in _chunks(ids):
                if Visibility.tombstoned_subset(c, part):
                    raise TaskError(404, "not_found", "asset not found")
                q = ",".join("?" * len(part))
                present += c.execute(f"SELECT COUNT(*) FROM assets WHERE id IN ({q})", part).fetchone()[0]
            if present != len(ids):
                raise TaskError(404, "not_found", "asset not found")
            tid = new_id()
            now = utcnow()
            c.execute("INSERT INTO tasks(id,kind,module,idempotency_key,client_id,state,payload,created_at,updated_at) "
                      "VALUES(?,?,?,?,?,'pending',?,?,?)", (tid, kind, module_id, ns_key, client_id, payload_text,
                                                             now, now))
            c.executemany("INSERT OR IGNORE INTO task_assets(task_id,asset_id) VALUES(?,?)", [(tid, i) for i in ids])
            # A link silently dropped by a tombstone trigger would leave the task pointing at nothing: refuse instead
            # (the exception rolls the whole creation back).
            if c.execute("SELECT COUNT(*) FROM task_assets WHERE task_id=?", (tid,)).fetchone()[0] != len(ids):
                raise TaskError(404, "not_found", "asset not found")
        return {"task_id": tid, "kind": kind, "state": "pending"}, True

    # ---- connector side ----------------------------------------------------------------------------------------
    def available_modules(self) -> set[str]:
        """Registered modules the connector's latest heartbeat reports as available (docs/MODULES.md §3). Tasks are
        only handed to a connector that has announced the module, so an older connector never receives one."""
        out = set()
        for r in self.db.all("SELECT key, value FROM kv WHERE substr(key,1,13)='module_state:'"):
            mid = r["key"][13:]
            if self.registry.get(mid) is None:
                continue
            try:
                if json.loads(r["value"]).get("available") is True:
                    out.add(mid)
            except (ValueError, AttributeError):
                continue
        return out

    def _leasable_sql(self, kinds: list[str]) -> str:
        q = ",".join("?" * len(kinds))
        return (f"t.state='pending' AND t.kind IN ({q}) AND (t.client_id IS NULL OR EXISTS (SELECT 1 FROM clients cl "
                f"WHERE cl.id=t.client_id AND cl.revoked_at IS NULL)) AND {_NOT_BLOCKED}")

    def lease(self, c: sqlite3.Connection, room: int, modules: set[str], lease_until: float,
              connector_id: str) -> list[dict]:
        """Inside the caller's transaction: hand out up to `room` pending tasks of the given modules to `connector_id`
        (the only client that may then upload content or complete them). Tasks of revoked clients, of unregistered
        kinds, or referencing a tombstoned asset are never handed out."""
        kinds = self.registry.task_kinds(modules)
        if room <= 0 or not kinds:
            return []
        rows = c.execute(f"SELECT t.id, t.kind, t.module, t.payload FROM tasks t WHERE {self._leasable_sql(kinds)} "
                         "ORDER BY t.created_at LIMIT ?", (*kinds, room)).fetchall()
        out = []
        now = utcnow()
        for r in rows:
            c.execute("UPDATE tasks SET state='running', leased_to=?, lease_expires_at=?, updated_at=? WHERE id=?",
                      (connector_id, lease_until, now, r["id"]))
            aids = [x[0] for x in c.execute("SELECT asset_id FROM task_assets WHERE task_id=? ORDER BY asset_id",
                                            (r["id"],))]
            out.append({"job_id": r["id"], "task_id": r["id"], "kind": r["kind"], "module": r["module"],
                        "payload": json.loads(r["payload"] or "{}"), "asset_ids": aids})
        return out

    def pending_count(self, modules: set[str]) -> int:
        kinds = self.registry.task_kinds(modules)
        if not kinds:
            return 0
        return int(self.db.one(f"SELECT COUNT(*) AS n FROM tasks t WHERE {self._leasable_sql(kinds)}", kinds)["n"])

    def requeue_expired(self, now: float) -> list[sqlite3.Row]:
        """Running tasks whose lease expired go back to pending (like jobs)."""
        with self.db.tx() as c:
            expired = c.execute("SELECT id, kind FROM tasks WHERE state='running' AND lease_expires_at<?",
                                (now,)).fetchall()
            for t in expired:
                c.execute("UPDATE tasks SET state='pending', leased_to=NULL, lease_expires_at=NULL, updated_at=? "
                          "WHERE id=?", (utcnow(), t["id"]))
        return expired

    def get(self, task_id: str) -> sqlite3.Row | None:
        if not isinstance(task_id, str) or not TASK_ID_RE.fullmatch(task_id):
            return None
        return self.db.one("SELECT * FROM tasks WHERE id=?", (task_id,))

    def blocked(self, task_id: str) -> bool:
        """True when the task references a tombstoned asset."""
        return self.db.one(f"SELECT 1 FROM tasks t WHERE t.id=? AND NOT ({_NOT_BLOCKED})", (task_id,)) is not None

    def drop(self, task_id: str) -> None:
        """Remove a task, its links and its content file."""
        with self.db.tx() as c:
            c.execute("DELETE FROM task_assets WHERE task_id=?", (task_id,))
            c.execute("DELETE FROM tasks WHERE id=?", (task_id,))
        self.content_path(task_id).unlink(missing_ok=True)

    def content_path(self, task_id: str) -> Path:
        if not TASK_ID_RE.fullmatch(task_id):
            raise ValueError("invalid task id")
        return self.tasks_dir / f"{task_id}.bin"

    def set_content(self, task_id: str, sha256: str, size: int, content_type: str, connector_id: str) -> bool:
        return self.db.run(f"UPDATE tasks SET content_sha256=?, content_size=?, content_type=?, updated_at=? "
                           f"WHERE id=? AND state='running' AND leased_to=? AND id IN (SELECT t.id FROM tasks t "
                           f"WHERE t.id=? AND {_NOT_BLOCKED})",
                           (sha256, size, content_type, utcnow(), task_id, connector_id, task_id)) == 1

    def content_bytes(self) -> int:
        return int(self.db.one("SELECT COALESCE(SUM(content_size),0) AS n FROM tasks")["n"])

    def _drop_content(self, task_id: str) -> None:
        self.db.run("UPDATE tasks SET content_sha256=NULL, content_size=NULL, content_type=NULL WHERE id=?",
                    (task_id,))
        self.content_path(task_id).unlink(missing_ok=True)

    def complete(self, task_id: str, ok: bool, result: Any, error: str | None, connector_id: str) -> str | None:
        """Finish a running task leased to `connector_id`. Returns the new state, or None if it was not running under
        that lease (or is blocked) when the update ran. The content file is deleted on failure, and on success unless
        the module declared keep_task_content."""
        state = "done" if ok else "failed"
        if result is not None and contains_asset_id(result):
            raise TaskError(422, "invalid", "asset ids belong in the task's asset_ids, never in the result")
        result_text = None if result is None else _json(result, MAX_RESULT_BYTES, "result")
        err_text = None if ok else ((error or "")[:200] or "task_failed")
        n = self.db.run(f"UPDATE tasks SET state=?, result=?, error=?, lease_expires_at=NULL, updated_at=? "
                        f"WHERE id=? AND state='running' AND leased_to=? AND id IN (SELECT t.id FROM tasks t "
                        f"WHERE t.id=? AND {_NOT_BLOCKED})",
                        (state, result_text, err_text, utcnow(), task_id, connector_id, task_id))
        if n != 1:
            return None
        row = self.db.one("SELECT module FROM tasks WHERE id=?", (task_id,))
        mod = self.registry.get(row["module"]) if row else None
        if not ok or mod is None or not mod.keep_task_content:
            self._drop_content(task_id)
        return state

    def reap_finished(self, retention_s: float) -> int:
        """Housekeeping: delete done/failed tasks last updated more than `retention_s` ago, with their links and
        content files. Returns the number deleted."""
        cutoff = _fmt_ts(retention_s)
        with self.db.tx() as c:
            ids = [r[0] for r in c.execute("SELECT id FROM tasks WHERE state IN ('done','failed') AND updated_at<?",
                                           (cutoff,))]
            for part in _chunks(ids):
                q = ",".join("?" * len(part))
                c.execute(f"DELETE FROM task_assets WHERE task_id IN ({q})", part)
                c.execute(f"DELETE FROM tasks WHERE id IN ({q})", part)
        for tid in ids:
            if TASK_ID_RE.fullmatch(tid):
                self.content_path(tid).unlink(missing_ok=True)
        return len(ids)

    # ---- device side -------------------------------------------------------------------------------------------
    def status_for(self, client_id: str, task_id: str) -> dict | None:
        """Scoped exactly like GET /api/v1/jobs/{id}: only the creating client sees it; connector text (error,
        result) is never echoed. A task referencing a tombstoned asset does not exist for anyone.
        Invariant: this must never return `result` or content (or anything derived from them): this route is not
        behind the visibility expiry gate. A module that needs to show a result serves it from its own visual route."""
        if not isinstance(task_id, str) or not TASK_ID_RE.fullmatch(task_id):
            return None
        r = self.db.one(f"SELECT t.id, t.kind, t.state FROM tasks t WHERE t.id=? AND t.client_id=? AND {_NOT_BLOCKED}",
                        (task_id, client_id))
        if r is None:
            return None
        return {"task_id": r["id"], "kind": r["kind"], "state": r["state"],
                "error": "task_failed" if r["state"] == "failed" else None}

    # ---- content files of purged tasks -------------------------------------------------------------------------
    def orphan_content(self) -> list[Path]:
        """Files in the tasks directory that belong to no live task (or have an unexpected name)."""
        try:
            entries = list(os.scandir(self.tasks_dir))
        except FileNotFoundError:
            return []
        out = []
        for e in entries:
            stem = e.name[:-4] if e.name.endswith(".bin") else None
            if stem is None or not TASK_ID_RE.fullmatch(stem) or \
                    self.db.one("SELECT 1 FROM tasks WHERE id=?", (stem,)) is None:
                out.append(Path(e.path))
        return out

    def remove_orphan_content(self) -> tuple[int, int]:
        """Delete orphaned task content files. Returns (removed, remaining)."""
        removed = 0
        for p in self.orphan_content():
            try:
                if p.is_dir() and not p.is_symlink():
                    continue
                p.unlink(missing_ok=True)
                removed += 1
            except OSError:
                pass
        remaining = sum(1 for p in self.orphan_content() if not (p.is_dir() and not p.is_symlink()))
        return removed, remaining
