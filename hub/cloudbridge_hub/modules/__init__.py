# SPDX-FileCopyrightText: 2026 CloudBridge contributors
# SPDX-License-Identifier: AGPL-3.0-only

"""Module registry (docs/MODULES.md §3-4).

Each module (drive, notes, calendar, ...) lives in `cloudbridge_hub/modules/<id>.py` and registers a `HubModule`:

- `build(ctx) -> (device_router, connector_router)`: the factory. It receives a `HubContext` (database, visibility,
  storage, settings, audit, the auth dependencies, `get_asset`, `connector_online`, `not_tombstoned` and the task
  queue) and returns its routers, either of which may be None. Static `device_router` / `connector_router` are still
  accepted for modules that need no context; a module sets one or the other, never both.
- `visual` (default **True**, fail closed): the device router is mounted behind the visibility expiry gate
  (`visual_device_dep`, `423 visibility_expired` while expired, docs/api-reference.md section 5b). A module that serves nothing
  derived from photos must say so explicitly with `visual=False`. Review rule: `visual=False` only lifts the expiry
  gate; any such route that still names or lists asset ids must use `get_asset` / `not_tombstoned` like every other.
- `task_actions`: the actions it accepts as connector tasks; task kinds are `<module>.<action>` (docs/api-reference.md section 5c).
- `purge`: its `PurgeHook`s. Any module table that stores an asset id must have one, plus a tombstone-blocking trigger
  (`tests/test_invariants.py` fails otherwise).
- `schema_version` + `migrate(conn, from_version)`: its own schema-migration step, run once per version bump inside a
  transaction at hub start; the applied version is kept in kv `module_schema:<id>`.

Device routers are mounted at `/api/v1/m/<id>`, connector routers at `/api/v1/connector/m/<id>`.
Built-in modules: `library` (modules/library.py: task actions only, no routers here) and the read-only Apple
modules calendar, contacts, reminders (`apple.py`, OFF by default). Photos keeps its existing un-namespaced routes.
Module content must never be written to logs: audit lines carry module id, action and status only.
"""

from __future__ import annotations

import re
import sqlite3
from dataclasses import dataclass, field, replace
from pathlib import Path
from typing import Any, Callable

from fastapi import APIRouter

MODULE_ID_RE = re.compile(r"[a-z]{2,16}")
TASK_ACTION_RE = re.compile(r"[a-z][a-z0-9_]{0,31}")
PURGE_KIND_RE = re.compile(r"[a-z][a-z0-9_]{1,31}")
# Purge kinds the hub itself owns (visibility.PURGE_KINDS plus the core task queue). A module may not reuse them.
CORE_PURGE_KIND_NAMES = frozenset({"thumb", "preview", "original", "cache_entries", "photos_asset_id", "tasks"})


@dataclass(frozen=True)
class PurgeHook:
    """How the hub removes a module's per-asset data when an asset is tombstoned (docs/MODULES.md §6).

    - `purge_rows(c, ids)`: delete (or null) every row that references any of `ids`. It runs on the hub's own
      connection, inside the same transaction as the tombstone insert (`Visibility._tombstone`) or the defensive purge,
      under a SAVEPOINT: if it raises, its partial changes are rolled back, the tombstone still commits, and the purge
      queue retries. `ids` holds at most 500 ids per call. It must not commit, and must not touch other modules' tables.
    - `rows_present(c, asset_id)`: True while any of its rows still references `asset_id` (checked before the purge
      queue may forget the id).
    - `stale_ids(c)`: tombstoned ids that still have rows: one indexed JOIN against hidden_tombstones. Required, because
      the defensive purge runs on every sweep chunk and delta; a per-tombstone `rows_present` loop would cost one
      query per tombstone each time. Its result is intersected with the tombstone set, so it can never purge a visible
      asset's rows.
    - `artifact_paths(asset_id)`: files on disk derived from `asset_id`; the purge queue unlinks them and verifies
      with lstat. Optional.
    - `columns`: the (table, column) pairs it covers, for the coverage invariant test. Naming rule (enforced at
      register): the table is `<module_id>_<name>` and the column is `asset_id` or `<name>_asset_id`.

    Budget: `purge_rows` for 500 ids must finish in well under 100 ms and do only indexed deletes/updates on the
    module's own tables. It must never COMMIT, ROLLBACK, BEGIN or touch savepoints (the hub detects and survives it,
    but quarantines the hook and audits `purge_hook_error`). A slower call is audited (`reason: slow`).
    """
    kind: str
    columns: tuple[tuple[str, str], ...]
    purge_rows: Callable[[sqlite3.Connection, list[str]], None]
    rows_present: Callable[[sqlite3.Connection, str], bool]
    stale_ids: Callable[[sqlite3.Connection], list[str]]
    artifact_paths: Callable[[str], list[Path]] | None = None


