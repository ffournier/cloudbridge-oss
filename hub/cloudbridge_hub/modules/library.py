# SPDX-FileCopyrightText: 2026 CloudBridge contributors
# SPDX-License-Identifier: AGPL-3.0-only

"""Apple Photos viewer parity, hub side (docs/api-reference.md sections 3a and 9). Split out of app.py.

- Photo-domain constants and the asset summary shape, shared with app.py's photo routes.
- The `library` module: it owns no tables and no routers under /api/v1/m. It registers two connector task actions,
  `fetch_live` (Live Photo paired video) and `fetch_variant` (the non-default version of a preview or original), whose
  content files are the hub's cache for those bytes (`keep_task_content`). Tasks are the schema v5 queue, so tombstones
  delete them (trigger `tomb_purge_tasks` plus the core `tasks` purge hook) and the purge queue removes their orphaned
  content files; nothing new needs a purge hook.
- `LibraryMedia`: serves those cached bytes, or queues the task (202), or explains why it cannot (503).
- `build_router`: the device routes `/api/v1/assets/{id}/live` and `/api/v1/search` (behind the visibility gate).

Nothing here logs a filename, EXIF value, coordinate, place name or search term.
"""

from __future__ import annotations

import asyncio
import json
import re
import sqlite3
from dataclasses import dataclass
from datetime import datetime, timezone
from typing import Any, Callable, Literal
from urllib.parse import quote

from fastapi import APIRouter, Depends, Query, Request
from fastapi.responses import JSONResponse, Response

from .. import places as placesmod
from ..db import iso_seconds, parse_rfc3339, utcnow
from ..security import media_mime, new_id
from ..tasks import TaskError
from ..visibility import not_tombstoned
from . import HubModule, ModuleRegistry

MODULE_ID = "library"
ACTION_LIVE = "fetch_live"
ACTION_VARIANT = "fetch_variant"

# Bits of assets.subtype_mask (an INTEGER, so new bits need no schema change). The first seven predate the viewer extensions.
SUBTYPE_BITS = {"live": 1, "screenshot": 2, "hdr": 4, "panorama": 8, "raw": 16, "selfie": 32, "portrait": 64,
                "slomo": 128, "timelapse": 256, "cinematic": 512, "screen_recording": 1024, "animated": 2048,
                "spatial": 4096, "long_exposure": 8192}
# GET /api/v1/assets?filter=<name> values that are a subtype bit.
FILTER_BITS = {"screenshots": 2, "selfies": 32, "raw": 16, "live": 1, "panoramas": 8, "portrait": 64, "hdr": 4,
               "slomo": 128, "timelapse": 256, "cinematic": 512, "screen_recordings": 1024, "animated": 2048,
               "spatial": 4096, "long_exposures": 8192}
SUMMARY_COLS = ("a.id,a.created_at,a.media_type,a.subtypes,a.width,a.height,a.duration_s,a.favorite,a.has_thumb,"
                "a.original_cached")
# Documented PHAssetCollectionSubtype smart albums the connector may send (docs/api-reference.md section 3a). Hidden, Recently
# Deleted and the whole-library album are never sent and are not accepted.
SMART_TYPES = frozenset({"favorites", "recently_added", "videos", "selfies", "live_photos", "portrait", "panoramas",
                         "timelapses", "slomo", "bursts", "screenshots", "screen_recordings", "animated",
                         "long_exposures", "raw", "cinematic", "spatial", "unable_to_upload", "generic"})
TOKEN_RE = re.compile(r"[A-Za-z0-9_.:-]{1,128}")

# Task payloads (canonical JSON, as tasks._json stores them: sorted keys, no spaces).
VARIANT_PREVIEW_ORIGINAL = "preview_original"
VARIANT_ORIGINAL_CURRENT = "original_current"


def payload_text(payload: dict) -> str:
    return json.dumps(payload, separators=(",", ":"), allow_nan=False, sort_keys=True)


