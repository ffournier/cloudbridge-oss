# SPDX-FileCopyrightText: 2026 CloudBridge contributors
# SPDX-License-Identifier: AGPL-3.0-only

"""Invariant meta-tests, by introspection of sqlite_master.

Every table column that holds an asset id (`asset_id`, `*_asset_id`, `cover_id`, and `assets.id`) must have
1. a tombstone trigger on that table that checks `NEW.<column>` against hidden_tombstones, and
2. a purge path: the core purge (visibility.CORE_PURGE_COLUMNS) or a registered PurgeHook that declares it.
Visibility bookkeeping (visibility.TOMBSTONE_BOOKKEEPING_COLUMNS) holds tombstoned ids by design and is exempt.

A new table (core or module) that forgets either fails here. The behavioural test then proves the declared paths
really remove a hidden asset's rows: one synthetic row per asset-referencing column, then a hide, then nothing left."""

from __future__ import annotations

import re
import secrets
import time

import pytest

from cloudbridge_hub.visibility import CORE_PURGE_COLUMNS, TOMBSTONE_BOOKKEEPING_COLUMNS
from conftest import Hub, asset_id, synth_assets
from demo_module import demo_registry


def asset_columns(conn) -> list[tuple[str, str]]:
    out = []
    for (table,) in conn.execute("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%' "
                                 "ORDER BY name").fetchall():
        for col in conn.execute(f"PRAGMA table_info({table})").fetchall():
            name = col[1]
            if name in ("asset_id", "cover_id") or name.endswith("_asset_id") or (table, name) == ("assets", "id"):
                out.append((table, name))
    return out


def _norm(sql: str) -> str:
    return re.sub(r"\s+", " ", sql or "").lower()


def coverage_violations(conn, hooks) -> list[str]:
    triggers: dict[str, list[str]] = {}
    for tbl, sql in conn.execute("SELECT tbl_name, sql FROM sqlite_master WHERE type='trigger'").fetchall():
        triggers.setdefault(tbl, []).append(_norm(sql))
    hooked = {pair for h in hooks for pair in h.columns}
    problems = []
    for table, col in asset_columns(conn):
        if (table, col) in TOMBSTONE_BOOKKEEPING_COLUMNS:
            continue
        guard = re.compile(rf"hidden_tombstones where id = new\.{col}\b")
        guarded = [t for t in triggers.get(table, []) if guard.search(t)]
        ins = any(re.search(rf"\binsert on {table}\b", t) for t in guarded)
        upd = any(re.search(rf"\bupdate (of [a-z_, ]+ )?on {table}\b", t) for t in guarded)
        if not guarded:
            problems.append(f"{table}.{col}: no tombstone trigger")
        elif not (ins and upd):
            problems.append(f"{table}.{col}: tombstone trigger must cover both INSERT and UPDATE")
        if (table, col) not in CORE_PURGE_COLUMNS and (table, col) not in hooked:
            problems.append(f"{table}.{col}: no purge path")
    return problems


@pytest.fixture
def mod_hub(tmp_path):
    state = {"dir": tmp_path / "data" / "demo"}
    h = Hub(tmp_path, modules=demo_registry(state))
    yield h
    h.client.close()
    h.db.close()


def test_every_asset_column_has_trigger_and_purge_path(mod_hub):
    with mod_hub.db.lock:
        cols = asset_columns(mod_hub.db.conn)
        problems = coverage_violations(mod_hub.db.conn, mod_hub.app.state.visibility.purge_hooks)
    assert problems == []
    # The introspection really sees the tables it must (a renamed column would silently drop out otherwise).
    assert {("assets", "id"), ("album_members", "asset_id"), ("albums", "cover_id"), ("jobs", "asset_id"),
            ("jobs", "photos_asset_id"), ("uploads", "photos_asset_id"), ("cache_entries", "asset_id"),
            ("task_assets", "asset_id"), ("demo_items", "asset_id"), ("revocations", "asset_id"),
            ("purge_queue", "asset_id")} == set(cols)


@pytest.mark.parametrize("missing", ["trigger", "hook"])
def test_module_table_that_forgets_is_caught(tmp_path, missing):
    state = {"dir": tmp_path / "data" / "demo"}
    h = Hub(tmp_path, modules=demo_registry(state, with_trigger=(missing != "trigger"),
                                            with_hook=(missing != "hook")))
    try:
        with h.db.lock:
            problems = coverage_violations(h.db.conn, h.app.state.visibility.purge_hooks)
        want = "demo_items.asset_id: no tombstone trigger" if missing == "trigger" else \
            "demo_items.asset_id: no purge path"
        assert problems == [want]
    finally:
        h.client.close()
        h.db.close()


def test_insert_only_trigger_is_caught(mod_hub):
    with mod_hub.db.lock:
        mod_hub.db.conn.execute("DROP TRIGGER tomb_block_task_assets_upd")
        problems = coverage_violations(mod_hub.db.conn, mod_hub.app.state.visibility.purge_hooks)
    assert problems == ["task_assets.asset_id: tombstone trigger must cover both INSERT and UPDATE"]


def test_core_table_that_forgets_is_caught(mod_hub):
    with mod_hub.db.lock:
        mod_hub.db.conn.execute("CREATE TABLE future_notes (asset_id TEXT, body TEXT)")
        problems = coverage_violations(mod_hub.db.conn, mod_hub.app.state.visibility.purge_hooks)
        mod_hub.db.conn.execute("DROP TABLE future_notes")
    assert problems == ["future_notes.asset_id: no tombstone trigger", "future_notes.asset_id: no purge path"]


# ---- behavioural: the declared paths really remove every row of a hidden asset -------------------------------------
_CHECK_RE = re.compile(r"(\w+)\s+\w+[^,]*?CHECK\s*\(\s*\1\s+IN\s*\(\s*'([^']*)'", re.I)


