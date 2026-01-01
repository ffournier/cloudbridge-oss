# SPDX-FileCopyrightText: 2026 CloudBridge contributors
# SPDX-License-Identifier: AGPL-3.0-only

"""Calendar module (read-only): EventKit events and calendars, cached on the hub (docs/modules/APPLE_MODULES.md §5.1).

Window: the connector syncs −90 … +365 days. Recurring events arrive as occurrences. Times are UTC; for all-day events
only the date part is meaningful (floating date)."""

from __future__ import annotations

import sqlite3
from datetime import timedelta
from typing import Literal

from fastapi import APIRouter, Query
from pydantic import Field, field_validator

from ..db import parse_rfc3339
from .apple import AppleModuleSpec, Collection, In, SyncChunk, color_ok, norm_ts, require_opaque

MAX_RANGE_DAYS = 400
DEFAULT_LIMIT, MAX_LIMIT = 2000, 5000


class CalendarIn(In):
    id: str = Field(pattern=r"^[0-9a-f]{32}$")
    title: str = Field(max_length=512)
    color: str | None = None
    source: str | None = Field(default=None, max_length=128)
    type: Literal["local", "caldav", "exchange", "subscription", "birthday", "other"] = "other"
    writable: bool = False

    _c = field_validator("color", mode="before")(lambda cls, v: color_ok(v))


class EventIn(In):
    id: str = Field(pattern=r"^[0-9a-f]{32}$")
    calendar_id: str = Field(pattern=r"^[0-9a-f]{32}$")
    title: str = Field(max_length=512)
    location: str | None = Field(default=None, max_length=512)
    notes: str | None = Field(default=None, max_length=4000)
    url: str | None = Field(default=None, max_length=2048)
    start_at: str
    end_at: str
    all_day: bool = False
    timezone: str | None = Field(default=None, max_length=64)
    recurring: bool = False
    status: Literal["none", "confirmed", "tentative", "canceled"] = "none"
    availability: Literal["not_supported", "busy", "free", "tentative", "unavailable"] = "not_supported"
    organizer: str | None = Field(default=None, max_length=256)
    attendee_count: int = Field(default=0, ge=0, le=100_000)

    _t = field_validator("start_at", "end_at", mode="before")(lambda cls, v: norm_ts(v))

    @field_validator("end_at")
    @classmethod
    def _end_after_start(cls, v, info):
        start = info.data.get("start_at")
        if start is not None and v < start:
            raise ValueError("end_at before start_at")
        return v


class CalendarChunk(SyncChunk):
    window_start: str | None = None
    window_end: str | None = None
    calendars: list[CalendarIn] = Field(default_factory=list)
    events: list[EventIn] = Field(default_factory=list)

    _w = field_validator("window_start", "window_end", mode="before")(lambda cls, v: norm_ts(v))


SCHEMA = (
    "CREATE TABLE IF NOT EXISTS calendar_calendars (id TEXT PRIMARY KEY, title TEXT NOT NULL, color TEXT, source TEXT, "
    "type TEXT NOT NULL, writable INTEGER NOT NULL DEFAULT 0, sync_id TEXT NOT NULL, updated_at TEXT NOT NULL)",
    "CREATE TABLE IF NOT EXISTS calendar_events (id TEXT PRIMARY KEY, calendar_id TEXT NOT NULL, title TEXT NOT NULL, "
    "location TEXT, notes TEXT, url TEXT, start_at TEXT NOT NULL, end_at TEXT NOT NULL, all_day INTEGER NOT NULL, "
    "timezone TEXT, recurring INTEGER NOT NULL DEFAULT 0, status TEXT NOT NULL, availability TEXT NOT NULL, "
    "organizer TEXT, attendee_count INTEGER NOT NULL DEFAULT 0, sync_id TEXT NOT NULL, updated_at TEXT NOT NULL)",
    "CREATE INDEX IF NOT EXISTS calendar_events_start ON calendar_events(start_at)",
    "CREATE INDEX IF NOT EXISTS calendar_events_cal ON calendar_events(calendar_id, start_at)",
)


def _cal_row(c: CalendarIn) -> dict:
    return {"id": c.id, "title": c.title, "color": c.color, "source": c.source, "type": c.type,
            "writable": int(c.writable)}