def summary(r: sqlite3.Row) -> dict:
    return {
        "id": r["id"], "created_at": r["created_at"], "media_type": r["media_type"],
        "subtypes": json.loads(r["subtypes"]), "width": r["width"], "height": r["height"],
        "duration_s": r["duration_s"], "favorite": bool(r["favorite"]), "has_thumb": bool(r["has_thumb"]),
        "original_cached": bool(r["original_cached"]),
    }


def _opt_bool(v: Any) -> bool | None:
    return None if v is None else bool(v)


def album_kind(stored: str) -> tuple[str, str | None]:
    """albums.kind holds 'smart:<type>' for a typed smart album (albums.kind has no CHECK, so no schema change);
    devices see kind 'smart' plus smart_type."""
    if stored.startswith("smart:"):
        t = stored[6:]
        return "smart", (t if t in SMART_TYPES else None)
    return stored, None


def detail_extra(r: sqlite3.Row, gazetteer: placesmod.Gazetteer | None) -> dict:
    """Fields docs/api-reference.md section 3a adds to GET /api/v1/assets/{id}."""
    lat, lon = r["lat"], r["lon"]
    return {
        "modified_at": r["modified_at"], "has_adjustments": _opt_bool(r["has_adjustments"]),
        "has_live_video": _opt_bool(r["has_live_video"]), "burst_id": r["burst_id"],
        "represents_burst": _opt_bool(r["represents_burst"]), "playback_style": r["playback_style"],
        "source_type": r["source_type"],
        "place": gazetteer.describe(lat, lon) if gazetteer is not None and lat is not None and lon is not None else None,
    }


def is_live(r: sqlite3.Row) -> bool:
    if r["has_live_video"] is not None:
        return bool(r["has_live_video"])
    return bool((r["subtype_mask"] or 0) & SUBTYPE_BITS["live"])


def safe_filename(name: str | None) -> str | None:
    if not name or not isinstance(name, str):
        return None
    name = name.replace("\\", "/").rsplit("/", 1)[-1]
    name = "".join(ch for ch in name if ch.isprintable() and ch not in '"\r\n')
    name = name.strip().lstrip(".")
    return name[:255] or None


def make_module() -> HubModule:
    return HubModule(id=MODULE_ID, task_actions=frozenset({ACTION_LIVE, ACTION_VARIANT}), keep_task_content=True,
                     visual=True)


def ensure_registered(registry: ModuleRegistry) -> None:
    """The library module is part of the hub itself: present in every registry the hub runs with."""
    if registry.get(MODULE_ID) is None:
        registry.register(make_module())


# ---------------------------------------------------------------------------------------------------------------
# Cached connector media (Live Photo videos, non-default versions)
# ---------------------------------------------------------------------------------------------------------------
TOUCH_INTERVAL_S = 60
CACHE_SHARE_OF_TASK_QUOTA = 0.8


