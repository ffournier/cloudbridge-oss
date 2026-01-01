# SPDX-FileCopyrightText: 2026 CloudBridge contributors
# SPDX-License-Identifier: AGPL-3.0-only

"""Shared machinery for the read-only Apple modules: calendar, reminders, contacts (docs/modules/APPLE_MODULES.md).

Each module is a snapshot cache: the Mac connector pushes its data in ordered chunks (`POST /connector/m/<id>/sync`),
devices read it (`GET /m/<id>/...`). This file holds what the three have in common:

- the hub switch: `CB_MODULES_ENABLED` (comma-separated ids, default empty = every Apple module OFF). A disabled module
  keeps its routes (so devices can ask `/state`), refuses data with `409 module_disabled`, and its tables are emptied
  at every hub start while it stays disabled;
- the chunked sync protocol (sync_id + seq, final chunk deletes what the sync did not touch);
- `/state`, `/refresh` (a `<id>.refresh` connector task) and `/connector/.../clear`;
- strict input models: opaque 32-hex ids, length-capped strings, RFC 3339 timestamps normalised to seconds (so they
  compare lexicographically).

None of these modules stores an asset id or anything derived from Photos: `visual=False`, no purge hooks, and the
invariant meta-tests scan their tables like any other. Module content is never logged; audit lines carry the module
id (`kind`), status and counts only.
"""

from __future__ import annotations

import base64
import json
import re
import sqlite3
import time
import unicodedata
from dataclasses import dataclass
from datetime import datetime, timezone
from typing import Any, Callable, Iterable

from fastapi import APIRouter, Request
from fastapi.responses import JSONResponse
from pydantic import BaseModel, ConfigDict, Field, ValidationError, field_validator
from starlette.requests import ClientDisconnect

from . import HubModule, ModuleRegistry

APPLE_MODULE_IDS = ("calendar", "contacts", "reminders")
ENABLED_ENV = "CB_MODULES_ENABLED"

OPAQUE_ID_RE = re.compile(r"[0-9a-f]{32}")
OpaqueId = Field(pattern=r"^[0-9a-f]{32}$")
COLOR_RE = re.compile(r"#[0-9A-Fa-f]{6}")
MAX_ITEMS_PER_CHUNK = 500


# ---- hub switch ------------------------------------------------------------------------------------------------------
def enabled_modules(settings: Any) -> set[str]:
    """Apple modules the owner enabled on the hub: `Settings.modules_enabled` (from `CB_MODULES_ENABLED`, config.py).
    Unknown ids are ignored."""
    raw = settings.modules_enabled
    if isinstance(raw, (set, frozenset, list, tuple)):
        items = raw
    else:
        items = str(raw).split(",")
    return {x.strip().lower() for x in items if x and x.strip().lower() in APPLE_MODULE_IDS}


# ---- input helpers ---------------------------------------------------------------------------------------------------
class In(BaseModel):
    """Forward compatible: unknown fields from a newer connector are ignored."""
    model_config = ConfigDict(extra="ignore")


