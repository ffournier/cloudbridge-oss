# SPDX-FileCopyrightText: 2026 CloudBridge contributors
# SPDX-License-Identifier: AGPL-3.0-only

"""Reminders module (read-only): EventKit reminder lists and reminders, cached on the hub
(docs/modules/APPLE_MODULES.md §5.2). Scope: every incomplete reminder plus those completed in the last 30 days."""

from __future__ import annotations

import sqlite3
from typing import Literal

from fastapi import APIRouter
from pydantic import Field, field_validator

from .apple import AppleModuleSpec, Collection, In, SyncChunk, b64_cursor, color_ok, norm_ts, read_cursor, require_opaque

DEFAULT_LIMIT, MAX_LIMIT = 200, 500


class ListIn(In):
    id: str = Field(pattern=r"^[0-9a-f]{32}$")
    title: str = Field(max_length=512)
    color: str | None = None
    source: str | None = Field(default=None, max_length=128)

    _c = field_validator("color", mode="before")(lambda cls, v: color_ok(v))


class ReminderIn(In):
    id: str = Field(pattern=r"^[0-9a-f]{32}$")
    list_id: str = Field(pattern=r"^[0-9a-f]{32}$")
    title: str = Field(max_length=1024)
    notes: str | None = Field(default=None, max_length=4000)
    url: str | None = Field(default=None, max_length=2048)
    due_at: str | None = None
    due_all_day: bool = False
    start_at: str | None = None
    priority: int = Field(default=0, ge=0, le=9)
    completed: bool = False
    completed_at: str | None = None
    created_at: str | None = None
    modified_at: str | None = None
    recurring: bool = False

    _t = field_validator("due_at", "start_at", "completed_at", "created_at", "modified_at",
                         mode="before")(lambda cls, v: norm_ts(v))


class RemindersChunk(SyncChunk):
    lists: list[ListIn] = Field(default_factory=list)
    reminders: list[ReminderIn] = Field(default_factory=list)


SCHEMA = (
    "CREATE TABLE IF NOT EXISTS reminders_lists (id TEXT PRIMARY KEY, title TEXT NOT NULL, color TEXT, source TEXT, "
    "sync_id TEXT NOT NULL, updated_at TEXT NOT NULL)",
    "CREATE TABLE IF NOT EXISTS reminders_items (id TEXT PRIMARY KEY, list_id TEXT NOT NULL, title TEXT NOT NULL, "
    "notes TEXT, url TEXT, due_at TEXT, due_all_day INTEGER NOT NULL DEFAULT 0, start_at TEXT, "
    "priority INTEGER NOT NULL DEFAULT 0, completed INTEGER NOT NULL DEFAULT 0, completed_at TEXT, created_at TEXT, "
    "modified_at TEXT, recurring INTEGER NOT NULL DEFAULT 0, sync_id TEXT NOT NULL, updated_at TEXT NOT NULL)",
    "CREATE INDEX IF NOT EXISTS reminders_items_list ON reminders_items(list_id, completed, due_at)",
)

ITEM_COLS = ("id, list_id, title, notes, url, due_at, due_all_day, start_at, priority, completed, completed_at, "
             "created_at, modified_at, recurring")

# Open first (by due date, undated last, then title); completed after, most recently completed first.
ORDER = ("ORDER BY completed ASC, CASE WHEN completed=0 AND due_at IS NULL THEN 1 ELSE 0 END, "
         "CASE WHEN completed=0 THEN due_at END ASC, CASE WHEN completed=1 THEN completed_at END DESC, "
         "title COLLATE NOCASE, id")


def _list_row(x: ListIn) -> dict:
    return {"id": x.id, "title": x.title, "color": x.color, "source": x.source}


def _item_row(r: ReminderIn) -> dict:
    return {"id": r.id, "list_id": r.list_id, "title": r.title, "notes": r.notes, "url": r.url, "due_at": r.due_at,
            "due_all_day": int(r.due_all_day), "start_at": r.start_at, "priority": r.priority,
            "completed": int(r.completed), "completed_at": r.completed_at, "created_at": r.created_at,
            "modified_at": r.modified_at, "recurring": int(r.recurring)}


def item_out(r: sqlite3.Row) -> dict:
    return {"id": r["id"], "list_id": r["list_id"], "title": r["title"], "notes": r["notes"], "url": r["url"],
            "due_at": r["due_at"], "due_all_day": bool(r["due_all_day"]), "start_at": r["start_at"],
            "priority": r["priority"], "completed": bool(r["completed"]), "completed_at": r["completed_at"],
            "created_at": r["created_at"], "modified_at": r["modified_at"], "recurring": bool(r["recurring"])}


def _counts(c: sqlite3.Connection) -> dict:
    row = c.execute("SELECT COALESCE(SUM(completed=0),0), COALESCE(SUM(completed=1),0) FROM reminders_items").fetchone()
    return {"lists": c.execute("SELECT COUNT(*) FROM reminders_lists").fetchone()[0], "open": row[0],
            "completed": row[1]}


def _routes(dev: APIRouter, ctx, guard) -> None:
    db, err = ctx.db, ctx.err

    @dev.get("/lists")
    async def lists():
        guard()
        rows = db.all("SELECT l.*, COALESCE(SUM(i.completed=0),0) AS open_n, COALESCE(SUM(i.completed=1),0) AS done_n "
                      "FROM reminders_lists l LEFT JOIN reminders_items i ON i.list_id=l.id "
                      "GROUP BY l.id ORDER BY l.title COLLATE NOCASE, l.id")
        return {"lists": [{"id": r["id"], "title": r["title"], "color": r["color"], "source": r["source"],
                           "open_count": r["open_n"], "completed_count": r["done_n"]} for r in rows]}

    @dev.get("/items")
    async def items(list_id: str | None = None, status: Literal["open", "completed", "all"] = "open",
                    cursor: str | None = None, limit: int = DEFAULT_LIMIT):
        guard()
        if not 1 <= limit <= MAX_LIMIT:
            raise err(400, "invalid", f"limit must be 1..{MAX_LIMIT}")
        offset = read_cursor(cursor, err) or 0
        if not isinstance(offset, int) or offset < 0 or offset > 10_000_000:
            raise err(400, "invalid", "invalid cursor")
        where, params = [], []
        if list_id is not None:
            where.append("list_id = ?")
            params.append(require_opaque(list_id, err, "list_id"))
        if status != "all":
            where.append("completed = ?")
            params.append(1 if status == "completed" else 0)
        sql = f"SELECT {ITEM_COLS} FROM reminders_items"
        if where:
            sql += " WHERE " + " AND ".join(where)
        sql += f" {ORDER} LIMIT ? OFFSET ?"
        rows = db.all(sql, params + [limit + 1, offset])
        nxt = b64_cursor(offset + limit) if len(rows) > limit else None
        return {"items": [item_out(r) for r in rows[:limit]], "next_cursor": nxt}

    @dev.get("/items/{item_id}")
    async def item(item_id: str):
        guard()
        require_opaque(item_id, err, "reminder id")
        r = db.one(f"SELECT {ITEM_COLS} FROM reminders_items WHERE id=?", (item_id,))
        if r is None:
            raise err(404, "not_found", "reminder not found")
        return item_out(r)


SPEC = AppleModuleSpec(
    id="reminders",
    chunk_model=RemindersChunk,
    collections=(Collection("lists", "reminders_lists", _list_row),
                 Collection("reminders", "reminders_items", _item_row)),
    schema=SCHEMA,
    counts=_counts,
    device_routes=_routes,
)