class LibraryMedia:
    def __init__(self, db, tq, settings, err: Callable[..., Exception], connector_online: Callable[[], bool],
                 file_response: Callable[..., Response]):
        self.db, self.tq, self.s, self.err = db, tq, settings, err
        self.connector_online, self.file_response = connector_online, file_response

    @property
    def cache_limit(self) -> int:
        return int(self.s.task_content_quota_bytes * CACHE_SHARE_OF_TASK_QUOTA)

    def _find(self, kind: str, ptext: str, asset_id: str, states: tuple[str, ...]) -> sqlite3.Row | None:
        q = ",".join("?" * len(states))
        return self.db.one(
            "SELECT t.* FROM tasks t JOIN task_assets ta ON ta.task_id=t.id "
            f"WHERE ta.asset_id=? AND t.kind=? AND t.payload=? AND t.state IN ({q}) "
            "AND NOT EXISTS (SELECT 1 FROM task_assets x JOIN hidden_tombstones h ON h.id=x.asset_id "
            "WHERE x.task_id=t.id) ORDER BY t.updated_at DESC LIMIT 1", (asset_id, kind, ptext, *states))

    def evict(self, target: int | None = None) -> int:
        """Drop the least recently used finished library tasks (and their content) until the library's cached bytes
        are at most `target` (default: the library's share of CB_TASK_CONTENT_QUOTA_BYTES). Returns tasks dropped."""
        target = self.cache_limit if target is None else target
        total = int(self.db.one("SELECT COALESCE(SUM(content_size),0) AS n FROM tasks WHERE module=? "
                                "AND content_size IS NOT NULL", (MODULE_ID,))["n"])
        dropped = 0
        if total <= target:
            return 0
        for r in self.db.all("SELECT id, content_size FROM tasks WHERE module=? AND state IN ('done','failed') "
                             "AND content_size IS NOT NULL ORDER BY updated_at ASC", (MODULE_ID,)):
            if total <= target:
                break
            self.tq.drop(r["id"])
            total -= r["content_size"] or 0
            dropped += 1
        return dropped

    def _serve_cached(self, t: sqlite3.Row, asset: sqlite3.Row, request: Request, version: str,
                      attachment: bool) -> Response | None:
        path = self.tq.content_path(t["id"])
        if not path.is_file():  # content row without its file (removed by hand, or a crash): refetch
            self.tq.drop(t["id"])
            return None
        if datetime.now(timezone.utc).timestamp() - parse_rfc3339(t["updated_at"]).timestamp() > TOUCH_INTERVAL_S:
            # Keeps a used entry from being evicted or reaped (CB_TASK_RETENTION_DAYS counts from updated_at).
            self.db.run("UPDATE tasks SET updated_at=? WHERE id=?", (utcnow(), t["id"]))
        headers = {"X-Content-SHA256": t["content_sha256"], "ETag": f'"{t["content_sha256"]}"',
                   "Cache-Control": "private, no-cache", "X-Version": version}
        ctype = media_mime(t["content_type"])
        if attachment:
            name = None
            if t["result"]:
                try:
                    name = safe_filename(json.loads(t["result"]).get("filename"))
                except (ValueError, AttributeError):
                    name = None
            name = name or safe_filename(asset["filename"]) or asset["id"]
            headers["Content-Disposition"] = f"attachment; filename*=UTF-8''{quote(name, safe='')}"
        return self.file_response(path, t["content_size"], ctype, request, headers)

    async def serve(self, asset: sqlite3.Row, action: str, payload: dict, request: Request, client_id: str,
                    version: str, attachment: bool = False) -> Response:
        """200 from cache, else 202 with a (new or running) task, else 503 (docs/api-reference.md section 3a)."""
        kind = f"{MODULE_ID}.{action}"
        ptext = payload_text(payload)
        aid = asset["id"]
        done = await asyncio.to_thread(self._find, kind, ptext, aid, ("done",))
        if done is not None and done["content_sha256"]:
            resp = self._serve_cached(done, asset, request, version, attachment)
            if resp is not None:
                return resp
        if not self.connector_online():
            raise self.err(503, "connector_offline", "the Mac connector is offline")
        if MODULE_ID not in self.tq.available_modules():
            raise self.err(503, "connector_unsupported", "the Mac connector does not support this yet; update it")
        active = await asyncio.to_thread(self._find, kind, ptext, aid, ("pending", "running"))
        if active is not None:
            tid = active["id"]
        else:
            # A failed attempt is not cached: forget it and try again.
            failed = await asyncio.to_thread(self._find, kind, ptext, aid, ("failed", "done"))
            if failed is not None:
                self.tq.drop(failed["id"])
            await asyncio.to_thread(self.evict)
            try:
                out, _ = self.tq.create(MODULE_ID, action, payload, [aid], "lib-" + new_id(), client_id)
            except TaskError as e:
                raise self.err(e.status, e.code, e.message)
            tid = out["task_id"]
        retry = self.s.preview_retry_after_s
        return JSONResponse({"task_id": tid, "retry_after_s": retry}, status_code=202,
                            headers={"Retry-After": str(retry)})