ASSET_COLUMN_RE = re.compile(r"(?:[a-z][a-z0-9_]*_)?asset_id")


@dataclass(frozen=True)
class HubContext:
    """What a module's `build` receives. `module_id` is filled in per module by `mount`."""
    db: Any
    vis: Any
    st: Any
    settings: Any
    audit: Callable[..., None]
    err: Callable[..., Exception]
    device_dep: Callable
    visual_device_dep: Callable
    connector_dep: Callable
    get_asset: Callable[[str], sqlite3.Row]
    connector_online: Callable[[], bool]
    not_tombstoned: Callable[[str], str]
    tasks: Any
    module_id: str = ""


@dataclass
class HubModule:
    id: str
    device_router: APIRouter | None = None
    connector_router: APIRouter | None = None
    schema_version: int = 0
    migrate: Callable[[sqlite3.Connection, int], None] | None = None
    build: Callable[[HubContext], tuple[APIRouter | None, APIRouter | None]] | None = None
    visual: bool = True
    task_actions: frozenset[str] = field(default_factory=frozenset)
    purge: tuple[PurgeHook, ...] = ()
    # Task content files are deleted when a task finishes, unless the module needs them afterwards (then they live
    # until the finished task is reaped after CB_TASK_RETENTION_DAYS).
    keep_task_content: bool = False
    # (db, settings) -> True when the hub itself holds servable data for this module (a synced cache), so
    # `/api/v1/status` reports it available with source "cache" while the connector is offline. None = no hub data.
    has_cache: Callable[[Any, Any], bool] | None = None
    # settings -> False when the module is switched off on the hub (then `/api/v1/status` reports it unavailable with
    # reason "module_disabled", whatever the connector says). None = always on when registered.
    is_enabled: Callable[[Any], bool] | None = None


# ---- write-back (docs/api-reference.md section 7a / 8): hard-off in this release ---------------------------------------------------
# A compile-time constant, deliberately not a setting: no environment variable, kv value or route can change it.
WRITE_BACK_AVAILABLE = False
# Every action of the write-back drafts (library: favourite / album; edits: apply / revert / save a copy on the Mac),
# plus any action of a module that only exists to write ("writeback").
WRITE_ACTION_NAMES = frozenset({"set_favorite", "add_to_album", "create_album", "remove_from_album", "apply",
                                "revert", "save_copy", "delete", "hide", "unhide", "set_hidden", "edit_date",
                                "edit_location"})


def is_write_action(module_id: str, action: str) -> bool:
    """True for an action that would change Apple Photos. Conservative: any of the known write verbs, any action that
    starts with a mutating prefix, and anything of a `writeback` module."""
    if module_id == "writeback" or action in WRITE_ACTION_NAMES:
        return True
    return action.startswith(("set_", "add_", "remove_", "delete", "write", "apply", "revert", "hide", "unhide"))


class ModuleRegistry:
    def __init__(self) -> None:
        self._mods: dict[str, HubModule] = {}

    def register(self, module: HubModule) -> HubModule:
        if not MODULE_ID_RE.fullmatch(module.id):
            raise ValueError("module id must match [a-z]{2,16}")
        if module.id == "photos" or module.id in self._mods:
            raise ValueError(f"module id already taken: {module.id}")
        if module.build is not None and (module.device_router is not None or module.connector_router is not None):
            raise ValueError("a module uses either build() or static routers, not both")
        module.task_actions = frozenset(module.task_actions)
        for a in module.task_actions:
            if not isinstance(a, str) or not TASK_ACTION_RE.fullmatch(a):
                raise ValueError("task actions must match [a-z][a-z0-9_]{0,31}")
        # Write-back ships disabled in this release with no switch: a module that declares
        # an Apple Photos write action cannot be registered at all, so no route or task can ever request one.
        if not WRITE_BACK_AVAILABLE:
            writes = sorted(a for a in module.task_actions if is_write_action(module.id, a))
            if writes:
                raise ValueError(f"write-back is disabled in this release: {module.id} may not declare {writes}")
        taken = set(CORE_PURGE_KIND_NAMES) | {h.kind for m in self._mods.values() for h in m.purge}
        for h in module.purge:
            if not isinstance(h, PurgeHook):
                raise ValueError("purge hooks must be PurgeHook instances")
            if not PURGE_KIND_RE.fullmatch(h.kind) or h.kind in taken:
                raise ValueError(f"invalid or duplicate purge kind: {h.kind}")
            if not h.columns:
                raise ValueError("a purge hook must declare the (table, column) pairs it covers")
            if not callable(h.purge_rows) or not callable(h.rows_present) or not callable(h.stale_ids):
                raise ValueError("purge_rows, rows_present and stale_ids are required")
            for table, col in h.columns:
                if not (isinstance(table, str) and table.startswith(module.id + "_")
                        and isinstance(col, str) and ASSET_COLUMN_RE.fullmatch(col)):
                    raise ValueError("hook columns must be <module_id>_<table>.asset_id or .<name>_asset_id")
            taken.add(h.kind)
        self._mods[module.id] = module
        return module

    def get(self, module_id: str) -> HubModule | None:
        return self._mods.get(module_id)

    def ids(self) -> list[str]:
        return sorted(self._mods)

    def __iter__(self):
        return iter(self._mods[k] for k in sorted(self._mods))

    def purge_hooks(self) -> list[PurgeHook]:
        return [h for m in self for h in m.purge]

    def task_kinds(self, module_ids=None) -> list[str]:
        """Every valid `<module>.<action>` (optionally only for the given modules), sorted."""
        return sorted(f"{m.id}.{a}" for m in self if module_ids is None or m.id in module_ids
                      for a in m.task_actions)

    def split_task_kind(self, kind: str) -> tuple[str, str] | None:
        """(module, action) when `kind` is a registered `<module>.<action>`, else None."""
        if not isinstance(kind, str) or kind.count(".") != 1:
            return None
        mod, action = kind.split(".")
        m = self._mods.get(mod)
        if m is None or action not in m.task_actions:
            return None
        return mod, action