def _insert_referencing_row(conn, table: str, cols: list[str], target: str) -> None:
    sql = conn.execute("SELECT sql FROM sqlite_master WHERE type='table' AND name=?", (table,)).fetchone()[0]
    allowed = {m.group(1): m.group(2) for m in _CHECK_RE.finditer(sql)}
    names, values = [], []
    for _cid, name, typ, notnull, dflt, pk in conn.execute(f"PRAGMA table_info({table})").fetchall():
        if name in cols:
            v = target
        elif name in allowed:
            v = allowed[name]
        elif pk or (notnull and dflt is None):
            v = 0 if "INT" in (typ or "").upper() or "REAL" in (typ or "").upper() else secrets.token_hex(8)
        else:
            continue
        names.append(name)
        values.append(v)
    conn.execute(f"INSERT INTO {table}({','.join(names)}) VALUES({','.join('?' * len(values))})", values)


# Tables that hold tombstoned ids by design (visibility bookkeeping); never served to devices as assets.
TEXT_SCAN_EXEMPT = {"revocations", "purge_queue", "hidden_tombstones", "visibility_sweep_ids"}


def text_columns_containing(conn, target: str) -> dict:
    """Every TEXT-affinity (or untyped) column of every table, except the bookkeeping ones, whose value contains
    `target` anywhere (asset ids stored under another name, inside JSON, ...)."""
    hits = {}
    for (table,) in conn.execute("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%'"
                                 ).fetchall():
        if table in TEXT_SCAN_EXEMPT:
            continue
        for col in conn.execute(f"PRAGMA table_info({table})").fetchall():
            typ = (col[2] or "").upper()
            if typ and not any(k in typ for k in ("TEXT", "CHAR", "CLOB")):
                continue
            n = conn.execute(f"SELECT COUNT(*) FROM {table} WHERE instr({col[1]}, ?) > 0", (target,)).fetchone()[0]
            if n:
                hits[f"{table}.{col[1]}"] = n
    return hits


def _rows_referencing(conn, pairs, target) -> dict:
    return {f"{t}.{c}": n for t, c in pairs
            if (n := conn.execute(f"SELECT COUNT(*) FROM {t} WHERE {c}=?", (target,)).fetchone()[0])}


@pytest.mark.parametrize("path", ["delta", "defensive"])
def test_hidden_asset_leaves_no_row_in_any_asset_column(mod_hub, path):
    hub = mod_hub
    _, conn_h = hub.pair("connector")
    _, dev_h = hub.pair("device")
    hub.client.post("/api/v1/connector/index", headers=conn_h, json={"assets": synth_assets(2)})
    target = asset_id(1)
    # realistic module data too: a demo item and a task through the module's routes
    assert hub.client.put(f"/api/v1/connector/m/demo/items/{target}", headers=conn_h).status_code == 200
    assert hub.client.post(f"/api/v1/m/demo/tasks/favorite/{target}?key=key-000001", headers=dev_h).status_code == 200
    with hub.db.lock:
        pairs = [p for p in asset_columns(hub.db.conn) if p not in TOMBSTONE_BOOKKEEPING_COLUMNS]
        by_table: dict[str, list[str]] = {}
        for t, c in pairs:
            by_table.setdefault(t, []).append(c)
        for t, cs in by_table.items():
            # the asset row comes from the index above, the demo item and task links from the module routes
            if t != "assets" and not hub.db.conn.execute(f"SELECT COUNT(*) FROM {t} WHERE {cs[0]}=?",
                                                         (target,)).fetchone()[0]:
                _insert_referencing_row(hub.db.conn, t, cs, target)
        before = _rows_referencing(hub.db.conn, pairs, target)
    assert set(before) == {f"{t}.{c}" for t, c in pairs}   # every column really references the asset
    if path == "delta":
        r = hub.client.post("/api/v1/connector/visibility/delta", headers=conn_h,
                            json={"hidden_add": [target], "hidden_remove": [], "generation": int(time.time() * 1000)})
        assert r.status_code == 200
    else:  # a tombstone written by code that knows nothing about these tables, then the defensive passes
        hub.db.run("INSERT INTO hidden_tombstones(id,revoke_seq,created_at,generation) VALUES(?,?,?,?)",
                   (target, 999, "2026-11-27T00:00:00.000Z", 1))
        hub.app.state.visibility_housekeeping()
        hub.app.state.process_purge_queue()
    with hub.db.lock:
        assert _rows_referencing(hub.db.conn, pairs, target) == {}
        assert text_columns_containing(hub.db.conn, target) == {}   # no copy under any other name either
    assert hub.db.one("SELECT COUNT(*) FROM purge_queue")[0] == 0


def test_text_scan_catches_ids_stored_under_another_name(mod_hub):
    """A table that keeps asset ids in a column the naming rule does not see (here `ref`, inside JSON) escapes the
    static check, but the behavioural scan catches it after a hide."""
    hub = mod_hub
    _, conn_h = hub.pair("connector")
    hub.client.post("/api/v1/connector/index", headers=conn_h, json={"assets": synth_assets(1)})
    target = asset_id(0)
    with hub.db.lock:
        hub.db.conn.execute("CREATE TABLE demo_refs (ref TEXT)")
        hub.db.conn.execute("INSERT INTO demo_refs(ref) VALUES(?)", (f'{{"asset":"{target}"}}',))
    r = hub.client.post("/api/v1/connector/visibility/delta", headers=conn_h,
                        json={"hidden_add": [target], "hidden_remove": [], "generation": int(time.time() * 1000)})
    assert r.status_code == 200
    with hub.db.lock:
        assert text_columns_containing(hub.db.conn, target) == {"demo_refs.ref": 1}