# ---------------------------------------------------------------------------------------------------------------
# Metadata search (docs/api-reference.md section 9)
# ---------------------------------------------------------------------------------------------------------------
MAX_TERMS = 8
MAX_TERM_LEN = 64
_TERM_SPLIT = re.compile(r'"([^"]*)"|(\S+)')
_YEAR_RE = re.compile(r"(19|20)\d\d|2100")

KEYWORDS: dict[str, tuple[str, tuple]] = {}


def _kw(names: tuple[str, ...], sql: str, params: tuple = ()) -> None:
    for n in names:
        KEYWORDS[n] = (sql, params)


_kw(("photo", "photos", "image", "images"), "a.media_type='image'")
_kw(("video", "videos"), "a.media_type='video'")
_kw(("favorite", "favorites", "favourite", "favourites"), "a.favorite=1")
_kw(("edited",), "a.has_adjustments=1")
_kw(("live",), "((a.subtype_mask & 1)!=0 OR a.has_live_video=1)")
_kw(("burst", "bursts"), "a.burst_id IS NOT NULL")
for _name, _bit in SUBTYPE_BITS.items():
    if _name != "live":
        _kw((_name, _name + "s"), "(a.subtype_mask & ?)!=0", (_bit,))
for _name, _bit in FILTER_BITS.items():
    if _name not in KEYWORDS:
        _kw((_name,), "(a.subtype_mask & ?)!=0", (_bit,))


def parse_terms(q: str) -> list[str]:
    terms = []
    for m in _TERM_SPLIT.finditer(q):
        t = " ".join((m.group(1) if m.group(1) is not None else m.group(2)).split())
        if t:
            terms.append(t[:MAX_TERM_LEN])
    return terms[:MAX_TERMS]


def _like(term: str) -> str:
    return "%" + term.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"


def term_clause(term: str, gazetteer: placesmod.Gazetteer | None) -> tuple[str, list]:
    """SQL (alias `a` = assets) true when the asset matches `term` in any way docs/api-reference.md section 9 lists."""
    p = _like(term)
    ors = [
        # Raw JSON first (cheap, rejects most rows), then the exact fields, so a term like "model" matching a key
        # never counts.
        "(a.exif LIKE ? ESCAPE '\\' AND (json_extract(a.exif,'$.make') LIKE ? ESCAPE '\\' OR "
        "json_extract(a.exif,'$.model') LIKE ? ESCAPE '\\' OR json_extract(a.exif,'$.lens') LIKE ? ESCAPE '\\'))",
        "a.filename LIKE ? ESCAPE '\\'",
        "a.uti LIKE ? ESCAPE '\\'",
        "a.id IN (SELECT m.asset_id FROM album_members m JOIN albums al ON al.id=m.album_id "
        "WHERE al.title LIKE ? ESCAPE '\\')",
    ]
    params: list[Any] = [p, p, p, p, p, p, p]
    kw = KEYWORDS.get(term.casefold())
    if kw is not None:
        ors.append(kw[0])
        params.extend(kw[1])
    if _YEAR_RE.fullmatch(term):
        y = int(term)
        ors.append("(a.created_at>=? AND a.created_at<?)")
        params += [f"{y:04d}-01-01T00:00:00Z", f"{y + 1:04d}-01-01T00:00:00Z"]
    if gazetteer is not None:
        boxes = [gazetteer.box(pl) for pl in gazetteer.find(term)]
        if boxes:
            ors.append("(a.lat IS NOT NULL AND (" + " OR ".join(
                "(a.lat BETWEEN ? AND ? AND a.lon BETWEEN ? AND ?)" for _ in boxes) + "))")
            for b in boxes:
                params.extend(b)
    return "(" + " OR ".join(ors) + ")", params


