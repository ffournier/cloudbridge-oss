# SPDX-FileCopyrightText: 2026 CloudBridge contributors
# SPDX-License-Identifier: AGPL-3.0-only

"""A synthetic module used by the platform-hook tests: one asset-referencing table with tombstone triggers and a purge
hook, a per-asset artifact file, a visual device router, a connector router and two task actions."""

from __future__ import annotations

from pathlib import Path

from fastapi import APIRouter, Request

from cloudbridge_hub.modules import HubModule, ModuleRegistry, PurgeHook


def demo_registry(state: dict, *, visual: bool = True, with_hook: bool = True, with_trigger: bool = True,
                  module_id: str = "demo", keep_task_content: bool = False) -> ModuleRegistry:
    """`state` must hold "dir" (Path for artifact files). The hook appends observations to state["calls"], raises
    while state["fail"] is true, and misbehaves per state["misbehave"]: "rollback", "commit", "release",
    "systemexit" or "rollback_begin"."""
    state.setdefault("calls", [])
    state.setdefault("fail", False)
    state.setdefault("misbehave", None)
    table = f"{module_id}_items"

    def migrate(c, from_version):
        c.execute(f"CREATE TABLE IF NOT EXISTS {table} (asset_id TEXT PRIMARY KEY, note TEXT)")
        if with_trigger:
            for op in ("INSERT", "UPDATE"):
                c.execute(f"CREATE TRIGGER IF NOT EXISTS tomb_block_{table}_{op[:3].lower()} BEFORE {op} ON {table} "
                          "WHEN EXISTS (SELECT 1 FROM hidden_tombstones WHERE id = NEW.asset_id) "
                          "BEGIN SELECT RAISE(IGNORE); END")

    def purge_rows(c, ids):
        seen = [c.execute("SELECT 1 FROM hidden_tombstones WHERE id=?", (i,)).fetchone() is not None for i in ids]
        state["calls"].append({"conn": c, "in_tx": c.in_transaction, "tombstoned": seen, "n": len(ids)})
        c.execute(f"DELETE FROM {table} WHERE asset_id IN ({','.join('?' * len(ids))})", ids)
        bad = state["misbehave"]
        if bad == "rollback":
            c.execute("ROLLBACK")
        elif bad == "rollback_begin":
            c.execute("ROLLBACK")
            c.execute("BEGIN")
        elif bad == "commit":
            c.execute("COMMIT")
        elif bad == "release":
            c.execute("RELEASE cb_purge_hook")
        elif bad == "systemexit":
            raise SystemExit(3)
        if state["fail"]:
            raise RuntimeError("synthetic hook failure")

    def rows_present(c, aid):
        return c.execute(f"SELECT 1 FROM {table} WHERE asset_id=?", (aid,)).fetchone() is not None

    def stale_ids(c):
        return [r[0] for r in c.execute(f"SELECT DISTINCT d.asset_id FROM {table} d "
                                        "JOIN hidden_tombstones t ON t.id=d.asset_id")]

    def artifact_paths(aid):
        return [Path(state["dir"]) / f"{aid}.bin"]

    def build(ctx):
        state["ctx"] = ctx
        dev, conn = APIRouter(), APIRouter()

        @dev.get("/items")
        async def items():
            rows = ctx.db.all(f"SELECT d.asset_id FROM {table} d WHERE {ctx.not_tombstoned('d.asset_id')} "
                              "ORDER BY d.asset_id")
            return {"ids": [r[0] for r in rows]}

        @dev.post("/tasks/{action}/{asset_id}")
        async def make_task(action: str, asset_id: str, request: Request, key: str):
            ctx.get_asset(asset_id)
            out, created = ctx.tasks.create(ctx.module_id, action, {"value": True}, [asset_id], key,
                                            request.state.client_id)
            return {**out, "created": created}

        @conn.put("/items/{asset_id}")
        async def put_item(asset_id: str):
            ctx.get_asset(asset_id)
            ctx.db.run(f"INSERT OR REPLACE INTO {table}(asset_id, note) VALUES(?, 'n')", (asset_id,))
            Path(state["dir"]).mkdir(parents=True, exist_ok=True)
            (Path(state["dir"]) / f"{asset_id}.bin").write_bytes(b"synthetic-artifact")
            return {"ok": True}

        return dev, conn

    hooks = (PurgeHook(kind=module_id, columns=((table, "asset_id"),), purge_rows=purge_rows,
                       rows_present=rows_present, stale_ids=stale_ids, artifact_paths=artifact_paths),) \
        if with_hook else ()
    reg = ModuleRegistry()
    reg.register(HubModule(id=module_id, build=build, visual=visual, task_actions=frozenset({"favorite", "album_add"}),
                           purge=hooks, schema_version=1, migrate=migrate, keep_task_content=keep_task_content))
    return reg