# The hub's built-in registry (empty for now). Module files call REGISTRY.register(...) at import time.
REGISTRY = ModuleRegistry()


def run_migrations(db, registry: ModuleRegistry) -> list[tuple[str, int, int]]:
    """Apply each module's pending schema migration. Returns (module_id, from_version, to_version) applied."""
    applied = []
    for m in registry:
        if m.migrate is None or m.schema_version <= 0:
            continue
        key = f"module_schema:{m.id}"
        current = int(db.kv_get(key, 0) or 0)
        if current >= m.schema_version:
            continue
        with db.tx() as c:
            before = {r[0] for r in c.execute("SELECT name FROM sqlite_master WHERE type='table'")}
            m.migrate(c, current)
            new = {r[0] for r in c.execute("SELECT name FROM sqlite_master WHERE type='table'")} - before
            bad = sorted(t for t in new if not t.startswith(m.id + "_"))
            if bad:  # rolls the migration back; the hub refuses to start with a module that breaks the rule
                raise ValueError(f"module {m.id} may only create tables named {m.id}_*")
            c.execute("INSERT INTO kv(key,value) VALUES(?,?) ON CONFLICT(key) DO UPDATE SET value=excluded.value",
                      (key, str(m.schema_version)))
        applied.append((m.id, current, m.schema_version))
    return applied


def mount(app, registry: ModuleRegistry, ctx: HubContext, not_found) -> None:
    """Build and mount registered module routers, then role-scoped catch-alls so unknown modules/paths return 404 only
    after authentication and role checks (a connector token on /api/v1/m/... gets 403, never a 404 probe).

    A `visual` module's device router sits behind `ctx.visual_device_dep` (auth, device role, then 423 while
    visibility is expired); otherwise behind `ctx.device_dep`."""
    from fastapi import Depends

    for m in registry:
        if m.build is not None:
            device_router, connector_router = m.build(replace(ctx, module_id=m.id))
        else:
            device_router, connector_router = m.device_router, m.connector_router
        if device_router is not None:
            dep = ctx.visual_device_dep if m.visual else ctx.device_dep
            app.include_router(device_router, prefix=f"/api/v1/m/{m.id}", dependencies=[Depends(dep)])
        if connector_router is not None:
            app.include_router(connector_router, prefix=f"/api/v1/connector/m/{m.id}",
                               dependencies=[Depends(ctx.connector_dep)])
    methods = ["GET", "POST", "PUT", "PATCH", "DELETE"]

    async def _unknown():
        raise not_found()

    app.add_api_route("/api/v1/m/{module}", _unknown, methods=methods, dependencies=[Depends(ctx.device_dep)],
                      include_in_schema=False)
    app.add_api_route("/api/v1/m/{module}/{rest:path}", _unknown, methods=methods,
                      dependencies=[Depends(ctx.device_dep)], include_in_schema=False)
    app.add_api_route("/api/v1/connector/m/{module}", _unknown, methods=methods,
                      dependencies=[Depends(ctx.connector_dep)], include_in_schema=False)
    app.add_api_route("/api/v1/connector/m/{module}/{rest:path}", _unknown, methods=methods,
                      dependencies=[Depends(ctx.connector_dep)], include_in_schema=False)


# Built-in read-only Apple modules (docs/modules/APPLE_MODULES.md): calendar, contacts, reminders. Registered always,
# OFF until the owner lists them in CB_MODULES_ENABLED.
# The `ai` module (docs/AI.md) is registered by create_app only when Settings.ai_enabled (CB_AI_ENABLED=true).
from .apple import register_apple_modules  # noqa: E402

register_apple_modules(REGISTRY)