@dataclass
class RouterDeps:
    db: Any
    tq: Any
    err: Callable[..., Exception]
    visual_device_dep: Callable
    get_asset: Callable[[str], sqlite3.Row]
    require_id: Callable[..., str]
    encode_cursor: Callable[[str, str], str]
    decode_cursor: Callable[[str], tuple[str, str]]
    media: LibraryMedia
    gazetteer: Callable[[], placesmod.Gazetteer | None]


def build_router(d: RouterDeps) -> APIRouter:
    r = APIRouter()
    visual = Depends(d.visual_device_dep)

    @r.get("/api/v1/assets/{asset_id}/live")
    async def asset_live(asset_id: str, request: Request, client=visual,
                         version: Literal["current", "original"] = "current"):
        row = d.get_asset(asset_id)
        if not is_live(row):
            raise d.err(404, "not_live", "this asset is not a Live Photo")
        return await d.media.serve(row, ACTION_LIVE, {"version": version}, request, client["id"], version)

    @r.get("/api/v1/search")
    async def search(client=visual, q: str = Query("", max_length=200),
                     media_type: Literal["image", "video"] | None = None, favorite: bool | None = None,
                     from_: str | None = Query(None, alias="from", max_length=64),
                     to: str | None = Query(None, max_length=64), album_id: str | None = None,
                     has_location: bool | None = None, cursor: str | None = None,
                     limit: int = Query(200, ge=1, le=500), mode: Literal["metadata"] = "metadata"):
        terms = parse_terms(q)
        structured = any(v is not None for v in (media_type, favorite, from_, to, album_id, has_location))
        if not terms and not structured:
            raise d.err(400, "invalid", "a search needs q or at least one filter")
        where = [not_tombstoned("a.id")]
        params: list[Any] = []
        sql = f"SELECT {SUMMARY_COLS} FROM assets a"
        if album_id:
            d.require_id(album_id, "album id")
            sql += " JOIN album_members am ON am.asset_id=a.id AND am.album_id=?"
            params.append(album_id)
        if media_type:
            where.append("a.media_type=?")
            params.append(media_type)
        if favorite is True:
            where.append("a.favorite=1")
        elif favorite is False:
            where.append("a.favorite=0")
        if has_location is True:
            where.append("a.lat IS NOT NULL")
        elif has_location is False:
            where.append("a.lat IS NULL")
        for name, value, op in (("from", from_, ">="), ("to", to, "<")):
            if value is not None:
                try:
                    bound = iso_seconds(parse_rfc3339(value))
                except (ValueError, TypeError, OverflowError):
                    raise d.err(400, "invalid", f"{name} is not RFC 3339")
                where.append(f"a.created_at{op}?")
                params.append(bound)
        gz = await asyncio.to_thread(d.gazetteer) if terms else None
        for t in terms:
            clause, ps = term_clause(t, gz)
            where.append(clause)
            params += ps
        if cursor:
            c_created, c_id = d.decode_cursor(cursor)
            where.append("a.created_at<=? AND (a.created_at<? OR a.id<?)")
            params += [c_created, c_created, c_id]
        sql += " WHERE " + " AND ".join(where) + " ORDER BY a.created_at DESC, a.id DESC LIMIT ?"
        params.append(limit + 1)
        rows = await asyncio.to_thread(d.db.all, sql, params)
        more = len(rows) > limit
        rows = rows[:limit]
        nxt = d.encode_cursor(rows[-1]["created_at"], rows[-1]["id"]) if more and rows else None
        return {"items": [summary(x) for x in rows], "next_cursor": nxt}

    return r


from . import REGISTRY  # noqa: E402

ensure_registered(REGISTRY)  # module files register at import time (modules/__init__.py)

__all__ = ["SUBTYPE_BITS", "FILTER_BITS", "SUMMARY_COLS", "SMART_TYPES", "TOKEN_RE", "summary", "album_kind",
           "detail_extra", "is_live", "make_module", "ensure_registered", "LibraryMedia", "RouterDeps",
           "build_router", "parse_terms", "term_clause"]