def _event_row(e: EventIn) -> dict:
    return {"id": e.id, "calendar_id": e.calendar_id, "title": e.title, "location": e.location, "notes": e.notes,
            "url": e.url, "start_at": e.start_at, "end_at": e.end_at, "all_day": int(e.all_day),
            "timezone": e.timezone, "recurring": int(e.recurring), "status": e.status,
            "availability": e.availability, "organizer": e.organizer, "attendee_count": e.attendee_count}


EVENT_COLS = ("id, calendar_id, title, location, notes, url, start_at, end_at, all_day, timezone, recurring, status, "
              "availability, organizer, attendee_count")


def event_out(r: sqlite3.Row) -> dict:
    return {"id": r["id"], "calendar_id": r["calendar_id"], "title": r["title"], "location": r["location"],
            "notes": r["notes"], "url": r["url"], "start_at": r["start_at"], "end_at": r["end_at"],
            "all_day": bool(r["all_day"]), "timezone": r["timezone"], "recurring": bool(r["recurring"]),
            "status": r["status"], "availability": r["availability"], "organizer": r["organizer"],
            "attendee_count": r["attendee_count"]}


def _counts(c: sqlite3.Connection) -> dict:
    return {"calendars": c.execute("SELECT COUNT(*) FROM calendar_calendars").fetchone()[0],
            "events": c.execute("SELECT COUNT(*) FROM calendar_events").fetchone()[0]}


def _routes(dev: APIRouter, ctx, guard) -> None:
    db, err = ctx.db, ctx.err

    @dev.get("/calendars")
    async def calendars():
        guard()
        rows = db.all("SELECT c.*, (SELECT COUNT(*) FROM calendar_events e WHERE e.calendar_id=c.id) AS n "
                      "FROM calendar_calendars c ORDER BY COALESCE(c.source,'') COLLATE NOCASE, c.title COLLATE NOCASE, c.id")
        return {"calendars": [{"id": r["id"], "title": r["title"], "color": r["color"], "source": r["source"],
                               "type": r["type"], "writable": bool(r["writable"]), "event_count": r["n"]}
                              for r in rows]}

    @dev.get("/events")
    async def events(frm: str | None = Query(default=None, alias="from", max_length=40),
                     to: str | None = Query(default=None, max_length=40), calendar_id: str | None = None,
                     limit: int = DEFAULT_LIMIT):
        guard()
        if not frm or not to:
            raise err(400, "invalid", "from and to are required")
        try:
            f, t = norm_ts(frm), norm_ts(to)
        except ValueError:
            raise err(400, "invalid", "from/to must be RFC 3339")
        span = parse_rfc3339(t) - parse_rfc3339(f)
        if span <= timedelta(0) or span > timedelta(days=MAX_RANGE_DAYS):
            raise err(400, "invalid", f"to must be after from, at most {MAX_RANGE_DAYS} days")
        if not 1 <= limit <= MAX_LIMIT:
            raise err(400, "invalid", f"limit must be 1..{MAX_LIMIT}")
        sql = (f"SELECT {EVENT_COLS} FROM calendar_events WHERE start_at < ? "
               "AND (end_at > ? OR (end_at = start_at AND start_at >= ?))")
        params: list = [t, f, f]
        if calendar_id is not None:
            sql += " AND calendar_id = ?"
            params.append(require_opaque(calendar_id, err, "calendar_id"))
        sql += " ORDER BY start_at, id LIMIT ?"
        params.append(limit + 1)
        rows = db.all(sql, params)
        return {"events": [event_out(r) for r in rows[:limit]], "truncated": len(rows) > limit}

    @dev.get("/events/{event_id}")
    async def event(event_id: str):
        guard()
        require_opaque(event_id, err, "event id")
        r = db.one(f"SELECT {EVENT_COLS} FROM calendar_events WHERE id=?", (event_id,))
        if r is None:
            raise err(404, "not_found", "event not found")
        return event_out(r)


SPEC = AppleModuleSpec(
    id="calendar",
    chunk_model=CalendarChunk,
    collections=(Collection("calendars", "calendar_calendars", _cal_row), Collection("events", "calendar_events", _event_row)),
    schema=SCHEMA,
    counts=_counts,
    device_routes=_routes,
    window=True,
)