def norm_ts(value: str | None) -> str | None:
    """RFC 3339 → `YYYY-MM-DDTHH:MM:SSZ` (UTC, seconds). Raises ValueError (→ 422) for anything else."""
    if value is None:
        return None
    if not isinstance(value, str) or len(value) > 40:
        raise ValueError("timestamp must be RFC 3339")
    v = value.strip()
    if not re.fullmatch(r"\d{4}-\d{2}-\d{2}[Tt ]\d{2}:\d{2}(:\d{2}(\.\d{1,9})?)?([Zz]|[+-]\d{2}:\d{2})", v):
        raise ValueError("timestamp must be RFC 3339")
    v = re.sub(r"(\.\d{6})\d+", r"\1", v)  # fromisoformat accepts at most microseconds
    dt = datetime.fromisoformat(v.replace("z", "Z").replace("t", "T"))
    if dt.tzinfo is None:
        raise ValueError("timestamp needs a UTC offset")
    return dt.astimezone(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def ts_validator(*fields: str):
    return field_validator(*fields, mode="before")(lambda cls, v: norm_ts(v))


def color_ok(v: str | None) -> str | None:
    if v is None:
        return None
    if not isinstance(v, str) or not COLOR_RE.fullmatch(v):
        raise ValueError("color must be #RRGGBB")
    return v.upper()


def fold(text: str) -> str:
    """Lower-case, accent-free form used for sorting and search (`Élodie` → `elodie`)."""
    nfkd = unicodedata.normalize("NFKD", text)
    return "".join(ch for ch in nfkd if not unicodedata.combining(ch)).casefold()


def b64_cursor(value: Any) -> str:
    return base64.urlsafe_b64encode(json.dumps(value, separators=(",", ":")).encode()).decode().rstrip("=")


def read_cursor(cursor: str | None, err) -> Any:
    if not cursor:
        return None
    if len(cursor) > 512:
        raise err(400, "invalid", "invalid cursor")
    try:
        return json.loads(base64.urlsafe_b64decode(cursor + "=" * (-len(cursor) % 4)))
    except (ValueError, TypeError):
        raise err(400, "invalid", "invalid cursor")


def require_opaque(value: str, err, what: str = "id") -> str:
    if not isinstance(value, str) or not OPAQUE_ID_RE.fullmatch(value):
        raise err(400, "invalid", f"invalid {what}")
    return value


def _reject_constant(_c):
    raise ValueError("NaN/Infinity are not JSON")


async def read_model(request: Request, model: type[BaseModel], max_bytes: int, err) -> Any:
    """Bounded JSON body → model. 413 above `max_bytes`, 400 for bad JSON, 422 with field names (never values)."""
    buf = bytearray()
    try:
        async for chunk in request.stream():
            buf += chunk
            if len(buf) > max_bytes:
                raise err(413, "payload_too_large", "request body too large")
    except ClientDisconnect:
        raise err(400, "invalid", "client disconnected")
    try:
        data = json.loads(buf or b"null", parse_constant=_reject_constant)
    except (RecursionError, ValueError):
        raise err(400, "invalid", "body is not valid JSON")
    try:
        return model.model_validate(data)
    except ValidationError as e:
        fields = sorted({".".join(str(p) for p in x.get("loc", ())) for x in e.errors()})
        raise err(422, "invalid", "invalid fields: " + ", ".join(fields)[:500])
    except RecursionError:
        raise err(400, "invalid", "body nested too deeply")


class SyncChunk(In):
    """Fields every sync chunk carries. Modules subclass it with their collections."""
    sync_id: str = Field(pattern=r"^[0-9a-f]{32}$")
    seq: int = Field(ge=0, le=100_000)
    final: bool = False


# ---- module spec -----------------------------------------------------------------------------------------------------
@dataclass(frozen=True)
class Collection:
    """One synced collection: chunk key → table. `row(item)` returns the column values (without sync_id/updated_at)."""
    key: str
    table: str
    row: Callable[[Any], dict]
    pk: tuple[str, ...] = ("id",)


@dataclass(frozen=True)
class AppleModuleSpec:
    id: str
    chunk_model: type[SyncChunk]
    collections: tuple[Collection, ...]
    schema: tuple[str, ...]
    # Extra tables cleared with the module (e.g. membership tables written by `after_upsert`), with a sync_id column.
    extra_tables: tuple[str, ...] = ()
    counts: Callable[[sqlite3.Connection], dict] = lambda c: {}
    # Called inside the chunk transaction after the collections are upserted.
    after_upsert: Callable[[sqlite3.Connection, Any, str, str], None] | None = None
    # Adds the module's read routes. Receives (router, ctx, guard) where guard() raises 409 while disabled.
    device_routes: Callable[[APIRouter, Any, Callable[[], None]], None] | None = None
    window: bool = False  # the chunk carries window_start/window_end (calendar)

    @property
    def sync_table(self) -> str:
        return f"{self.id}_sync"

    @property
    def data_tables(self) -> tuple[str, ...]:
        return tuple(c.table for c in self.collections) + self.extra_tables


def sync_table_sql(module_id: str) -> str:
    return (f"CREATE TABLE IF NOT EXISTS {module_id}_sync (k INTEGER PRIMARY KEY CHECK (k = 1), sync_id TEXT, "
            "next_seq INTEGER NOT NULL DEFAULT 0, started_at TEXT, window_start TEXT, window_end TEXT)")


def _upsert(c: sqlite3.Connection, coll: Collection, rows: list[dict], sync_id: str, now: str) -> int:
    if not rows:
        return 0
    cols = list(rows[0].keys()) + ["sync_id", "updated_at"]
    updates = ", ".join(f"{k}=excluded.{k}" for k in cols if k not in coll.pk)
    sql = (f"INSERT INTO {coll.table}({', '.join(cols)}) VALUES({', '.join('?' * len(cols))}) "
           f"ON CONFLICT({', '.join(coll.pk)}) DO UPDATE SET {updates}")
    c.executemany(sql, [tuple(r[k] for k in cols[:-2]) + (sync_id, now) for r in rows])
    return len(rows)


def wipe(c: sqlite3.Connection, spec: AppleModuleSpec) -> int:
    n = 0
    for t in spec.data_tables:
        n += c.execute(f"DELETE FROM {t}").rowcount
    c.execute(f"DELETE FROM {spec.sync_table}")
    c.execute("DELETE FROM kv WHERE key=?", (f"module_sync:{spec.id}",))
    return n


def module_report(db, module_id: str) -> dict:
    raw = db.kv_get(f"module_state:{module_id}")
    try:
        st = json.loads(raw) if raw else {}
    except ValueError:
        st = {}
    return {"available": bool(st.get("available")), "authorized": bool(st.get("authorized")),
            "reason": st.get("reason") if isinstance(st.get("reason"), str) else None}


def make_module(spec: AppleModuleSpec) -> HubModule:
    def migrate(c: sqlite3.Connection, from_version: int) -> None:
        for stmt in spec.schema:
            c.execute(stmt)
        c.execute(sync_table_sql(spec.id))

    def build(ctx):
        db, err, s = ctx.db, ctx.err, ctx.settings
        enabled = spec.id in enabled_modules(s)
        if not enabled:
            # Disable = purge: nothing of a disabled module stays on the hub.
            with db.tx() as c:
                n = wipe(c, spec)
            if n:
                ctx.audit("module_disabled_purge", None, "ok", kind=spec.id, count=n)

        def guard() -> None:
            if not enabled:
                raise err(409, "module_disabled", "this module is disabled on the hub")

        dev, conn = APIRouter(), APIRouter()

        @dev.get("/state")
        async def state():
            online = ctx.connector_online()
            rep = module_report(db, spec.id)
            if not online:
                rep["available"] = False
                if rep["reason"] is None:
                    rep["reason"] = "connector_offline"
            with db.lock:
                counts = spec.counts(db.conn) if enabled else {}
                win = db.conn.execute(f"SELECT window_start, window_end FROM {spec.sync_table} WHERE k=1").fetchone()
            out = {"module": spec.id, "enabled": enabled, "connector": {"online": online, **rep},
                   "last_sync_at": db.kv_get(f"module_sync:{spec.id}") if enabled else None,
                   "counts": counts}
            if spec.window:
                out["window"] = ({"start": win["window_start"], "end": win["window_end"]}
                                 if enabled and win is not None and win["window_start"] else None)
            return out

        @dev.post("/refresh")
        async def refresh(request: Request):
            guard()
            if not ctx.connector_online() or spec.id not in ctx.tasks.available_modules():
                raise err(503, "connector_offline", "the Mac connector is offline or has not enabled this module")
            key = f"refresh-{int(time.time() // 60)}"  # one task per device per minute, however often it is asked
            out, _created = ctx.tasks.create(spec.id, "refresh", {}, [], key, request.state.client_id)
            return JSONResponse(out, status_code=202)

        if spec.device_routes is not None:
            spec.device_routes(dev, ctx, guard)

        @conn.post("/sync")
        async def sync(request: Request):
            guard()
            body = await read_model(request, spec.chunk_model, s.max_json_small_bytes, err)
            for coll in spec.collections:
                if len(getattr(body, coll.key)) > MAX_ITEMS_PER_CHUNK:
                    raise err(413, "payload_too_large", f"at most {MAX_ITEMS_PER_CHUNK} {coll.key} per chunk")
            now = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())
            removed = upserted = 0
            with db.tx() as c:
                cur = c.execute(f"SELECT sync_id, next_seq FROM {spec.sync_table} WHERE k=1").fetchone()
                if body.seq == 0:
                    win = (getattr(body, "window_start", None), getattr(body, "window_end", None))
                    c.execute(f"INSERT INTO {spec.sync_table}(k, sync_id, next_seq, started_at) VALUES(1, ?, 1, ?) "
                              "ON CONFLICT(k) DO UPDATE SET sync_id=excluded.sync_id, next_seq=1, "
                              "started_at=excluded.started_at", (body.sync_id, now))
                    pending_window = win
                elif cur is None or cur["sync_id"] != body.sync_id or cur["next_seq"] != body.seq:
                    raise err(409, "sync_out_of_order", "restart the sync from seq 0")
                else:
                    c.execute(f"UPDATE {spec.sync_table} SET next_seq=? WHERE k=1", (body.seq + 1,))
                    pending_window = (getattr(body, "window_start", None), getattr(body, "window_end", None))
                for coll in spec.collections:
                    rows = [coll.row(item) for item in getattr(body, coll.key)]
                    upserted += _upsert(c, coll, rows, body.sync_id, now)
                if spec.after_upsert is not None:
                    spec.after_upsert(c, body, body.sync_id, now)
                if body.final:
                    for t in spec.data_tables:
                        removed += c.execute(f"DELETE FROM {t} WHERE sync_id != ?", (body.sync_id,)).rowcount
                    ws, we = pending_window
                    c.execute(f"UPDATE {spec.sync_table} SET next_seq=0, window_start=?, window_end=? WHERE k=1",
                              (ws, we))
                    c.execute("INSERT INTO kv(key,value) VALUES(?,?) ON CONFLICT(key) DO UPDATE SET value=excluded.value",
                              (f"module_sync:{spec.id}", now))
            if body.final:
                ctx.audit("module_sync", request.state.client_id, "ok", kind=spec.id, count=upserted, removed=removed)
            return {"ok": True, "upserted": upserted, "removed": removed, "final": body.final}

        @conn.post("/clear")
        async def clear(request: Request):
            with db.tx() as c:
                n = wipe(c, spec)
            ctx.audit("module_clear", request.state.client_id, "ok", kind=spec.id, count=n)
            return {"ok": True, "removed": n}

        return dev, conn

    def has_cache(db, settings) -> bool:
        # A completed sync leaves `module_sync:<id>`; disable, clear and opt-out wipe it together with the rows.
        return spec.id in enabled_modules(settings) and db.kv_get(f"module_sync:{spec.id}") is not None

    return HubModule(id=spec.id, build=build, visual=False, task_actions=frozenset({"refresh"}),
                     schema_version=1, migrate=migrate, has_cache=has_cache,
                     is_enabled=lambda settings: spec.id in enabled_modules(settings))


def register_apple_modules(registry: ModuleRegistry, only: Iterable[str] | None = None) -> None:
    """Register calendar, contacts and reminders (all OFF until enabled with CB_MODULES_ENABLED)."""
    from .calendar import SPEC as CALENDAR
    from .contacts import SPEC as CONTACTS
    from .reminders import SPEC as REMINDERS

    wanted = set(only) if only is not None else set(APPLE_MODULE_IDS)
    for spec in (CALENDAR, CONTACTS, REMINDERS):
        if spec.id in wanted and registry.get(spec.id) is None:
            registry.register(make_module(spec))
