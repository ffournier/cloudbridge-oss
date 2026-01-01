# SPDX-FileCopyrightText: 2026 CloudBridge contributors
# SPDX-License-Identifier: AGPL-3.0-only

"""CloudBridge Hub FastAPI application (contract: docs/api-reference.md, v1)."""

from __future__ import annotations

import asyncio
import base64
import hashlib
import json
import logging
import os
import re
import sqlite3
import threading
import time
from contextlib import asynccontextmanager
from datetime import datetime, timedelta, timezone
from pathlib import Path
from typing import Any, Literal
from urllib.parse import quote

from fastapi import APIRouter, Depends, FastAPI, Query, Request
from fastapi.exceptions import RequestValidationError
from fastapi.responses import FileResponse, JSONResponse, Response, StreamingResponse
from pydantic import BaseModel, ConfigDict, Field, ValidationError
from starlette.exceptions import HTTPException as StarletteHTTPException
from starlette.requests import ClientDisconnect

from . import __version__, tlsutil
from .config import Settings
from .db import ASSET_V5_COLUMNS, Database, _fmt, iso_seconds, now_ts, parse_rfc3339, utcnow
from .features import api_features
from .maintenance import reap_abandoned
from .modules import MODULE_ID_RE, REGISTRY, HubContext, ModuleRegistry
from .modules import mount as mount_modules
from .modules import run_migrations as run_module_migrations
from .modules import library as libmod
from .modules.library import FILTER_BITS, SMART_TYPES, SUBTYPE_BITS, SUMMARY_COLS
from . import places as placesmod
from . import private_keys
from .private_relay import (PRIVATE_ERROR_RE, PRIVATE_ID_RE, PRIVATE_JOB_ID_RE, Outcome, PrivateRelay, RelayBusy,
                            RelayConflict, RelayGone)
from .private_sessions import (PrivateChallenges, PrivateSessions, SessionInvalid, SyntheticIds, TooManyChallenges,
                               private_signed_message)
from .security import (TokenBucket, audit, ct_equal, hash_secret, is_private_path, media_mime, new_id, new_token,
                       normalize_pair_code, parse_uint, valid_id, valid_mime, valid_sha256)
from .storage import Storage, StorageError, parse_range, sha256_file
from .tasks import TASK_ID_RE, TASKS_PURGE_HOOK, TaskError, TaskQueue, task_rows_present
from . import visibility as vismod
from .visibility import (ASSET_ID_RE, MAX_IDS_PER_CHUNK, SWEEP_ID_RE, HookBrokeTransaction, SweepError, Visibility,
                         not_tombstoned, valid_hidden_id)

log = logging.getLogger("cloudbridge.hub")

# SUBTYPE_BITS, FILTER_BITS and SUMMARY_COLS live in modules/library.py and are re-exported here.
MAX_INT = 2 ** 53
WRITE_BUF = 1024 * 1024


# ---------------------------------------------------------------------------------------------------------------
# Errors
# ---------------------------------------------------------------------------------------------------------------
class ApiError(Exception):
    def __init__(self, status: int, code: str, message: str, headers: dict | None = None, extra: dict | None = None):
        self.status, self.code, self.message = status, code, message
        self.headers = headers or {}
        self.extra = extra or {}


def err(status: int, code: str, message: str, **extra) -> ApiError:
    headers = extra.pop("headers", None)
    return ApiError(status, code, message, headers=headers, extra=extra)


def _error_response(status: int, code: str, message: str, headers=None, extra=None) -> JSONResponse:
    body = {"error": {"code": code, "message": message}}
    if extra:
        body.update(extra)
    return JSONResponse(body, status_code=status, headers=headers)


def _retry_after(wait: float) -> dict:
    return {"Retry-After": str(max(1, int(wait + 0.999)))}


# ---------------------------------------------------------------------------------------------------------------
# Input models (extra fields ignored, e.g. hub-computed has_thumb / original_cached from the connector)
# ---------------------------------------------------------------------------------------------------------------
class _In(BaseModel):
    model_config = ConfigDict(extra="ignore")


class PairIn(_In):
    code: str = Field(min_length=1, max_length=32)
    client_name: str = Field(default="", max_length=200)
    platform: Literal["android", "macos"]
    app_version: str = Field(default="", max_length=64)
    # Optional, device pairing only: base64 SPKI DER of a Keystore-bound EC P-256 key for policy step-up. It can be
    # set only here, never later.
    stepup_public_key: str | None = Field(default=None, max_length=512)
    # Optional, device pairing only (CloudBridge Beta, docs/api-reference.md section 5a): base64 SPKI DER of the Hidden album's own
    # EC P-256 Keystore key (strong biometric only, invalidated by a new enrolment). Accepted here and nowhere else.
    private_gallery_public_key: str | None = Field(default=None, max_length=512)


class ExifIn(_In):
    make: str | None = Field(default=None, max_length=200)
    model: str | None = Field(default=None, max_length=200)
    lens: str | None = Field(default=None, max_length=200)
    iso: float | None = Field(default=None, ge=0, le=MAX_INT)
    exposure: float | str | None = None
    aperture: float | None = Field(default=None, ge=0, le=MAX_INT)
    focal_length: float | None = Field(default=None, ge=0, le=MAX_INT)
    # Track 2 (docs/api-reference.md section 3a), optional.
    focal_length_35mm: float | None = Field(default=None, ge=0, le=MAX_INT)
    exposure_bias: float | None = Field(default=None, ge=-100, le=100)
    flash: bool | None = None


class LocationIn(_In):
    lat: float = Field(ge=-90, le=90)
    lon: float = Field(ge=-180, le=180)


class AssetIn(_In):
    id: str = Field(max_length=64)
    created_at: str = Field(max_length=64)
    media_type: Literal["image", "video"]
    subtypes: list[str] = Field(default_factory=list, max_length=16)
    width: int | None = Field(default=None, ge=0, le=MAX_INT)
    height: int | None = Field(default=None, ge=0, le=MAX_INT)
    duration_s: float | None = Field(default=None, ge=0, le=MAX_INT)
    favorite: bool = False
    # Detail fields: all nullable. The bulk index sends filename/uti/file_size/exif as null.
    filename: str | None = Field(default=None, max_length=512)
    uti: str | None = Field(default=None, max_length=200)
    file_size: int | None = Field(default=None, ge=0, le=MAX_INT)
    exif: ExifIn | None = None
    location: LocationIn | None = None
    # Schema v5, all optional: an older connector never sends them, and null keeps the stored value
    # (COALESCE upsert). Strings are validated with re.fullmatch in connector_index.
    modified_at: str | None = Field(default=None, max_length=64)
    has_adjustments: bool | None = None
    adjustment_format: str | None = Field(default=None, max_length=128)
    burst_id: str | None = Field(default=None, max_length=128)
    represents_burst: bool | None = None
    playback_style: str | None = Field(default=None, max_length=32)
    source_type: str | None = Field(default=None, max_length=32)
    has_live_video: bool | None = None
    place_id: str | None = Field(default=None, max_length=128)


# Opaque connector tokens (burst/place ids, the adjustment format identifier) and PhotoKit enum names.
_TOKEN_RE = re.compile(r"[A-Za-z0-9_.:-]{1,128}")
_ENUM_RE = re.compile(r"[a-z][a-z_]{0,31}")


class AlbumIn(_In):
    id: str = Field(max_length=64)
    title: str | None = Field(default=None, max_length=512)
    kind: Literal["album", "folder", "shared", "smart"] = "album"
    parent_id: str | None = Field(default=None, max_length=64)
    cover_id: str | None = Field(default=None, max_length=64)
    # Track 2: which documented smart album (library.SMART_TYPES); only with kind "smart".
    smart_type: str | None = Field(default=None, max_length=32)


class IndexIn(_In):
    full_sync: bool = False
    assets: list[AssetIn] = Field(default_factory=list)
    deleted_ids: list[str] = Field(default_factory=list)
    albums: list[AlbumIn] = Field(default_factory=list)
    album_members: dict[str, list[str]] = Field(default_factory=dict)
    cursor_token: str | None = Field(default=None, max_length=4096)


class UploadIn(_In):
    sha256: str = Field(max_length=64)
    size: int = Field(gt=0, le=MAX_INT)
    filename: str | None = Field(default=None, max_length=512)
    mime: str | None = Field(default=None, max_length=129)
    captured_at: str | None = Field(default=None, max_length=64)
    media_type: Literal["image", "video"] = "image"
    device_media_id: str | None = Field(default=None, max_length=256)


class ModuleStateIn(_In):
    available: bool = False
    authorized: bool = False
    reason: str | None = Field(default=None, max_length=200)
    version: str | None = Field(default=None, max_length=16)


class HeartbeatIn(_In):
    version: str | None = Field(default=None, max_length=64)
    photos_authorized: bool = False
    library_available: bool = False
    # Optional (docs/MODULES.md §3): per-module capability reported by the connector.
    modules: dict[str, ModuleStateIn] | None = None


# Modules shown in /status even before the connector reports them (all unavailable by default).
DEFAULT_MODULES = ("drive", "notes", "calendar", "contacts", "reminders", "mail")
MAX_REPORTED_MODULES = 16


class SweepIn(_In):
    sweep_id: str = Field(max_length=64)
    seq: int = Field(ge=0, le=1_000_000)
    hidden_ids: list[str] = Field(default_factory=list, max_length=MAX_IDS_PER_CHUNK)
    final: bool = False
    # Connector snapshot time, ms since epoch; identical on every chunk of one sweep.
    generation: int = Field(ge=0, le=MAX_INT)
    # Required (true) on the final chunk if it would un-tombstone > 100 ids or > 20% of the tombstones.
    allow_shrink: bool = False


class DeltaIn(_In):
    hidden_add: list[str] = Field(default_factory=list, max_length=MAX_IDS_PER_CHUNK)
    hidden_remove: list[str] = Field(default_factory=list, max_length=MAX_IDS_PER_CHUNK)
    generation: int = Field(ge=0, le=MAX_INT)


class PolicyIn(_In):
    policy: Literal["strict", "balanced", "extended"]
    extended_consent: bool = False
    # Step-up for a relaxation: nonce from POST /api/v1/visibility/challenge and a base64 DER ECDSA-SHA256
    # signature over "cloudbridge-relax:v1:<policy>:<nonce>" by the client's Keystore key registered at pairing.
    nonce: str | None = Field(default=None, max_length=64)
    signature: str | None = Field(default=None, max_length=256)


STEPUP_CONTEXT = "cloudbridge-relax:v1:{policy}:{nonce}"
STEPUP_NONCE_TTL_S = 120
STEPUP_MAX_NONCES_PER_CLIENT = 4
STEPUP_MIN_EVICT_AGE_S = 10
_NONCE_RE = re.compile(r"[A-Za-z0-9_-]{43}")  # 32 bytes, base64url without padding


def _b64decode_any(value: str, max_len: int) -> bytes:
    """Strict base64 (standard or URL-safe alphabet, padding optional)."""
    v = value.strip()
    if not v or len(v) > max_len or not re.fullmatch(r"[A-Za-z0-9+/_-]+={0,2}", v):
        raise ValueError("not base64")
    v = v.replace("-", "+").replace("_", "/")
    v += "=" * (-len(v) % 4)
    return base64.b64decode(v, validate=True)


def parse_stepup_key(value: str) -> bytes:
    """Validate a step-up public key: base64 SPKI DER of an EC P-256 (secp256r1) key. Returns the DER bytes."""
    from cryptography.hazmat.primitives.asymmetric import ec
    from cryptography.hazmat.primitives.serialization import Encoding, PublicFormat, load_der_public_key

    der = _b64decode_any(value, 512)
    key = load_der_public_key(der)
    if not isinstance(key, ec.EllipticCurvePublicKey) or key.curve.name != "secp256r1" or key.key_size != 256:
        raise ValueError("not an EC P-256 key")
    canonical = key.public_bytes(Encoding.DER, PublicFormat.SubjectPublicKeyInfo)
    if canonical != der:
        raise ValueError("non-canonical SPKI encoding")
    return der


def verify_stepup(der_b64: str, policy: str, nonce: str, signature_b64: str) -> bool:
    return verify_stepup_message(der_b64, STEPUP_CONTEXT.format(policy=policy, nonce=nonce).encode("utf-8"),
                                 signature_b64)


def verify_stepup_message(der_b64: str, message: bytes, signature_b64: str) -> bool:
    """ECDSA-SHA256 verification of `message` with a registered step-up key (base64 SPKI DER). Fails closed."""
    from cryptography.exceptions import InvalidSignature
    from cryptography.hazmat.primitives import hashes
    from cryptography.hazmat.primitives.asymmetric import ec
    from cryptography.hazmat.primitives.serialization import load_der_public_key

    try:
        key = load_der_public_key(base64.b64decode(der_b64))
        if not isinstance(key, ec.EllipticCurvePublicKey) or key.curve.name != "secp256r1":
            return False
        sig = _b64decode_any(signature_b64, 256)
        key.verify(sig, message, ec.ECDSA(hashes.SHA256()))
        return True
    except (InvalidSignature, ValueError, TypeError):
        return False


class PrivateSessionIn(_In):
    # Nonce from POST /api/v1/private/challenge and a base64 DER ECDSA-SHA256 signature over
    # "cloudbridge-private:v1:<client_id>:<nonce>" by the device's Hidden album key registered at pairing
    # (private_keys.py; never the section 5b step-up key). docs/api-reference.md section 5a.
    nonce: str = Field(min_length=1, max_length=64)
    signature: str = Field(min_length=1, max_length=256)


class PrivateFailIn(_In):
    error: str = Field(min_length=1, max_length=64)


class JobCompleteIn(_In):
    ok: bool
    photos_asset_id: str | None = Field(default=None, max_length=64)
    error: str | None = Field(default=None, max_length=500)


class TaskCompleteIn(_In):
    ok: bool
    result: dict[str, Any] | None = None
    error: str | None = Field(default=None, max_length=500)


# ---------------------------------------------------------------------------------------------------------------
# Helpers
# ---------------------------------------------------------------------------------------------------------------
def _norm_created(value: str) -> str:
    try:
        return iso_seconds(parse_rfc3339(value))
    except (ValueError, TypeError, OverflowError):
        raise err(400, "invalid", "created_at is not RFC 3339")


def _encode_cursor(created_at: str, asset_id: str) -> str:
    return base64.urlsafe_b64encode(json.dumps([created_at, asset_id], separators=(",", ":")).encode()).decode().rstrip("=")


def _decode_cursor(cursor: str) -> tuple[str, str]:
    try:
        if len(cursor) > 256:
            raise ValueError
        pad = "=" * (-len(cursor) % 4)
        created, aid = json.loads(base64.urlsafe_b64decode(cursor + pad))
        if not isinstance(created, str) or not valid_id(aid) or len(created) > 32:
            raise ValueError
        return created, aid
    except Exception:
        raise err(400, "invalid", "bad cursor")


_summary = libmod.summary
_safe_filename = libmod.safe_filename


def _ts_to_rfc(ts: float | str | None) -> str | None:
    if ts in (None, ""):
        return None
    return _fmt(datetime.fromtimestamp(float(ts), tz=timezone.utc))


def _reject_constant(name: str):
    raise ValueError(f"non-finite number {name} not allowed")


def _write_all(fd: int, data: bytes) -> None:
    view = memoryview(data)
    while view:
        w = os.write(fd, view)
        view = view[w:]


def _content_length(request: Request) -> int | None:
    try:
        return parse_uint(request.headers.get("content-length"))
    except ValueError:
        raise err(400, "invalid", "bad content-length")


def _file_response(path: Path, size: int, content_type: str, request: Request, headers: dict) -> Response:
    """Serve a file with single-range HTTP Range support. The file is opened before streaming starts, so LRU
    eviction during the transfer cannot break it."""
    headers = {**headers, "Accept-Ranges": "bytes"}
    start, end, status = 0, size - 1, 200
    rng = request.headers.get("range")
    if rng:
        try:
            parsed = parse_range(rng, size)
        except ValueError:
            parsed = (0, size - 1) if size else None
            rng = None
        if rng:
            if parsed is None:
                return Response(status_code=416, headers={"Content-Range": f"bytes */{size}", **headers})
            start, end = parsed
            status = 206
            headers["Content-Range"] = f"bytes {start}-{end}/{size}"
    length = end - start + 1 if size else 0
    headers["Content-Length"] = str(length)
    f = open(path, "rb")  # (HEAD is not routed: every asset route answers HEAD with 405)
    f.seek(start)

    def gen():
        remaining = length
        try:
            while remaining > 0:
                b = f.read(min(1024 * 1024, remaining))
                if not b:
                    break
                remaining -= len(b)
                yield b
        finally:
            f.close()

    return StreamingResponse(gen(), status_code=status, headers=headers, media_type=content_type)


# ---------------------------------------------------------------------------------------------------------------
# Middleware: per-IP rate limit, per-route body-size precheck, security headers, audit (pure ASGI, no buffering)
# ---------------------------------------------------------------------------------------------------------------
_STREAM_PATHS = (
    re.compile(r"/api/v1/uploads/[^/]+/chunk"),
    re.compile(r"/api/v1/connector/assets/[^/]+/thumb"),
    re.compile(r"/api/v1/connector/jobs/[^/]+/content"),
    re.compile(r"/api/v1/connector/private/[^/]+/content"),
    re.compile(r"/api/v1/connector/tasks/[^/]+/content"),
)
_THUMB_GET = re.compile(r"/api/v1/assets/[^/]+/thumb")
# Private thumbnails share the device thumbnail bucket; private list/preview use the general bucket.
_PRIVATE_THUMB_GET = re.compile(r"/api/v1/private/assets/[^/]+/thumb")
_PRIVATE_NUM = re.compile(r"0|[1-9][0-9]{0,8}")
PRIVATE_HEADERS = {"Cache-Control": "no-store, private"}
_PRIVATE_CTYPE = {"private.list": "application/json", "private.thumb": "image/jpeg", "private.preview": "image/jpeg"}
# private.original: the full-size current rendition of an image, or the video file (docs/api-reference.md section 5a).
_PRIVATE_ORIGINAL_CTYPES = {"image/jpeg": "image", "image/heic": "image", "image/heif": "image", "image/png": "image",
                            "video/quicktime": "video", "video/mp4": "video", "video/x-m4v": "video"}
_PRIVATE_RANGE = re.compile(r"bytes=(0|[1-9][0-9]{0,15})-(0|[1-9][0-9]{0,15})?")
_PRIVATE_TOTAL = re.compile(r"0|[1-9][0-9]{0,15}")
_PRIVATE_CREATED = re.compile(r"[0-9T:.+\-Z]{10,40}")
PRIVATE_SESSION_HEADER = "x-cb-private-session"


def is_streaming(method: str, path: str) -> bool:
    return method == "PUT" and any(p.fullmatch(path) for p in _STREAM_PATHS)


def json_limit(s: Settings, path: str) -> int:
    if path == "/api/v1/connector/index":
        return s.max_json_bytes
    if path == "/api/v1/pair":
        return s.max_json_pair_bytes
    if path in VISIBILITY_PATHS:
        return s.max_json_visibility_bytes
    return s.max_json_small_bytes


VISIBILITY_PATHS = ("/api/v1/connector/visibility/sweep", "/api/v1/connector/visibility/delta")


class GuardMiddleware:
    def __init__(self, app, settings: Settings, ip_bucket: TokenBucket):
        self.app, self.s, self.ip_bucket = app, settings, ip_bucket

    async def __call__(self, scope, receive, send):
        if scope["type"] != "http":
            return await self.app(scope, receive, send)
        t0 = time.monotonic()
        path = scope.get("path", "")
        method = scope.get("method", "")
        ip = (scope.get("client") or ("unknown", 0))[0]
        private = is_private_path(path)
        status_holder = {"status": 0}

        async def send_wrapper(message):
            if message["type"] == "http.response.start":
                status_holder["status"] = message["status"]
                hdrs = list(message.get("headers", []))
                names = {k.lower() for k, _ in hdrs}
                hdrs.append((b"x-content-type-options", b"nosniff"))
                ctype = next((v for k, v in hdrs if k.lower() == b"content-type"), b"")
                if private:
                    # Every private response, errors included, is never stored by any cache (docs/api-reference.md section 5a).
                    hdrs = [(k, v) for k, v in hdrs if k.lower() not in (b"cache-control", b"pragma")]
                    hdrs += [(b"cache-control", b"no-store, private"), (b"pragma", b"no-cache")]
                elif ctype.startswith(b"application/json") and b"cache-control" not in names:
                    hdrs.append((b"cache-control", b"no-store"))
                message = {**message, "headers": hdrs}
            await send(message)

        async def reject(status, code, msg, extra_headers=None):
            resp = _error_response(status, code, msg, headers=extra_headers)
            await resp(scope, receive, send_wrapper)
            audit("request", None, status, private=private, method=method, ip=ip, reason=code)

        # Always: one generous bucket per source IP, before any auth.
        wait = self.ip_bucket.take("ip:" + ip)
        if wait > 0:
            return await reject(429, "rate_limited", "too many requests", _retry_after(wait))
        if not is_streaming(method, path):
            cl = None
            for k, v in scope.get("headers", []):
                if k == b"content-length":
                    cl = v.decode("latin-1")
            try:
                n = parse_uint(cl)
            except ValueError:
                return await reject(400, "invalid", "bad content-length")
            if n is not None and n > json_limit(self.s, path):
                return await reject(413, "payload_too_large", "request body too large")

        try:
            await self.app(scope, receive, send_wrapper)
        finally:
            st = status_holder["status"]
            quiet = path == "/healthz" or (st in (200, 304) and path.endswith("/thumb"))
            if not quiet:
                route = scope.get("route")
                state = scope.get("state") or {}
                # Route *template* only (e.g. /api/v1/private/assets/{private_id}/thumb), never the concrete path.
                audit("request", state.get("client_id"), st, private=private, method=method,
                      route=getattr(route, "path", None), ip=ip, ms=int((time.monotonic() - t0) * 1000))


# ---------------------------------------------------------------------------------------------------------------
# Application factory
# ---------------------------------------------------------------------------------------------------------------
def create_app(settings: Settings | None = None, modules: ModuleRegistry | None = None) -> FastAPI:
    s = settings or Settings()
    s.ensure_dirs()
    db = Database(s.db_path)
    st = Storage(s, db)
    st.clean_tmp()
    if db.migrated:
        audit("schema_migrated", None, "ok", reason=f"v{db.migrated[0]}->v{db.migrated[1]}")
    registry = modules if modules is not None else REGISTRY
    libmod.ensure_registered(registry)  # the hub's own `library` task actions (no tables, no routers)
    if s.ai_enabled:  # local AI: only when switched on (imports numpy; creates the module schema `ai` v1)
        from .modules import ai as aimod
        aimod.ensure_registered(registry, s)
    places_dir = placesmod.places_dir()
    # The offline gazetteer loads in the background (a second or two for the larger GeoNames extracts).
    threading.Thread(target=placesmod.get_gazetteer, args=(places_dir,), daemon=True,
                     name="cloudbridge-places").start()
    for mod_id, frm, to in run_module_migrations(db, registry):
        audit("module_migrated", None, "ok", kind=mod_id, count=to)
    # The Hidden album's per-device keys (private_keys.py): always, so a pairing can store one whatever is enabled.
    for mod_id, frm, to in private_keys.run_migration(db):
        audit("module_migrated", None, "ok", kind=mod_id, count=to)
    # Purge hooks (docs/MODULES.md section 6): the core task queue first, then every registered module's. They run in
    # the tombstone's transaction (Visibility._tombstone), in the defensive purge and in the purge-queue worker.
    purge_hooks = (TASKS_PURGE_HOOK, *registry.purge_hooks())
    vis = Visibility(db, s.visibility_policy, sweep_ttl_s=s.visibility_sweep_ttl_s,
                     max_sweep_ids=s.visibility_max_sweep_ids, retention_s=s.revocation_retention_days * 86400,
                     max_revocations=s.revocation_max_rows, purge_hooks=purge_hooks)
    if not vis.default_policy_valid:
        log.warning("CB_VISIBILITY_POLICY is not strict|balanced|extended; using strict")
    tasks_dir = s.data_dir / "tasks"
    tasks_dir.mkdir(mode=0o700, exist_ok=True)
    tq = TaskQueue(db, registry, tasks_dir)

    def purge_files(ids, scrub=()) -> None:
        """Remove cache entries/files and thumbnails of purged ids; for `scrub` ids only a leftover thumbnail. A
        failure on one file never stops the others (counted and audited, never the id)."""
        failed = 0
        for aid in ids:
            try:
                st.delete_asset_files(aid)
            except (StorageError, OSError, sqlite3.Error):
                failed += 1
        for aid in scrub:  # files only (thumbnail and both cache kinds), whether or not a row still exists
            for path_of in (st.thumb_path, lambda a: st.cache_path("preview", a), lambda a: st.cache_path("original", a)):
                try:
                    path_of(aid).unlink(missing_ok=True)
                except StorageError:
                    pass
                except OSError:
                    failed += 1
        if failed:
            audit("purge_file_errors", None, "error", count=failed)
        if ids and not db.checkpoint():
            audit("wal_checkpoint_busy", None, "retry_later")

    # ---- persistent purge queue (schema v4) ----------------------------------------------------------------
    # Inaccessibility never depends on this queue (tombstone 404s, triggers and listing filters guarantee it); the
    # queue guarantees that at-rest artifacts are eventually removed, with retries that survive restarts.
    purge_alert = {"last": float("-inf")}

    def _core_artifact_paths(aid: str) -> list[Path]:
        try:
            return [st.thumb_path(aid), st.cache_path("preview", aid), st.cache_path("original", aid)]
        except StorageError:
            return []

    def _hook_artifact_paths(aid: str) -> tuple[list[Path], bool]:
        """Files the purge hooks derive from `aid`, and whether every hook answered (a failing hook counts as
        'artifacts may be present')."""
        out: list[Path] = []
        ok = True
        for h in purge_hooks:
            if h.artifact_paths is None:
                continue
            try:
                out.extend(Path(p) for p in h.artifact_paths(aid))
            except Exception:  # noqa: BLE001 - module error: fail safe
                ok = False
        return out, ok

    def _hook_rows_present(aid: str) -> bool:
        for h in purge_hooks:
            try:
                with db.lock:
                    if h.rows_present(db.conn, aid):
                        return True
            except Exception:  # noqa: BLE001 - module error: fail safe
                return True
        return False

    def artifacts_gone(aid: str) -> bool:
        """Verified by stat (lexists: a dangling link counts as present) and by the database, for the core kinds and
        every purge hook."""
        hook_paths, hooks_ok = _hook_artifact_paths(aid)
        if not hooks_ok:
            return False
        if any(os.path.lexists(p) for p in _core_artifact_paths(aid) + hook_paths):
            return False
        if db.one("SELECT 1 FROM cache_entries WHERE asset_id=? LIMIT 1", (aid,)) is not None:
            return False
        return (db.one("SELECT 1 FROM uploads WHERE photos_asset_id=? LIMIT 1", (aid,)) is None
                and db.one("SELECT 1 FROM jobs WHERE photos_asset_id=? LIMIT 1", (aid,)) is None
                and not _hook_rows_present(aid))

    def process_purge_queue(limit: int = 500) -> dict:
        """One pass over the due items. Never logs ids: counts and error categories only."""
        done = failed = dropped = 0
        due = vis.due_purges(limit)
        # Content files of purged tasks are orphaned (no row names them any more): remove them first, and forget no id
        # in this pass while one is left.
        orphans_left = tq.remove_orphan_content()[1] if due else 0
        for aid in due:
            if not vis.is_tombstoned(aid):  # un-hidden meanwhile: its current files are legitimate, stop here
                vis.purge_done(aid)
                dropped += 1
                continue
            cat = None
            try:
                st.delete_asset_files(aid)
            except PermissionError:
                cat = "permission"
            except FileNotFoundError:
                pass
            except OSError:
                cat = "os_error"
            except sqlite3.Error:
                cat = "database"
            except StorageError:
                cat = "invalid_path"
            hook_paths, hooks_ok = _hook_artifact_paths(aid)
            if not hooks_ok:
                cat = cat or "module_hook"
            for p in hook_paths:
                try:
                    p.unlink(missing_ok=True)
                except PermissionError:
                    cat = cat or "permission"
                except OSError:
                    cat = cat or "os_error"
            try:
                with db.lock:
                    had_tasks = task_rows_present(db.conn, aid)
            except sqlite3.Error:
                had_tasks = True
            try:
                with db.tx() as c:
                    c.execute("UPDATE uploads SET photos_asset_id=NULL WHERE photos_asset_id=?", (aid,))
                    c.execute("UPDATE jobs SET photos_asset_id=NULL WHERE photos_asset_id=?", (aid,))
                    for h in purge_hooks:  # each guarded under its own savepoint; a failure is retried next pass
                        if not Visibility._run_hook(c, h, [aid]):
                            cat = cat or "module_hook"
            except HookBrokeTransaction:  # a hook rolled the pass back: nothing is forgotten, retried with backoff
                cat = cat or "module_hook"
            except sqlite3.Error:
                cat = cat or "database"
            if had_tasks:  # the tasks hook may just have deleted tasks of this id: their content files are orphans now
                orphans_left = tq.remove_orphan_content()[1]
            if orphans_left:
                cat = cat or "still_present"
            if not orphans_left and artifacts_gone(aid):
                vis.purge_done(aid)
                done += 1
            else:
                vis.purge_failed(aid, cat or "still_present")
                failed += 1
        if done and not db.checkpoint():
            audit("wal_checkpoint_busy", None, "retry_later")
        if failed:
            audit("purge_queue_retry", None, "retry", count=failed)
        stats = vis.purge_queue_stats()
        now = vismod._now()
        if stats["over_1h"] and now - purge_alert["last"] >= vismod.PURGE_ALERT_AGE_S:
            purge_alert["last"] = now
            audit("purge_queue_stale", None, "alert", count=stats["over_1h"])
        return {"done": done, "failed": failed, "dropped": dropped}

    def enqueue_leftovers() -> int:
        """Queue every tombstoned id that still has a file on disk (start-up and periodic safety net)."""
        ids = []
        for aid in vis.tombstoned_ids():
            hook_paths, hooks_ok = _hook_artifact_paths(aid)
            if not hooks_ok or any(os.path.lexists(p) for p in _core_artifact_paths(aid) + hook_paths):
                ids.append(aid)
        vis.enqueue(ids)
        n = len(ids)
        removed, _ = tq.remove_orphan_content()  # content files of purged tasks
        return n + removed

    # Start-up defense in depth: rows or files left for tombstoned ids (e.g. written by an older hub version after a
    # rollback) are queued (with any rows still in the queue from before the restart) and processed before the
    # first request.
    _stale = vis.purge_tombstoned()
    _left = enqueue_leftovers()
    if _stale or _left:
        audit("tombstone_startup_purge", None, "ok", count=len(set(_stale)) + _left)
    process_purge_queue(limit=1_000_000)
    del _stale, _left
    # Deny by default after any restart, recovery or restore: a stored verified_at is never trusted. Visual routes
    # answer 423 until a fresh final sweep; the heartbeat tells the connector (sweep_required).
    vis.reset_verification()
    audit("visibility_reset", None, "ok", reason="process_start")

    ip_rl = TokenBucket(s.rate_ip_per_min)
    general = TokenBucket(s.rate_general_per_min)
    thumb_rl = TokenBucket(s.rate_thumb_per_min)
    connector_rl = TokenBucket(s.rate_connector_per_min)
    pair_rl = TokenBucket(s.rate_pair_per_min)
    pair_global_rl = TokenBucket(s.rate_pair_global_per_2min, per=120.0)
    authfail_rl = TokenBucket(s.rate_authfail_per_min)
    authfail_ip_rl = TokenBucket(s.rate_authfail_ip_per_min)
    upload_locks: dict[str, asyncio.Lock] = {}
    last_seen_written: dict[str, float] = {}
    month_cache: dict[str, Any] = {"gen": -1, "value": None}
    gen = {"index": 0}
    # Private gallery: process memory only, never SQLite/files/logs (docs/api-reference.md section 5a).
    relay = PrivateRelay(s.private_max_pending, s.private_timeout_s)
    private_sessions = PrivateSessions(s.private_idle_s, s.private_max_session_s)
    private_challenges = PrivateChallenges()
    synthetic_ids = SyntheticIds(s.private_max_session_s)

    def drop_private_sessions(reason: str) -> None:
        """Drops every private session (visibility unverified, connector offline, policy relaxed); audited per
        client with the reason only."""
        synthetic_ids.clear()
        for cid in private_sessions.drop_all():
            audit("private_session_close", cid, "dropped", private=True, reason=reason)

    def lock_for(upload_id: str) -> asyncio.Lock:
        lk = upload_locks.get(upload_id)
        if lk is None:
            lk = upload_locks[upload_id] = asyncio.Lock()
        return lk

    def drop_lock(upload_id: str) -> None:
        lk = upload_locks.get(upload_id)
        if lk is not None and not lk.locked():
            upload_locks.pop(upload_id, None)

    def reap() -> list[tuple[str, str]]:
        reaped = reap_abandoned(db, st, s.upload_idle_timeout_s)
        for _, uid in reaped:
            drop_lock(uid)
        return reaped

    def visibility_housekeeping() -> None:
        vis.expire_sweeps()
        n, floor = vis.prune_revocations()
        if n:
            audit("revocations_pruned", None, "ok", count=n, seq=floor)
        t = vis.prune_tombstones()
        if t:
            audit("tombstones_pruned", None, "ok", count=t)
        reaped = tq.reap_finished(s.task_retention_days * 86400)  # finished tasks and their content (schema v5)
        if reaped:
            audit("tasks_reaped", None, "ok", count=reaped)
        # Safety net for at-rest artifacts without waiting for a restart: queue stale rows and leftover files of
        # tombstoned ids (the purge queue itself runs every 30 s).
        stale = vis.purge_tombstoned()
        left = enqueue_leftovers()
        if stale or left:
            audit("tombstone_periodic_purge", None, "ok", count=len(set(stale)) + left)
            process_purge_queue()

    async def reaper_loop():
        while True:
            try:
                await asyncio.to_thread(reap)
            except Exception:  # never let housekeeping kill the server
                log.exception("upload reaper failed")
            try:
                await asyncio.to_thread(visibility_housekeeping)
            except Exception:
                log.exception("visibility housekeeping failed")
            await asyncio.sleep(s.reaper_interval_s)

    async def purge_loop():
        while True:
            await asyncio.sleep(s.purge_queue_interval_s)
            try:
                await asyncio.to_thread(process_purge_queue)
            except Exception:  # retried on the next pass; never kills the server
                log.exception("purge queue pass failed")

    @asynccontextmanager
    async def lifespan(_app):
        tasks = [asyncio.create_task(reaper_loop()), asyncio.create_task(purge_loop())]
        try:
            yield
        finally:
            for t in tasks:
                t.cancel()
            relay.clear()
            private_sessions.drop_all()
            private_challenges.clear()
            synthetic_ids.clear()

    app = FastAPI(title="CloudBridge Hub", version=__version__, docs_url=None, redoc_url=None, openapi_url=None,
                  lifespan=lifespan)
    app.state.settings, app.state.db, app.state.storage = s, db, st
    app.state.upload_locks = upload_locks
    app.state.reap_abandoned = reap
    app.state.private_relay = relay
    app.state.private_sessions = private_sessions
    app.state.private_challenges = private_challenges
    app.state.private_synthetic_ids = synthetic_ids
    app.state.visibility = vis
    app.state.visibility_housekeeping = visibility_housekeeping
    app.state.process_purge_queue = process_purge_queue
    app.state.tasks = tq

    # ---- error handlers ---------------------------------------------------------------------------------
    @app.exception_handler(ApiError)
    async def _api_error(_req, exc: ApiError):
        return _error_response(exc.status, exc.code, exc.message, exc.headers, exc.extra)

    @app.exception_handler(StarletteHTTPException)
    async def _http_error(_req, exc: StarletteHTTPException):
        code = {401: "unauthorized", 403: "forbidden", 404: "not_found", 405: "invalid", 413: "payload_too_large"}.get(
            exc.status_code, "invalid")
        return _error_response(exc.status_code, code, str(exc.detail) if exc.status_code != 404 else "not found")

    @app.exception_handler(RequestValidationError)
    async def _validation_error(_req, exc: RequestValidationError):
        fields = sorted({".".join(str(p) for p in e.get("loc", ())[1:]) for e in exc.errors()})
        return _error_response(400, "invalid", "invalid parameters: " + ", ".join(fields))

    @app.exception_handler(StorageError)
    async def _storage_error(_req, exc: StorageError):
        return _error_response(400, "invalid", "invalid identifier")

    @app.exception_handler(SweepError)
    async def _sweep_error(_req, exc: SweepError):
        return _error_response(exc.status, exc.code, exc.message)

    @app.exception_handler(TaskError)
    async def _task_error(_req, exc: TaskError):
        return _error_response(exc.status, exc.code, exc.message)

    # ---- common helpers ---------------------------------------------------------------------------------
    async def read_json(request: Request, model: type[BaseModel], max_bytes: int) -> Any:
        cl = _content_length(request)
        if cl is not None and cl > max_bytes:
            raise err(413, "payload_too_large", "request body too large")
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
        except (RecursionError, ValueError):  # includes JSONDecodeError / UnicodeDecodeError / NaN / Infinity
            raise err(400, "invalid", "body is not valid JSON")
        try:
            return model.model_validate(data)
        except ValidationError as e:
            # Well-formed JSON that fails the schema (e.g. an unknown album kind) -> 422.
            fields = sorted({".".join(str(p) for p in x.get("loc", ())) for x in e.errors()})
            raise err(422, "invalid", "invalid fields: " + ", ".join(fields)[:500])
        except RecursionError:
            raise err(400, "invalid", "body nested too deeply")

    def require_id(value: str, what: str = "id") -> str:
        if not valid_id(value):
            raise err(400, "invalid", f"invalid {what}")
        return value

    def connector_online() -> bool:
        ts = db.kv_get("connector_last_heartbeat")
        return ts is not None and (now_ts() - float(ts)) <= s.connector_online_s

    async def require_room(extra: int = 0) -> None:
        if not await asyncio.to_thread(st.has_room, extra):
            raise err(507, "insufficient_storage", "hub disk space below the configured minimum")

    def auth(role: str | None):
        async def dep(request: Request) -> sqlite3.Row:
            h = request.headers.get("authorization", "")
            ip = request.client.host if request.client else "unknown"
            row = None
            th = None
            if h.lower().startswith("bearer ") and 0 < len(h) - 7 <= 256:
                th = hash_secret(h[7:].strip())
                row = db.one("SELECT * FROM clients WHERE token_hash=?", (th,))
            if row is None or th is None or not ct_equal(row["token_hash"], th) or row["revoked_at"]:
                # Failed auth: one bucket per (IP, presented-token prefix hash) so one broken client behind a shared
                # NAT/Twingate address cannot lock out the others, plus a larger per-IP bucket against spraying.
                w1 = authfail_rl.take(f"ip:{ip}:{(th or 'none')[:16]}")
                w2 = authfail_ip_rl.take("ip:" + ip)
                audit("auth_fail", row["id"] if row is not None else None, 401, ip=ip)
                if row is not None and row["revoked_at"]:
                    # A revoked device loses its private session and challenges at once (memory only).
                    if private_sessions.drop_client(row["id"]):
                        audit("private_session_close", row["id"], "dropped", private=True, reason="revoked")
                    private_challenges.drop_client(row["id"])
                if w1 > 0 or w2 > 0:
                    raise err(429, "rate_limited", "too many failed authentications", headers=_retry_after(max(w1, w2)))
                raise err(401, "unauthorized", "missing, invalid or revoked token")
            request.state.client_id = row["id"]
            if role is not None and row["role"] != role:
                audit("forbidden", row["id"], 403, role=row["role"])
                raise err(403, "forbidden", "endpoint not allowed for this role")
            # Token buckets keyed by the authenticated client (never by an unverified token).
            path = request.url.path
            if not is_streaming(request.method, path):
                if row["role"] == "connector":
                    bucket = connector_rl
                elif request.method in ("GET", "HEAD") and (_THUMB_GET.fullmatch(path)
                                                             or _PRIVATE_THUMB_GET.fullmatch(path)):
                    bucket = thumb_rl
                else:
                    bucket = general
                wait = bucket.take("c:" + row["id"])
                if wait > 0:
                    raise err(429, "rate_limited", "too many requests", headers=_retry_after(wait))
            now = now_ts()
            if now - last_seen_written.get(row["id"], 0) > 30:
                last_seen_written[row["id"]] = now
                db.run("UPDATE clients SET last_seen=? WHERE id=?", (utcnow(), row["id"]))
            return row
        return dep

    device_dep, connector_dep = auth("device"), auth("connector")
    any_role = Depends(auth(None))
    device = Depends(device_dep)
    connector = Depends(connector_dep)

    async def visual_device_dep(client: sqlite3.Row = Depends(device_dep)) -> sqlite3.Row:
        """Device role plus visibility expiry (docs/api-reference.md section 5b): visual/listing routes answer 423 until a final
        sweep has verified visibility within the policy window. Auth and role errors come first."""
        if vis.expired():
            raise err(423, "visibility_expired",
                      "hidden-asset visibility has not been verified within the policy window",
                      visibility=vis.status())
        return client

    visual = Depends(visual_device_dep)

    def get_asset(asset_id: str) -> sqlite3.Row:
        """The single lookup used by every route that names an asset (device and connector). A tombstoned id is
        `404` whether or not a row exists; the error never echoes the id."""
        require_id(asset_id, "asset id")
        if vis.is_tombstoned(asset_id):
            raise err(404, "not_found", "asset not found")
        row = db.one("SELECT * FROM assets WHERE id=?", (asset_id,))
        if row is None:
            raise err(404, "not_found", "asset not found")
        return row

    def still_visible(asset_id: str) -> bool:
        return (not vis.is_tombstoned(asset_id)
                and db.one("SELECT 1 FROM assets WHERE id=?", (asset_id,)) is not None)

    # Track 2 (docs/api-reference.md section 3a): Live Photo videos and non-default versions, cached as `library` task content.
    media = libmod.LibraryMedia(db, tq, s, err, connector_online, _file_response)
    app.state.library_media = media

    def gazetteer() -> placesmod.Gazetteer | None:
        return placesmod.get_gazetteer(places_dir)

    def upload_out(r: sqlite3.Row) -> dict:
        pid = r["photos_asset_id"]
        if pid and vis.is_tombstoned(pid):  # the imported asset was hidden since: never point at it
            pid = None
        return {"upload_id": r["id"], "state": r["state"], "received_bytes": r["received_bytes"],
                "size": r["size"], "photos_asset_id": pid, "error": r["error"],
                "icloud_state": "icloud_unknown", "updated_at": r["updated_at"]}

    def queue_bytes() -> int:
        # In-progress uploads count only the bytes actually received, so abandoned declarations reserve nothing.
        return int(db.one("SELECT COALESCE(SUM(CASE WHEN state='uploading' THEN received_bytes ELSE size END),0) "
                          "AS n FROM uploads WHERE file_deleted=0")["n"])

    def check_client_quota(cid: str, size: int, exclude_id: str | None = None) -> None:
        r = db.one("SELECT COUNT(*) AS n, COALESCE(SUM(size),0) AS b FROM uploads "
                   "WHERE client_id=? AND state='uploading' AND file_deleted=0 AND id IS NOT ?", (cid, exclude_id))
        if r["n"] >= s.max_open_uploads_per_client:
            raise err(409, "conflict", "too many open uploads for this client; finish or wait for expiry")
        if r["b"] + size > s.max_reserved_bytes_per_client:
            raise err(507, "insufficient_storage", "per-client reserved upload bytes would be exceeded")

    def create_job(c: sqlite3.Connection, kind: str, asset_id: str | None, upload_id: str | None,
                   watcher: str | None) -> str:
        jid = new_id()
        now = utcnow()
        c.execute("INSERT INTO jobs(id,kind,asset_id,upload_id,state,created_at,updated_at) VALUES(?,?,?,?,?,?,?)",
                  (jid, kind, asset_id, upload_id, "pending", now, now))
        if watcher:
            c.execute("INSERT OR IGNORE INTO job_watchers(job_id,client_id) VALUES(?,?)", (jid, watcher))
        return jid

    def requeue_expired() -> None:
        now = now_ts()
        with db.tx() as c:
            expired = c.execute("SELECT id,kind,upload_id FROM jobs WHERE state='running' AND lease_expires_at<?",
                                (now,)).fetchall()
            for j in expired:
                c.execute("UPDATE jobs SET state='pending', lease_expires_at=NULL, updated_at=? WHERE id=?",
                          (utcnow(), j["id"]))
                if j["kind"] == "import_upload":
                    c.execute("UPDATE uploads SET state='import_queued', updated_at=? WHERE id=? AND state='importing'",
                              (utcnow(), j["upload_id"]))
        for j in expired:
            audit("job_lease_expired", None, "pending", job_id=j["id"], kind=j["kind"])
        for t in tq.requeue_expired(now):
            audit("task_lease_expired", None, "pending", task_id=t["id"], kind=t["kind"])

    # ---- public -----------------------------------------------------------------------------------------
    @app.get("/healthz")
    async def healthz():
        return {"ok": True}

    @app.get("/api/v1/ca")
    async def get_ca():
        try:
            pem = tlsutil.ca_pem(s.tls_dir)
        except FileNotFoundError:
            raise err(503, "invalid", "TLS not initialised")
        return Response(pem, media_type="application/x-pem-file")

    @app.post("/api/v1/pair", status_code=201)
    async def pair(request: Request):
        ip = request.client.host if request.client else "unknown"
        wait = pair_rl.take("ip:" + ip)
        if wait <= 0:
            wait = pair_global_rl.take("global")  # independent of source IP
        if wait > 0:
            audit("pair_rate_limited", None, 429, ip=ip)
            raise err(429, "rate_limited", "too many pairing attempts", headers=_retry_after(wait))
        body: PairIn = await read_json(request, PairIn, s.max_json_pair_bytes)
        stepup_der = None
        if body.stepup_public_key is not None:
            # Validated before the code is consumed, so a bad key never burns a pairing code.
            try:
                stepup_der = parse_stepup_key(body.stepup_public_key)
            except Exception:
                raise err(400, "invalid", "stepup_public_key must be base64 SPKI DER of an EC P-256 key")
        private_der = None
        if body.private_gallery_public_key is not None:
            try:
                private_der = parse_stepup_key(body.private_gallery_public_key)
            except Exception:
                raise err(400, "invalid", "private_gallery_public_key must be base64 SPKI DER of an EC P-256 key")
            if stepup_der is not None and ct_equal(private_der.hex(), stepup_der.hex()):
                # The same key for both would hand the Hidden album the step-up key's device-credential path.
                raise err(400, "invalid", "private_gallery_public_key must differ from stepup_public_key")
        presented = hash_secret(normalize_pair_code(body.code))
        now = now_ts()
        match = None
        # Compare against every live code in constant time (no early exit on the hash lookup).
        for r in db.all("SELECT * FROM pair_codes WHERE used_at IS NULL AND expires_at>=?", (now,)):
            if ct_equal(r["code_hash"], presented) and match is None:
                match = r
        if match is None:
            audit("pair_fail", None, 401, ip=ip)
            raise err(401, "unauthorized", "wrong or expired pairing code")
        token = new_token()
        client_id = new_id()
        with db.tx() as c:
            n = c.execute("UPDATE pair_codes SET used_at=? WHERE code_hash=? AND used_at IS NULL",
                          (utcnow(), match["code_hash"])).rowcount
            if n != 1:
                raise err(401, "unauthorized", "wrong or expired pairing code")
            # The step-up key is stored for devices only and can never be changed afterwards (no route writes it).
            key_b64 = base64.b64encode(stepup_der).decode() if stepup_der and match["role"] == "device" else None
            c.execute("INSERT INTO clients(id,role,name,device_name,platform,app_version,token_hash,created_at,"
                      "stepup_public_key,paired_revoke_seq) VALUES(?,?,?,?,?,?,?,?,?,?)",
                      (client_id, match["role"], match["name"], body.client_name, body.platform, body.app_version,
                       hash_secret(token), utcnow(), key_b64, Visibility._revoke_seq(c)))
            # The Hidden album key: devices only, this one transaction only (no route writes it later).
            private_stored = private_der is not None and match["role"] == "device"
            if private_stored:
                private_keys.insert_at_pairing(c, client_id, private_der, utcnow())
        keys = [k for k, on in (("stepup_key", key_b64), ("private_key", private_stored)) if on]
        audit("pair_ok", client_id, 201, role=match["role"], ip=ip, reason="+".join(keys) or None)
        return JSONResponse({"client_id": client_id, "role": match["role"], "token": token}, status_code=201,
                            headers={"Cache-Control": "no-store"})

    # ---- identity / status ------------------------------------------------------------------------------
    @app.get("/api/v1/me")
    async def me(client=any_role):
        return {"client_id": client["id"], "role": client["role"], "name": client["name"],
                "created_at": client["created_at"]}

    def _modules_status(online: bool, lib_assets: int) -> dict:
        """photos keeps its fields; other modules merge the connector's latest report.

        source: "live" = served through the online connector; "cache" = served from hub-side data while the
        connector is offline or not serving it; "none" = not servable now.
        A non-photos module is `available` while it is live, or while the hub holds a synced cache for it
        (`HubModule.has_cache`, e.g. the Apple modules): then the tile stays visible when the Mac is offline."""
        last_index = db.kv_get("last_index_at")
        photos = {"browse": True, "original": True, "import": True,
                  "source": "live" if online else ("cache" if lib_assets else "none"),
                  "last_sync_at": last_index}
        out: dict[str, dict] = {"photos": photos}
        for mid in DEFAULT_MODULES:
            out[mid] = {"available": False, "source": "none", "last_sync_at": None}
        rows = db.all("SELECT key, value FROM kv WHERE substr(key,1,13)='module_state:' ORDER BY key")
        for r in rows:
            mid = r["key"][13:]
            try:
                stt = json.loads(r["value"])
            except ValueError:
                continue
            if mid == "photos":
                photos.update({"authorized": stt.get("authorized"), "reason": stt.get("reason"),
                               "version": stt.get("version")})
                continue
            live = online and bool(stt.get("available"))
            reason = stt.get("reason")
            if not online and stt.get("available"):
                reason = "connector_offline"
            out[mid] = {"available": live, "authorized": bool(stt.get("authorized")), "reason": reason,
                        "version": stt.get("version"), "source": "live" if live else "none",
                        "last_sync_at": db.kv_get(f"module_sync:{mid}")}
        for m in registry:
            if m.has_cache is None or out.get(m.id, {}).get("source") == "live":
                continue
            try:
                cached = bool(m.has_cache(db, s))
            except Exception:  # a broken module must not break /status; report it as not servable
                cached = False
            if cached:
                entry = out.setdefault(m.id, {"authorized": False, "version": None})
                entry.update({"available": True, "source": "cache",
                              "reason": "connector_offline" if not online else entry.get("reason"),
                              "last_sync_at": db.kv_get(f"module_sync:{m.id}")})
        # A module switched off on the hub is never shown as available, whatever the connector last reported (and
        # the connector's authorization state for it is not disclosed).
        for m in registry:
            if m.is_enabled is None:
                continue
            try:
                enabled = bool(m.is_enabled(s))
            except Exception:
                enabled = False
            if not enabled:
                out[m.id] = {"available": False, "authorized": False, "reason": "module_disabled", "version": None,
                             "source": "none", "last_sync_at": None}
        return out

    def _status_sync() -> dict:
        lib = db.one("SELECT COUNT(*) AS n, COALESCE(SUM(has_thumb),0) AS t, COALESCE(SUM(thumb_size),0) AS tb "
                     "FROM assets")
        albums = db.one("SELECT COUNT(*) AS n FROM albums")["n"]
        hb = db.kv_get("connector_last_heartbeat")
        online = connector_online()
        return {
            "hub_version": __version__,
            "server_time": utcnow(),
            "connector": {"online": online, "last_seen": _ts_to_rfc(hb),
                          "photos_authorized": db.kv_get("connector_photos_authorized") == "1",
                          "library_available": db.kv_get("connector_library_available") == "1"},
            "library": {"assets": lib["n"], "albums": albums, "thumbs_available": lib["t"],
                        "last_index_at": db.kv_get("last_index_at")},
            "storage": {"thumbs_bytes": lib["tb"], "preview_cache_bytes": st.cache_bytes("preview"),
                        "preview_cache_limit": s.preview_cache_limit_bytes,
                        "original_cache_bytes": st.cache_bytes("original"),
                        "original_cache_limit": s.original_cache_limit_bytes,
                        "backup_queue_bytes": queue_bytes(), "backup_queue_limit": s.backup_queue_limit_bytes,
                        "disk_free_bytes": st.disk_free()},
            "modules": _modules_status(online, lib["n"]),
            "visibility": vis.status(),
            # Counts only (never ids): the at-rest cleanup queue for hidden assets.
            "purge_queue": {k: v for k, v in vis.purge_queue_stats().items() if k != "over_1h"},
            "api_features": api_features(s),  # docs/api-reference.md section 10
        }

    @app.get("/api/v1/status")
    async def status(client=any_role):
        return await asyncio.to_thread(_status_sync)

    # ---- visibility (device), docs/api-reference.md section 5b ---------------------------------------------------------
    @app.get("/api/v1/visibility")
    async def visibility_state(client=device):
        # stepup_key_sha256: SHA-256 (hex) of THIS device's registered step-up key (SPKI DER), or null. Lets the phone
        # prove its Keystore key is the one the hub verifies against. A digest of a public key: never secret.
        key = client["stepup_public_key"]
        try:
            digest = hashlib.sha256(base64.b64decode(key, validate=True)).hexdigest() if key else None
        except ValueError:  # unreadable stored value (corruption only): report no key; verify_stepup also fails closed
            digest = None
        return {**vis.state(), "stepup_key_sha256": digest}

    # Step-up challenges: process memory only (a restart simply invalidates them). nonce -> (client_id, expires_at).
    nonces: dict[str, tuple[str, float]] = {}

    def _prune_nonces(now: float) -> None:
        for k in [k for k, (_, exp) in nonces.items() if exp <= now]:
            nonces.pop(k, None)

    @app.post("/api/v1/visibility/challenge")
    async def visibility_challenge(client=device):
        now = vismod._now()
        _prune_nonces(now)
        mine = sorted((exp, k) for k, (cid, exp) in nonces.items() if cid == client["id"])
        # Keep the newest STEPUP_MAX_NONCES_PER_CLIENT. The oldest is evicted for a new one, unless it is younger than
        # STEPUP_MIN_EVICT_AGE_S: then 429, so a burst cannot flush a challenge the app is still signing.
        excess = mine[:max(0, len(mine) - STEPUP_MAX_NONCES_PER_CLIENT + 1)]
        for exp, k in excess:
            age = now - (exp - STEPUP_NONCE_TTL_S)
            if age < STEPUP_MIN_EVICT_AGE_S:
                raise err(429, "rate_limited", "too many outstanding challenges",
                          headers=_retry_after(STEPUP_MIN_EVICT_AGE_S - age))
        for _, k in excess:
            nonces.pop(k, None)
        nonce = base64.urlsafe_b64encode(os.urandom(32)).rstrip(b"=").decode()
        nonces[nonce] = (client["id"], now + STEPUP_NONCE_TTL_S)
        return JSONResponse({"nonce": nonce, "expires_at": _ts_to_rfc(now + STEPUP_NONCE_TTL_S)},
                            headers={"Cache-Control": "no-store"})

    @app.put("/api/v1/visibility/policy")
    async def visibility_policy(request: Request, client=device):
        body: PolicyIn = await read_json(request, PolicyIn, s.max_json_small_bytes)
        if vis.is_relaxation(body.policy):
            if body.policy == "extended" and not body.extended_consent:
                raise err(422, "consent_required", "the extended policy requires extended_consent: true")
            key = client["stepup_public_key"]
            if not key or not body.nonce or not body.signature:
                audit("visibility_stepup", client["id"], 403, reason="stepup_required", policy_to=body.policy)
                raise err(403, "stepup_required", "relaxing the policy requires a Keystore step-up signature "
                                                  "(a device paired with stepup_public_key, a challenge nonce and a "
                                                  "signature)")
            entry = nonces.pop(body.nonce, None) if _NONCE_RE.fullmatch(body.nonce) else None  # single use
            ok = (entry is not None and entry[0] == client["id"] and entry[1] > vismod._now()
                  and verify_stepup(key, body.policy, body.nonce, body.signature))
            if not ok:
                audit("visibility_stepup", client["id"], 403, reason="stepup_failed", policy_to=body.policy)
                raise err(403, "stepup_failed", "step-up verification failed; request a new challenge")
        old, new, relaxed = vis.set_policy(body.policy, body.extended_consent)
        audit("visibility_policy", client["id"], 200, policy_from=old, policy_to=new,
              reason="relaxed_verification_cleared" if relaxed else None)
        if relaxed:  # verified_at was cleared: private sessions end now (docs/api-reference.md section 5a)
            drop_private_sessions("policy_relaxed")
        return vis.state()

    # Registered before /api/v1/assets/{asset_id} so "revoked" is never taken for an asset id. Not gated by expiry:
    # devices need it most while expired, to purge. A device only sees ids revoked after it paired.
    @app.get("/api/v1/assets/revoked")
    async def assets_revoked(client=device, since: int = Query(0, ge=0, le=MAX_INT),
                             limit: int = Query(1000, ge=1, le=5000)):
        floor = client["paired_revoke_seq"] or 0
        return await asyncio.to_thread(vis.revoked, since, limit, floor)

    # ---- photos (device) --------------------------------------------------------------------------------

    def _anchored_page(sql: str, where: list[str], params: list[Any], limit: int,
                       start_at: str | None, after: str | None) -> dict:
        """One page of the list anchored at `start_at` (items older than it) or `after` (items just newer than a
        cursor), in the list's order `created_at DESC, id DESC`. `where`/`params` hold the filter, album and month
        terms (always including the tombstone exclusion), so an anchored list is exactly a slice of the plain list."""
        def query(extra: list[str], extra_params: list[Any], order: str, n: int) -> list:
            terms = where + extra
            q = sql + (" WHERE " + " AND ".join(terms) if terms else "") + f" ORDER BY {order} LIMIT ?"
            return db.all(q, params + extra_params + [n])

        desc, asc = "a.created_at DESC, a.id DESC", "a.created_at ASC, a.id ASC"
        if start_at:
            s = _norm_created(start_at)
            rows = query(["a.created_at<?"], [s], desc, limit + 1)
            more_older = len(rows) > limit
            rows = rows[:limit]
            if rows:
                # Newer items exist if anything sorts before the first row (sargable, uses the list index).
                newer = query(["a.created_at>=? AND (a.created_at>? OR a.id>?)"],
                              [rows[0]["created_at"], rows[0]["created_at"], rows[0]["id"]], asc, 1)
                return {"items": [_summary(r) for r in rows],
                        "next_cursor": _encode_cursor(rows[-1]["created_at"], rows[-1]["id"]) if more_older else None,
                        "prev_cursor": _encode_cursor(rows[0]["created_at"], rows[0]["id"]) if newer else None}
            # Nothing is older than start_at: land on the oldest items instead, so a jump below the oldest photo
            # still shows it (the page then continues upwards only).
            rows = query([], [], asc, limit + 1)
        else:
            c_created, c_id = _decode_cursor(after)
            rows = query(["a.created_at>=? AND (a.created_at>? OR a.id>?)"], [c_created, c_created, c_id], asc,
                         limit + 1)
        more_newer = len(rows) > limit
        rows = list(reversed(rows[:limit]))
        return {"items": [_summary(r) for r in rows], "next_cursor": None,
                "prev_cursor": _encode_cursor(rows[0]["created_at"], rows[0]["id"]) if more_newer and rows else None}

    @app.get("/api/v1/assets")
    async def list_assets(client=visual, cursor: str | None = None, limit: int = Query(200, ge=1, le=500),
                          filter: Literal["all", "favorites", "videos", "screenshots", "selfies", "raw", "live",
                                          "recent", "panoramas", "portrait", "hdr", "slomo", "timelapse",
                                          "cinematic", "screen_recordings", "animated", "spatial", "long_exposures",
                                          "bursts"] = "all",
                          album_id: str | None = None, year: int | None = Query(None, ge=1800, le=2200),
                          month: int | None = Query(None, ge=1, le=12),
                          burst_id: str | None = Query(None, max_length=128),
                          start_at: str | None = Query(None, max_length=40),
                          after: str | None = Query(None, max_length=256)):
        sql = f"SELECT {SUMMARY_COLS} FROM assets a"
        params: list[Any] = []
        where: list[str] = [not_tombstoned("a.id")]
        if album_id:
            require_id(album_id, "album id")
            sql += " JOIN album_members m ON m.asset_id=a.id AND m.album_id=?"
            params.append(album_id)
        if burst_id is not None:
            if not libmod.TOKEN_RE.fullmatch(burst_id):
                raise err(400, "invalid", "invalid burst id")
            where.append("a.burst_id=?")
            params.append(burst_id)
        if filter == "favorites":
            where.append("a.favorite=1")
        elif filter == "videos":
            where.append("a.media_type='video'")
        elif filter == "bursts":
            where.append("a.represents_burst=1")
        elif filter in FILTER_BITS:
            where.append("(a.subtype_mask & ?)!=0")
            params.append(FILTER_BITS[filter])
        elif filter == "recent":
            where.append("a.created_at>=?")
            params.append(iso_seconds(datetime.now(timezone.utc) - timedelta(days=30)))
        if month is not None and year is None:
            raise err(400, "invalid", "month requires year")
        if year is not None:
            if month is None:
                lo, hi = f"{year:04d}-01-01T00:00:00Z", f"{year + 1:04d}-01-01T00:00:00Z"
            else:
                ny, nm = (year + 1, 1) if month == 12 else (year, month + 1)
                lo, hi = f"{year:04d}-{month:02d}-01T00:00:00Z", f"{ny:04d}-{nm:02d}-01T00:00:00Z"
            where.append("a.created_at>=? AND a.created_at<?")
            params += [lo, hi]
        # Timeline navigation (docs/api-reference.md §3): `start_at` lists the items older than an instant, `after` the items just
        # newer than a `prev_cursor`. Both answer `prev_cursor` while newer items exist. Mutually exclusive with
        # `cursor` and with each other.
        if sum(1 for v in (cursor, start_at, after) if v) > 1:
            raise err(400, "invalid", "cursor, start_at and after are mutually exclusive")
        if start_at or after:
            return await asyncio.to_thread(_anchored_page, sql, where, params, limit, start_at, after)
        if cursor:
            c_created, c_id = _decode_cursor(cursor)
            # The leading `created_at<=?` is sargable, so SQLite seeks the (created_at DESC, id DESC) index to
            # the cursor instead of scanning from the top; the OR term applies the exact tie-break.
            where.append("a.created_at<=? AND (a.created_at<? OR a.id<?)")
            params += [c_created, c_created, c_id]
        if where:
            sql += " WHERE " + " AND ".join(where)
        sql += " ORDER BY a.created_at DESC, a.id DESC LIMIT ?"
        params.append(limit + 1)
        rows = await asyncio.to_thread(db.all, sql, params)
        more = len(rows) > limit
        rows = rows[:limit]
        nxt = _encode_cursor(rows[-1]["created_at"], rows[-1]["id"]) if more and rows else None
        return {"items": [_summary(r) for r in rows], "next_cursor": nxt}

    @app.get("/api/v1/assets/summary/by-month")
    async def by_month(client=visual):
        # The cache key includes the tombstone set's state, so a cached cover/count can never outlive a tombstone,
        # however it was created.
        t = db.one("SELECT COUNT(*) AS n, COALESCE(MAX(revoke_seq),0) AS s, COALESCE(MAX(generation),0) AS g "
                   "FROM hidden_tombstones")
        key = (gen["index"], t["n"], t["s"], t["g"])
        if month_cache["gen"] != key:
            g = key
            rows = await asyncio.to_thread(
                db.all, "SELECT substr(a.created_at,1,7) AS ym, COUNT(*) AS n, a.id AS id, MAX(a.created_at) AS mx "
                        f"FROM assets a WHERE {not_tombstoned('a.id')} GROUP BY ym ORDER BY ym DESC")
            month_cache["value"] = [{"year": int(r["ym"][:4]), "month": int(r["ym"][5:7]), "count": r["n"],
                                     "cover_id": r["id"]} for r in rows]
            month_cache["gen"] = g
        return {"months": month_cache["value"]}

    @app.get("/api/v1/assets/{asset_id}")
    async def asset_detail(asset_id: str, client=visual):
        r = get_asset(asset_id)
        out = _summary(r)
        albums = [x["album_id"] for x in db.all("SELECT album_id FROM album_members WHERE asset_id=?", (asset_id,))]
        out.update({
            "filename": r["filename"], "uti": r["uti"], "file_size": r["file_size"],
            "exif": json.loads(r["exif"]) if r["exif"] else None,
            "location": {"lat": r["lat"], "lon": r["lon"]} if r["lat"] is not None and r["lon"] is not None else None,
            "album_ids": albums,
        })
        gz = await asyncio.to_thread(gazetteer) if r["lat"] is not None else None
        out.update(libmod.detail_extra(r, gz))  # docs/api-reference.md section 3a
        return out

    @app.get("/api/v1/assets/{asset_id}/thumb")
    async def asset_thumb(asset_id: str, request: Request, client=visual):
        r = get_asset(asset_id)
        path = st.thumb_path(asset_id)
        if not r["has_thumb"] or not path.exists():
            raise err(404, "not_found", "thumbnail not yet indexed")
        etag = f'"{r["thumb_etag"]}"'
        # no-cache: the client revalidates with the ETag every time, so a hidden asset's 404 is seen at once.
        headers = {"ETag": etag, "Cache-Control": "private, no-cache"}
        if request.headers.get("if-none-match") == etag:
            return Response(status_code=304, headers=headers)
        return FileResponse(path, media_type="image/jpeg", headers=headers)

    async def serve_or_fetch(kind: str, asset_id: str, request: Request, client_id: str,
                             version: str | None = None) -> Response:
        get_asset(asset_id)
        hit = st.cache_get(kind, asset_id)
        if hit is not None:
            row, path = hit
            headers = {"X-Content-SHA256": row["sha256"], "ETag": f'"{row["sha256"]}"',
                       "Cache-Control": "private, no-cache",
                       # The version this cache holds (docs/api-reference.md section 3a): previews current, originals original,
                       # unless the caller established that both are the same file.
                       "X-Version": version or ("current" if kind == "preview" else "original")}
            ctype = "image/jpeg"
            if kind == "original":
                fname = row["filename"] or f"{asset_id}"
                headers["Content-Disposition"] = f"attachment; filename*=UTF-8''{quote(fname, safe='')}"
                ctype = media_mime(row["content_type"])
            return _file_response(path, row["size"], ctype, request, headers)
        if not connector_online():
            raise err(503, "connector_offline", "the Mac connector is offline")
        jkind = "fetch_preview" if kind == "preview" else "fetch_original"
        with db.tx() as c:
            j = c.execute("SELECT id FROM jobs WHERE kind=? AND asset_id=? AND state IN ('pending','running') "
                          "ORDER BY created_at DESC LIMIT 1", (jkind, asset_id)).fetchone()
            if j:
                jid = j["id"]
                c.execute("INSERT OR IGNORE INTO job_watchers(job_id,client_id) VALUES(?,?)", (jid, client_id))
            else:
                jid = create_job(c, jkind, asset_id, None, client_id)
        return JSONResponse({"job_id": jid, "retry_after_s": s.preview_retry_after_s}, status_code=202,
                            headers={"Retry-After": str(s.preview_retry_after_s)})

    @app.get("/api/v1/assets/{asset_id}/preview")
    async def asset_preview(asset_id: str, request: Request, client=visual,
                            version: Literal["current", "original"] = "current"):
        if version == "original":  # docs/api-reference.md section 3a
            r = get_asset(asset_id)
            if r["has_adjustments"] != 0:  # edited, or not known to be unedited: the cached preview is not it
                return await media.serve(r, libmod.ACTION_VARIANT, {"variant": libmod.VARIANT_PREVIEW_ORIGINAL},
                                         request, client["id"], "original")
            return await serve_or_fetch("preview", asset_id, request, client["id"], version="original")
        return await serve_or_fetch("preview", asset_id, request, client["id"])

    @app.get("/api/v1/assets/{asset_id}/original")
    async def asset_original(asset_id: str, request: Request, client=visual,
                             version: Literal["current", "original"] = "original"):
        if version == "current":  # docs/api-reference.md section 3a: the full-size edited render ("Share as shown")
            r = get_asset(asset_id)
            if r["has_adjustments"] != 0:
                return await media.serve(r, libmod.ACTION_VARIANT, {"variant": libmod.VARIANT_ORIGINAL_CURRENT},
                                         request, client["id"], "current", attachment=True)
            return await serve_or_fetch("original", asset_id, request, client["id"], version="current")
        return await serve_or_fetch("original", asset_id, request, client["id"])

    @app.get("/api/v1/albums")
    async def albums(client=visual, kind: Literal["album", "folder", "shared", "smart"] | None = None):
        # Counts skip tombstoned members; a tombstoned cover id is never returned.
        kind_sql, kind_params = "", []
        if kind == "smart":
            kind_sql = "AND (al.kind='smart' OR al.kind LIKE 'smart:%') "
        elif kind is not None:
            kind_sql, kind_params = "AND al.kind=? ", [kind]
        rows = await asyncio.to_thread(
            db.all, "SELECT al.id, al.title, al.kind, al.parent_id, "
                    f"CASE WHEN {not_tombstoned('al.cover_id')} THEN al.cover_id END AS cover_id, "
                    "(SELECT COUNT(*) FROM album_members m JOIN assets a ON a.id=m.asset_id "
                    f"WHERE m.album_id=al.id AND {not_tombstoned('a.id')}) AS cnt "
                    "FROM albums al "
                    # Albums emptied by a hide, or whose remaining members are all tombstoned, are not shown.
                    "WHERE NOT EXISTS (SELECT 1 FROM hidden_albums h WHERE h.album_id=al.id) "
                    "AND NOT (EXISTS (SELECT 1 FROM album_members m WHERE m.album_id=al.id) AND NOT EXISTS ("
                    f"SELECT 1 FROM album_members m WHERE m.album_id=al.id AND {not_tombstoned('m.asset_id')})) "
                    + kind_sql + "ORDER BY al.title COLLATE NOCASE, al.id", kind_params)
        out = []
        for r in rows:
            k, smart_type = libmod.album_kind(r["kind"])
            out.append({"id": r["id"], "title": r["title"], "kind": k, "smart_type": smart_type,
                        "parent_id": r["parent_id"], "count": r["cnt"], "cover_id": r["cover_id"]})
        return {"albums": out}

    @app.get("/api/v1/jobs/{job_id}")
    async def job_status(job_id: str, client=device):
        require_id(job_id, "job id")
        # Scoped to clients that requested the job; connector-supplied error text is never echoed.
        r = db.one("SELECT j.state FROM jobs j JOIN job_watchers w ON w.job_id=j.id AND w.client_id=? "
                   "WHERE j.id=?", (client["id"], job_id))
        if r is None:
            raise err(404, "not_found", "job not found")
        return {"state": r["state"], "error": "job_failed" if r["state"] == "failed" else None}

    @app.get("/api/v1/tasks/{task_id}")
    async def task_status(task_id: str, client=device):
        # docs/api-reference.md section 5c. Scoped like job status (the creating client only); connector-supplied error text and
        # results are never echoed; a task that references a tombstoned asset is 404 for everyone. Invariant: this route
        # is not behind the expiry gate, so it must never return a task's result or content (TaskQueue.status_for).
        out = tq.status_for(client["id"], task_id)
        if out is None:
            raise err(404, "not_found", "task not found")
        return out

    # ---- private gallery v2 (device), docs/api-reference.md section 5a: step-up sessions + live in-memory relay ---------
    # Nothing here may touch SQLite (except reading the client row and the connector heartbeat), files or logs.
    # Error messages never echo a private id, offset, range, token or connector-supplied text. These routes are
    # separate from, and never relax, the ordinary routes and their tombstone protections (section 5b).
    def client_addr(request: Request) -> str:
        return request.client.host if request.client else "unknown"

    def private_gate() -> None:
        """Deny-by-default checks shared by session opening and every content request. Visibility that is not
        verified within the policy window, or an offline connector, ends every private session."""
        if vis.expired():
            drop_private_sessions("visibility")
            raise err(423, "visibility_expired",
                      "hidden-asset visibility has not been verified within the policy window")
        if not connector_online():
            drop_private_sessions("connector_offline")
            raise err(503, "connector_offline", "the Mac connector is offline")

    async def private_session_dep(request: Request, client: sqlite3.Row = Depends(device_dep)) -> sqlite3.Row:
        """Second factor of every private content request: a live private session of THIS device, presented from
        the address that opened it. Auth and role errors come first (device_dep)."""
        token = request.headers.get(PRIVATE_SESSION_HEADER)
        try:
            private_sessions.check(token, client["id"], client_addr(request))
            request.state.private_session = (token, client["id"], client_addr(request))
        except SessionInvalid as e:
            if e.reason in ("idle", "expired", "mismatch"):
                audit("private_session_close", client["id"], "dropped", private=True, reason=e.reason)
            audit("private_session_deny", client["id"], 401, private=True, reason=e.reason)
            code = "private_session_required" if e.reason == "required" else "private_session_invalid"
            raise err(401, code, "a private session opened with a biometric step-up is required")
        private_gate()
        return client

    private_client = Depends(private_session_dep)

    def private_query_int(request: Request, name: str, default: int, lo: int, hi: int) -> int:
        vals = request.query_params.getlist(name)
        if not vals:
            return default
        if len(vals) != 1 or not _PRIVATE_NUM.fullmatch(vals[0]):
            raise err(400, "invalid", f"invalid {name}")
        v = int(vals[0])
        if not lo <= v <= hi:
            raise err(400, "invalid", f"invalid {name}")
        return v

    def require_private_id(value: str) -> str:
        if not isinstance(value, str) or not PRIVATE_ID_RE.fullmatch(value):
            raise err(400, "invalid", "invalid private id")
        return value

    async def private_relay_outcome(request: Request, kind: str, private_id: str | None = None,
                                    offset: int | None = None, limit: int | None = None,
                                    range_start: int | None = None, range_length: int | None = None) -> Outcome:
        if private_id is not None and s.private_scope == "synthetic" and not synthetic_ids.allowed(private_id):
            # Defence in depth: under `synthetic` only ids the connector recently listed as synthetic are relayed.
            raise err(404, "not_found", "private asset not found")
        try:
            job = relay.submit(kind, private_id, offset, limit, range_start=range_start, range_length=range_length,
                               scope=s.private_scope)
        except RelayBusy:
            raise err(503, "busy", "too many private requests in flight", headers=_retry_after(1))
        try:
            outcome = await relay.wait(job)
        finally:
            relay.discard(job)
        if outcome.status == "timeout":
            raise err(504, "timeout", "the Mac connector did not answer in time")
        if outcome.status == "busy":
            # The Mac's bounded private job queue was full: retryable, unlike a generic connector failure.
            raise err(503, "busy", "too many private requests in flight", headers=_retry_after(1))
        if outcome.status != "ok" or outcome.body is None:
            raise err(502, "private_unavailable", "private content is not available")
        # Re-checked after the wait: if the session closed or expired, visibility lapsed or the Mac went away
        # meanwhile, the bytes are dropped.
        try:
            token, cid, addr = request.state.private_session
            if not private_sessions.alive(token, cid, addr):
                raise err(401, "private_session_invalid", "a private session opened with a biometric step-up is "
                                                          "required")
            private_gate()
        except ApiError:
            outcome.body = None
            raise
        return outcome

    async def private_relay_request(request: Request, kind: str, private_id: str | None = None,
                                    offset: int | None = None, limit: int | None = None) -> Response:
        outcome = await private_relay_outcome(request, kind, private_id, offset, limit)
        body, ctype = outcome.body, outcome.content_type
        outcome.body = None  # the response holds the only remaining reference; discarded once sent
        return Response(content=body, media_type=ctype, headers=dict(PRIVATE_HEADERS))

    def parse_private_range(value: str | None) -> tuple[int, int | None]:
        if value is None:
            return 0, None
        m = _PRIVATE_RANGE.fullmatch(value.strip())
        if m is None:
            raise err(400, "invalid", "Range must be a single bytes=<start>-[<end>] range")
        start = int(m.group(1))
        end = int(m.group(2)) if m.group(2) is not None else None
        if start > MAX_INT or (end is not None and (end < start or end > MAX_INT)):
            raise err(400, "invalid", "invalid Range")
        return start, end

    # Private routes live on their own router, mounted only when CB_PRIVATE_GALLERY_ENABLED is true and
    # CB_PRIVATE_SCOPE is synthetic|all. Otherwise they do not exist: every private path is a plain 404.
    private_router = APIRouter()

    # The Hidden album accepts ONLY the biometric-only key registered at pairing (private_keys.py); the section 5b
    # step-up key, which also accepts the device credential, is never used here (docs/architecture.md section 8 #1).
    def require_private_key(client: sqlite3.Row) -> str:
        key = private_keys.key_for(db, client["id"])
        if not key:
            audit("private_session_deny", client["id"], 403, private=True, reason="private_key_required")
            raise err(403, "private_key_required",
                      "this device has no Hidden album key; pair CloudBridge Beta again to use the Hidden album")
        return key

    @private_router.post("/api/v1/private/challenge")
    async def private_challenge(client=device):
        require_private_key(client)
        try:
            nonce, ttl = private_challenges.issue(client["id"])
        except TooManyChallenges as e:
            raise err(429, "rate_limited", "too many outstanding challenges", headers=_retry_after(e.retry_after))
        return JSONResponse({"nonce": nonce, "expires_at": _ts_to_rfc(time.time() + ttl)})

    @private_router.post("/api/v1/private/session", status_code=201)
    async def private_session_open(request: Request, client=device):
        body: PrivateSessionIn = await read_json(request, PrivateSessionIn, s.max_json_small_bytes)
        key = require_private_key(client)
        # The nonce is consumed by this attempt whatever the outcome (single use).
        ok = (private_challenges.consume(body.nonce, client["id"])
              and verify_stepup_message(key, private_signed_message(client["id"], body.nonce), body.signature))
        if not ok:
            audit("private_session_deny", client["id"], 403, private=True, reason="stepup_failed")
            raise err(403, "stepup_failed", "step-up verification failed; request a new challenge")
        try:
            private_gate()
        except ApiError as e:
            audit("private_session_deny", client["id"], e.status, private=True, reason=e.code)
            raise
        token, sess, closed = private_sessions.open(client["id"], client_addr(request))
        for cid, reason in closed:
            audit("private_session_close", cid, "dropped", private=True, reason=reason)
        audit("private_session_open", client["id"], 201, private=True, reason=s.private_scope)
        t = private_sessions.times(sess)
        return JSONResponse({"session": token, "scope": s.private_scope, "idle_timeout_s": s.private_idle_s,
                             "idle_expires_at": _ts_to_rfc(t["idle_expires_at"]),
                             "expires_at": _ts_to_rfc(t["expires_at"])}, status_code=201)

    @private_router.delete("/api/v1/private/session", status_code=204)
    async def private_session_close(request: Request, client=device):
        if private_sessions.close(request.headers.get(PRIVATE_SESSION_HEADER), client["id"]):
            audit("private_session_close", client["id"], 204, private=True, reason="client")
        return Response(status_code=204)

    @private_router.get("/api/v1/private/assets")
    async def private_assets(request: Request, client=private_client):
        offset = private_query_int(request, "offset", 0, 0, 999_999_999)
        limit = private_query_int(request, "limit", 200, 1, 500)
        return await private_relay_request(request, "private.list", offset=offset, limit=limit)

    @private_router.get("/api/v1/private/assets/{private_id}/thumb")
    async def private_thumb(private_id: str, request: Request, client=private_client):
        return await private_relay_request(request, "private.thumb", private_id=require_private_id(private_id))

    @private_router.get("/api/v1/private/assets/{private_id}/preview")
    async def private_preview(private_id: str, request: Request, client=private_client):
        return await private_relay_request(request, "private.preview", private_id=require_private_id(private_id))

    @private_router.get("/api/v1/private/assets/{private_id}/original")
    async def private_original(private_id: str, request: Request, client=private_client):
        pid = require_private_id(private_id)
        start, end = parse_private_range(request.headers.get("range"))
        length = s.private_chunk if end is None else min(end - start + 1, s.private_chunk)
        outcome = await private_relay_outcome(request, "private.original", private_id=pid, range_start=start,
                                              range_length=length)
        body, ctype, total = outcome.body, outcome.content_type, outcome.total
        outcome.body = None
        if total is None or ctype not in _PRIVATE_ORIGINAL_CTYPES:  # validated on the connector PUT; defensive
            raise err(502, "private_unavailable", "private content is not available")
        headers = {**PRIVATE_HEADERS, "Accept-Ranges": "bytes", "X-Private-Media": _PRIVATE_ORIGINAL_CTYPES[ctype]}
        if start >= total:
            return Response(status_code=416, headers={**headers, "Content-Range": f"bytes */{total}"})
        headers["Content-Range"] = f"bytes {start}-{start + len(body) - 1}/{total}"
        return Response(content=body, status_code=206, media_type=ctype, headers=headers)

    # ---- uploads (device) -------------------------------------------------------------------------------
    @app.post("/api/v1/uploads")
    async def create_upload(request: Request, client=device):
        body: UploadIn = await read_json(request, UploadIn, s.max_json_small_bytes)
        sha = body.sha256.lower()
        if not valid_sha256(sha):
            raise err(400, "invalid", "sha256 must be 64 hex characters")
        if body.mime is not None and not valid_mime(body.mime):
            raise err(400, "invalid", "bad mime")
        captured = None
        if body.captured_at:
            try:
                captured = _fmt(parse_rfc3339(body.captured_at))
            except (ValueError, OverflowError):
                raise err(400, "invalid", "captured_at is not RFC 3339")
        cid = client["id"]
        existing = db.one("SELECT * FROM uploads WHERE client_id=? AND sha256=?", (cid, sha))
        if existing is not None:
            if existing["state"] == "failed":
                # Retry of a failed upload: re-queue the import if the verified file is still here,
                # otherwise restart the transfer from zero. Same upload_id either way.
                async with lock_for(existing["id"]):
                    bin_path = st.backup_bin(cid, existing["id"])
                    if not existing["file_deleted"] and bin_path.exists():
                        with db.tx() as c:
                            c.execute("UPDATE uploads SET state='import_queued', error=NULL, updated_at=? WHERE id=?",
                                      (utcnow(), existing["id"]))
                            create_job(c, "import_upload", None, existing["id"], cid)
                    else:
                        check_client_quota(cid, existing["size"], exclude_id=existing["id"])
                        if queue_bytes() + existing["size"] > s.backup_queue_limit_bytes:
                            raise err(507, "insufficient_storage", "backup queue limit would be exceeded")
                        await require_room(existing["size"])
                        db.run("UPDATE uploads SET state='uploading', received_bytes=0, error=NULL, file_deleted=0, "
                               "updated_at=? WHERE id=?", (utcnow(), existing["id"]))
                existing = db.one("SELECT * FROM uploads WHERE id=?", (existing["id"],))
            audit("upload_repeat", cid, 200, upload_id=existing["id"])
            return JSONResponse(upload_out(existing), status_code=200)
        if body.size > s.max_upload_bytes:
            raise err(413, "payload_too_large", "file exceeds the maximum upload size")
        check_client_quota(cid, body.size)
        if queue_bytes() + body.size > s.backup_queue_limit_bytes:
            raise err(507, "insufficient_storage", "backup queue limit would be exceeded")
        await require_room(body.size)
        uid = new_id()
        now = utcnow()
        (s.backup_dir / cid).mkdir(mode=0o700, exist_ok=True)
        try:
            with db.tx() as c:
                c.execute("INSERT INTO uploads(id,client_id,sha256,size,filename,mime,captured_at,media_type,"
                          "device_media_id,state,received_bytes,created_at,updated_at) "
                          "VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)",
                          (uid, cid, sha, body.size, body.filename, body.mime, captured, body.media_type,
                           body.device_media_id, "uploading", 0, now, now))
        except sqlite3.IntegrityError:
            row = db.one("SELECT * FROM uploads WHERE client_id=? AND sha256=?", (cid, sha))
            return JSONResponse(upload_out(row), status_code=200)
        audit("upload_created", cid, 201, upload_id=uid)
        return JSONResponse(upload_out(db.one("SELECT * FROM uploads WHERE id=?", (uid,))), status_code=201)

    def own_upload(cid: str, upload_id: str) -> sqlite3.Row:
        require_id(upload_id, "upload id")
        r = db.one("SELECT * FROM uploads WHERE id=? AND client_id=?", (upload_id, cid))
        if r is None:
            raise err(404, "not_found", "upload not found")
        return r

    @app.put("/api/v1/uploads/{upload_id}/chunk")
    async def put_chunk(upload_id: str, request: Request, offset: int = Query(..., ge=0, le=MAX_INT),
                        client=device):
        cid = client["id"]
        own_upload(cid, upload_id)
        expected = (request.headers.get("x-chunk-sha256") or "").lower()
        if not valid_sha256(expected):
            raise err(400, "invalid", "X-Chunk-SHA256 header required (64 hex)")
        cl = _content_length(request)
        if cl is not None and cl > s.max_chunk_bytes:
            raise err(413, "payload_too_large", "chunk exceeds 8 MiB")
        async with lock_for(upload_id):
            r = own_upload(cid, upload_id)
            if r["state"] != "uploading":
                raise err(409, "conflict", f"upload is {r['state']}", received_bytes=r["received_bytes"])
            if offset != r["received_bytes"]:
                raise err(409, "conflict", "offset does not match received_bytes", received_bytes=r["received_bytes"])
            if cl is not None and offset + cl > r["size"]:
                raise err(400, "invalid", "chunk exceeds declared file size")
            want = cl or s.max_chunk_bytes
            if queue_bytes() + want > s.backup_queue_limit_bytes:
                raise err(507, "insufficient_storage", "backup queue limit would be exceeded")
            await require_room(want)
            path = st.backup_part(cid, upload_id)
            path.parent.mkdir(mode=0o700, exist_ok=True)
            fd = os.open(path, os.O_WRONLY | os.O_CREAT, 0o600)
            h = hashlib.sha256()
            n = 0
            buf = bytearray()
            committed = False
            try:
                os.lseek(fd, offset, os.SEEK_SET)
                async for chunk in request.stream():
                    if not chunk:
                        continue
                    n += len(chunk)
                    if n > s.max_chunk_bytes:
                        raise err(413, "payload_too_large", "chunk exceeds 8 MiB")
                    if offset + n > r["size"]:
                        raise err(400, "invalid", "chunk exceeds declared file size")
                    h.update(chunk)
                    buf += chunk
                    if len(buf) >= WRITE_BUF:
                        await asyncio.to_thread(_write_all, fd, bytes(buf))
                        buf.clear()
                if buf:
                    await asyncio.to_thread(_write_all, fd, bytes(buf))
                if n == 0:
                    raise err(400, "invalid", "empty chunk")
                if not ct_equal(h.hexdigest(), expected):
                    audit("chunk_sha256_mismatch", cid, 400, upload_id=upload_id)
                    raise err(400, "invalid", "chunk_sha256_mismatch", received_bytes=offset)
                committed = True  # durability: one fsync at /complete, not per chunk
            except ClientDisconnect:
                raise err(400, "invalid", "client disconnected", received_bytes=offset)
            finally:
                if not committed:
                    os.ftruncate(fd, offset)
                os.close(fd)
            received = offset + n
            # The record stays 'uploading' until /complete, which moves it through 'uploaded' to verification.
            n_upd = db.run("UPDATE uploads SET received_bytes=?, updated_at=? WHERE id=? AND state='uploading'",
                           (received, utcnow(), upload_id))
            if not n_upd:
                raise err(409, "conflict", "upload is no longer in progress")
            return {"received_bytes": received}

    def _fsync_and_hash(path: Path) -> str:
        fd = os.open(path, os.O_RDONLY)
        try:
            os.fsync(fd)
        finally:
            os.close(fd)
        return sha256_file(path)

    @app.post("/api/v1/uploads/{upload_id}/complete")
    async def complete_upload(upload_id: str, client=device):
        cid = client["id"]
        own_upload(cid, upload_id)
        async with lock_for(upload_id):
            r = own_upload(cid, upload_id)
            if r["state"] != "uploading":
                return upload_out(r)
            if r["received_bytes"] != r["size"]:
                raise err(409, "conflict", "upload incomplete", received_bytes=r["received_bytes"])
            part = st.backup_part(cid, upload_id)
            db.run("UPDATE uploads SET state='uploaded', updated_at=? WHERE id=?", (utcnow(), upload_id))
            digest = await asyncio.to_thread(_fsync_and_hash, part) if part.exists() else ""
            if digest and ct_equal(digest, r["sha256"]):
                os.replace(part, st.backup_bin(cid, upload_id))
                with db.tx() as c:
                    c.execute("UPDATE uploads SET state='integrity_verified', updated_at=? WHERE id=?",
                              (utcnow(), upload_id))
                    create_job(c, "import_upload", None, upload_id, cid)
                    c.execute("UPDATE uploads SET state='import_queued', updated_at=? WHERE id=?",
                              (utcnow(), upload_id))
                audit("upload_verified", cid, "import_queued", upload_id=upload_id)
                failed = False
            else:
                part.unlink(missing_ok=True)
                db.run("UPDATE uploads SET state='failed', error='sha256_mismatch', received_bytes=0, file_deleted=1, "
                       "updated_at=? WHERE id=?", (utcnow(), upload_id))
                audit("upload_sha256_mismatch", cid, "failed", upload_id=upload_id)
                failed = True
            out = upload_out(db.one("SELECT * FROM uploads WHERE id=?", (upload_id,)))
        if failed:
            drop_lock(upload_id)
        return out

    @app.get("/api/v1/uploads/{upload_id}")
    async def get_upload(upload_id: str, client=device):
        return upload_out(own_upload(client["id"], upload_id))

    @app.get("/api/v1/uploads")
    async def list_uploads(since: str | None = None, client=device):
        params: list[Any] = [client["id"]]
        sql = "SELECT * FROM uploads WHERE client_id=?"
        if since:
            try:
                since_s = _fmt(parse_rfc3339(since))
            except (ValueError, OverflowError):
                raise err(400, "invalid", "since is not RFC 3339")
            sql += " AND updated_at>?"
            params.append(since_s)
        sql += " ORDER BY updated_at ASC LIMIT 5000"
        return {"uploads": [upload_out(r) for r in db.all(sql, params)], "server_time": utcnow()}

    # ---- connector --------------------------------------------------------------------------------------
    @app.post("/api/v1/connector/heartbeat")
    async def heartbeat(request: Request, client=connector):
        body: HeartbeatIn = await read_json(request, HeartbeatIn, s.max_json_small_bytes)
        if body.modules is not None:
            if len(body.modules) > MAX_REPORTED_MODULES:
                raise err(422, "invalid", f"at most {MAX_REPORTED_MODULES} modules")
            for mid in body.modules:
                if not MODULE_ID_RE.fullmatch(mid):
                    raise err(422, "invalid", "module ids must match [a-z]{2,16}")
            reported_at = utcnow()
            with db.tx() as c:
                for mid, m in body.modules.items():
                    c.execute("INSERT INTO kv(key,value) VALUES(?,?) ON CONFLICT(key) DO UPDATE SET value=excluded.value",
                              (f"module_state:{mid}", json.dumps({**m.model_dump(), "reported_at": reported_at},
                                                                 separators=(",", ":"))))
        db.kv_set("connector_last_heartbeat", now_ts())
        db.kv_set("connector_version", body.version)
        db.kv_set("connector_photos_authorized", "1" if body.photos_authorized else "0")
        db.kv_set("connector_library_available", "1" if body.library_available else "0")
        requeue_expired()
        n = db.one("SELECT COUNT(*) AS n FROM jobs WHERE state='pending'")["n"]
        n += tq.pending_count(tq.available_modules())  # tasks this connector would be handed (schema v5)
        return {"jobs_pending": n + (relay.pending_count() if s.private_mounted else 0),
                "sweep_required": vis.sweep_required()}

    def _apply_index(body: IndexIn, rows: list[tuple], now: str) -> tuple[int, int]:
        """Returns (upserted, dropped_hidden). Tombstoned ids are filtered inside the same transaction, so a
        concurrent sweep cannot interleave between the check and the write."""
        with db.tx() as c:
            referenced = [r[0] for r in rows] + [m for ms in body.album_members.values() for m in ms] + \
                         [al.cover_id for al in body.albums if al.cover_id]
            tomb = Visibility.tombstoned_subset(c, referenced) if referenced else set()
            dropped = len({r[0] for r in rows if r[0] in tomb})
            if tomb:
                rows = [r for r in rows if r[0] not in tomb]
            c.executemany(
                "INSERT INTO assets(id,created_at,media_type,subtypes,subtype_mask,width,height,duration_s,favorite,"
                "filename,uti,file_size,exif,lat,lon,updated_at," + ",".join(c5 for c5, _ in ASSET_V5_COLUMNS) +
                ") VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?" + ",?" * len(ASSET_V5_COLUMNS) + ") "
                "ON CONFLICT(id) DO UPDATE SET created_at=excluded.created_at, media_type=excluded.media_type, "
                "subtypes=excluded.subtypes, subtype_mask=excluded.subtype_mask, width=excluded.width, "
                "height=excluded.height, duration_s=excluded.duration_s, favorite=excluded.favorite, "
                "filename=COALESCE(excluded.filename, assets.filename), uti=COALESCE(excluded.uti, assets.uti), "
                "file_size=COALESCE(excluded.file_size, assets.file_size), "
                "exif=COALESCE(excluded.exif, assets.exif), lat=excluded.lat, lon=excluded.lon, "
                "updated_at=excluded.updated_at, " +
                ", ".join(f"{c5}=COALESCE(excluded.{c5}, assets.{c5})" for c5, _ in ASSET_V5_COLUMNS), rows)
            for d in dict.fromkeys(body.deleted_ids):
                if c.execute("DELETE FROM assets WHERE id=?", (d,)).rowcount:
                    # Devices purge deleted assets through the revocation feed (docs/api-reference.md section 5b).
                    Visibility.record_revocation(c, d, "deleted", now)
                c.execute("DELETE FROM album_members WHERE asset_id=?", (d,))
            for al in body.albums:
                cover = None if al.cover_id in tomb else al.cover_id
                kind = f"smart:{al.smart_type}" if al.smart_type else al.kind  # libmod.album_kind reverses it
                c.execute("INSERT INTO albums(id,title,kind,parent_id,cover_id) VALUES(?,?,?,?,?) "
                          "ON CONFLICT(id) DO UPDATE SET title=excluded.title, kind=excluded.kind, "
                          "parent_id=excluded.parent_id, cover_id=excluded.cover_id",
                          (al.id, al.title, kind, al.parent_id, cover))
            for album_id, members in body.album_members.items():
                c.execute("DELETE FROM album_members WHERE album_id=?", (album_id,))
                visible = [(album_id, m) for m in members if m not in tomb]
                c.executemany("INSERT OR IGNORE INTO album_members(album_id,asset_id) VALUES(?,?)", visible)
                if visible:  # an album hidden because a hide emptied it is shown again once it has visible members
                    c.execute("DELETE FROM hidden_albums WHERE album_id=?", (album_id,))
                elif members:  # every member it was sent is tombstoned
                    c.execute("INSERT OR IGNORE INTO hidden_albums(album_id) VALUES(?)", (album_id,))
            if body.cursor_token is not None:
                c.execute("INSERT INTO kv(key,value) VALUES('cursor_token',?) "
                          "ON CONFLICT(key) DO UPDATE SET value=excluded.value", (body.cursor_token,))
            c.execute("INSERT INTO kv(key,value) VALUES('last_index_at',?) "
                      "ON CONFLICT(key) DO UPDATE SET value=excluded.value", (now,))
        for d in body.deleted_ids:
            st.delete_asset_files(d)
        return len(rows), dropped

    @app.post("/api/v1/connector/index")
    async def connector_index(request: Request, client=connector):
        body: IndexIn = await read_json(request, IndexIn, s.max_json_bytes)
        if len(body.assets) > s.max_index_batch:
            raise err(413, "payload_too_large", f"batch exceeds {s.max_index_batch} assets")
        # Every asset id must have the connector's exact shape (26 chars of lowercase base32), so a tombstone always
        # matches it byte for byte (no case or format variants can slip past the hidden set).
        def asset_id_ok(v: str, what: str) -> None:
            if not isinstance(v, str) or not ASSET_ID_RE.fullmatch(v):
                raise err(422, "invalid", f"invalid {what}")  # never echo the id

        for a in body.assets:
            asset_id_ok(a.id, "asset id")
        for d in body.deleted_ids:
            asset_id_ok(d, "deleted id")
        for al in body.albums:
            require_id(al.id, "album id")
            if al.parent_id:
                require_id(al.parent_id, "parent id")
            if al.cover_id:
                asset_id_ok(al.cover_id, "cover id")
            if al.smart_type is not None and (al.kind != "smart" or al.smart_type not in SMART_TYPES):
                raise err(422, "invalid", "invalid smart_type")
        for k, members in body.album_members.items():
            require_id(k, "album id")
            for m in members:
                asset_id_ok(m, "member asset id")
        def opt_match(v: str | None, rx: re.Pattern, what: str) -> str | None:
            if v is not None and not rx.fullmatch(v):
                raise err(422, "invalid", f"invalid {what}")  # never echo the value
            return v

        def opt_bool(v: bool | None) -> int | None:
            return None if v is None else (1 if v else 0)

        def v5_values(a: AssetIn) -> tuple:
            modified = None
            if a.modified_at is not None:
                try:
                    modified = _fmt(parse_rfc3339(a.modified_at))
                except (ValueError, TypeError, OverflowError):
                    raise err(422, "invalid", "modified_at is not RFC 3339")
            # Same order as db.ASSET_V5_COLUMNS.
            return (modified, opt_bool(a.has_adjustments),
                    opt_match(a.adjustment_format, _TOKEN_RE, "adjustment_format"),
                    opt_match(a.burst_id, _TOKEN_RE, "burst_id"), opt_bool(a.represents_burst),
                    opt_match(a.playback_style, _ENUM_RE, "playback_style"),
                    opt_match(a.source_type, _ENUM_RE, "source_type"), opt_bool(a.has_live_video),
                    opt_match(a.place_id, _TOKEN_RE, "place_id"))

        now = utcnow()
        rows = []
        for a in body.assets:
            subs = [x for x in dict.fromkeys(a.subtypes) if x in SUBTYPE_BITS]
            mask = 0
            for x in subs:
                mask |= SUBTYPE_BITS[x]
            exif = a.exif.model_dump() if a.exif is not None else None
            rows.append((a.id, _norm_created(a.created_at), a.media_type, json.dumps(subs), mask, a.width, a.height,
                         a.duration_s, 1 if a.favorite else 0, a.filename, a.uti, a.file_size,
                         json.dumps(exif, separators=(",", ":")) if exif is not None else None,
                         a.location.lat if a.location else None, a.location.lon if a.location else None, now,
                         *v5_values(a)))
        upserted, dropped = await asyncio.to_thread(_apply_index, body, rows, now)
        gen["index"] += 1
        if dropped:
            audit("index_hidden_dropped", client["id"], 200, dropped=dropped)  # a count, never the ids
        total = db.one("SELECT COUNT(*) AS n FROM assets")["n"]
        return {"ok": True, "upserted": upserted, "deleted": len(body.deleted_ids), "dropped_hidden": dropped,
                "assets": total}

    @app.get("/api/v1/connector/index/state")
    async def index_state(client=connector):
        return {"cursor_token": db.kv_get("cursor_token"),
                "assets": db.one("SELECT COUNT(*) AS n FROM assets")["n"]}

    @app.get("/api/v1/connector/thumbs/missing")
    async def thumbs_missing(client=connector, limit: int = Query(500, ge=1, le=5000)):
        rows = db.all(f"SELECT a.id FROM assets a WHERE a.has_thumb=0 AND {not_tombstoned('a.id')} LIMIT ?",
                      (limit,))
        return {"ids": [r["id"] for r in rows]}

    @app.get("/api/v1/connector/details/missing")
    async def details_missing(client=connector, limit: int = Query(500, ge=1, le=5000)):
        # Detail backfill: images whose detail (file_size, EXIF, filename, UTI) the connector has not reported yet,
        # newest first. Videos get their detail when their original is fetched.
        rows = await asyncio.to_thread(
            db.all, f"SELECT a.id FROM assets a WHERE a.media_type='image' AND a.file_size IS NULL AND "
                    f"{not_tombstoned('a.id')} ORDER BY a.created_at DESC, a.id DESC LIMIT ?", (limit,))
        return {"ids": [r["id"] for r in rows]}

    # ---- visibility (connector), docs/api-reference.md section 5b -------------------------------------------------------
    def check_hidden_ids(ids: list[str], what: str) -> None:
        for i in ids:
            if not valid_hidden_id(i):
                raise err(422, "invalid", f"invalid {what}")  # never echo the id

    @app.post("/api/v1/connector/visibility/sweep")
    async def visibility_sweep(request: Request, client=connector):
        body: SweepIn = await read_json(request, SweepIn, s.max_json_visibility_bytes)
        if not SWEEP_ID_RE.fullmatch(body.sweep_id):
            raise err(422, "invalid", "sweep_id must be 32 lowercase hex characters")
        check_hidden_ids(body.hidden_ids, "hidden id")
        # A final sweep is refused while the connector says Photos is unauthorized or the library is unavailable: an
        # empty hidden set from a blind connector would otherwise un-hide everything.
        ready = (connector_online() and db.kv_get("connector_photos_authorized") == "1"
                 and db.kv_get("connector_library_available") == "1")
        try:
            res = await asyncio.to_thread(vis.sweep, body.sweep_id, body.seq, body.hidden_ids, body.final,
                                          body.generation, ready=ready, allow_shrink=body.allow_shrink)
        except SweepError as e:
            if e.code in ("stale_sweep", "connector_not_ready", "sweep_shrink_refused", "generation_in_future"):
                audit("visibility_sweep", client["id"], e.status, reason=e.code, kind=e.detail, seq=body.seq)
            raise
        if res.purged or res.scrub:  # every chunk, and retried final chunks too
            await asyncio.to_thread(purge_files, res.purged, res.scrub)
        await asyncio.to_thread(process_purge_queue)  # immediately after each sweep chunk
        if res.added or res.removed:
            gen["index"] += 1
        if res.complete or res.retry:
            gen["index"] += 1
            audit("visibility_sweep", client["id"], "final" if not res.retry else "final_retry", seq=body.seq,
                  added=res.added, removed=res.removed, stale=res.stale, tombstones=res.tombstones,
                  reason="allow_shrink" if res.shrink_allowed else None, kind=res.shrink_kind)
        elif res.added:
            audit("visibility_sweep_chunk", client["id"], 200, seq=body.seq, added=res.added,
                  tombstones=res.tombstones)
        return {"tombstones": res.tombstones, "verified_at": _ts_to_rfc(res.verified_at), "complete": res.complete,
                "verified": res.complete and not vis.expired(), "added": res.added, "removed": res.removed,
                "stale": res.stale, "expired": vis.expired()}

    @app.post("/api/v1/connector/visibility/delta")
    async def visibility_delta(request: Request, client=connector):
        body: DeltaIn = await read_json(request, DeltaIn, s.max_json_visibility_bytes)
        check_hidden_ids(body.hidden_add, "hidden_add id")
        check_hidden_ids(body.hidden_remove, "hidden_remove id")
        if set(body.hidden_add) & set(body.hidden_remove):
            raise err(422, "invalid", "an id cannot be both added and removed")
        res = await asyncio.to_thread(vis.delta, body.hidden_add, body.hidden_remove, body.generation)
        if res.purged or res.scrub:
            await asyncio.to_thread(purge_files, res.purged, res.scrub)
        await asyncio.to_thread(process_purge_queue)  # immediately after each delta
        gen["index"] += 1
        audit("visibility_delta", client["id"], 200, added=res.added, removed=res.removed, stale=res.stale,
              tombstones=res.tombstones)
        return {"tombstones": res.tombstones, "added": res.added, "removed": res.removed, "stale": res.stale,
                "verified_at": _ts_to_rfc(res.verified_at)}

    async def stream_to_temp(request: Request, max_bytes: int, check_room_every: int = 64 * 1024 * 1024):
        """Stream the request body to a secure temp file in the data volume. Returns (path, size, sha256)."""
        fd, tmp = st.secure_tempfile()
        h = hashlib.sha256()
        n = 0
        buf = bytearray()
        next_check = check_room_every
        ok = False
        try:
            async for chunk in request.stream():
                if not chunk:
                    continue
                n += len(chunk)
                if n > max_bytes:
                    raise err(413, "payload_too_large", "body too large")
                if n >= next_check:
                    next_check += check_room_every
                    await require_room(0)
                h.update(chunk)
                buf += chunk
                if len(buf) >= WRITE_BUF:
                    await asyncio.to_thread(_write_all, fd, bytes(buf))
                    buf.clear()
            if buf:
                await asyncio.to_thread(_write_all, fd, bytes(buf))
            await asyncio.to_thread(os.fsync, fd)
            ok = True
        except ClientDisconnect:
            raise err(400, "invalid", "client disconnected")
        finally:
            os.close(fd)
            if not ok:
                tmp.unlink(missing_ok=True)
        return tmp, n, h.hexdigest()

    @app.put("/api/v1/connector/assets/{asset_id}/thumb")
    async def put_thumb(asset_id: str, request: Request, client=connector):
        get_asset(asset_id)
        cl = _content_length(request)
        if cl is not None and cl > s.max_thumb_bytes:
            raise err(413, "payload_too_large", "thumbnail exceeds 512 KiB")
        await require_room(s.max_thumb_bytes)
        tmp, n, digest = await stream_to_temp(request, s.max_thumb_bytes)
        with open(tmp, "rb") as f:
            magic = f.read(3)
        if n < 4 or magic != b"\xff\xd8\xff":
            tmp.unlink(missing_ok=True)
            raise err(400, "invalid", "thumbnail must be a JPEG")
        dest = st.thumb_path(asset_id)
        dest.parent.mkdir(mode=0o700, exist_ok=True)
        if not still_visible(asset_id):  # tombstoned or deleted while the body streamed
            tmp.unlink(missing_ok=True)
            raise err(404, "not_found", "asset not found")
        os.replace(tmp, dest)
        n_upd = db.run("UPDATE assets SET has_thumb=1, thumb_etag=?, thumb_size=? WHERE id=?",
                       (digest[:32], n, asset_id))
        if not n_upd or not still_visible(asset_id):  # lost a race with a purge: never leave the file behind
            dest.unlink(missing_ok=True)
            raise err(404, "not_found", "asset not found")
        return {"ok": True}

    @app.get("/api/v1/connector/jobs")
    async def connector_jobs(request: Request, client=connector, wait: int = Query(25, ge=0, le=25)):
        deadline = time.monotonic() + min(wait, s.long_poll_max_s)
        while True:
            # Private relay jobs first (memory only, marked running when handed out), then ordinary jobs.
            # With the Private gallery off (default, or scope off) private jobs are never handed out.
            private = relay.take_pending(20) if s.private_mounted else []
            requeue_expired()
            rows: list = []
            room = 20 - len(private)
            if room > 0:
                lease = now_ts() + s.job_lease_s
                with db.tx() as c:
                    # Fetch jobs for tombstoned assets are never handed out (they are purged with the asset; this is
                    # the second layer).
                    rows = c.execute("SELECT id,kind,asset_id,upload_id FROM jobs WHERE state='pending' AND "
                                     f"(asset_id IS NULL OR {not_tombstoned('jobs.asset_id')}) "
                                     "ORDER BY created_at LIMIT ?", (room,)).fetchall()
                    for r in rows:
                        c.execute("UPDATE jobs SET state='running', lease_expires_at=?, updated_at=? WHERE id=?",
                                  (lease, utcnow(), r["id"]))
            # Module tasks last (schema v5, docs/api-reference.md section 5c), only for modules this connector announced as available
            # in its heartbeat; never for a task that references a tombstoned asset.
            task_rows: list = []
            room = 20 - len(private) - len(rows)
            if room > 0:
                avail = tq.available_modules()
                if avail:
                    with db.tx() as c:
                        task_rows = tq.lease(c, room, avail, now_ts() + s.job_lease_s, client["id"])
            if private or rows or task_rows or time.monotonic() >= deadline:
                return JSONResponse(
                    {"jobs": private + [{"job_id": r["id"], "kind": r["kind"], "asset_id": r["asset_id"],
                                         "upload_id": r["upload_id"]} for r in rows] + task_rows},
                    headers=dict(PRIVATE_HEADERS) if private else None)
            if await request.is_disconnected():
                return {"jobs": []}
            # Woken immediately when a private job is submitted; ordinary jobs are polled every 0.25 s.
            await relay.wait_for_work(min(0.25, max(0.0, deadline - time.monotonic())))

    def get_job(job_id: str) -> sqlite3.Row:
        require_id(job_id, "job id")
        j = db.one("SELECT * FROM jobs WHERE id=?", (job_id,))
        if j is None:
            raise err(404, "not_found", "job not found")
        return j

    @app.put("/api/v1/connector/jobs/{job_id}/content")
    async def job_content(job_id: str, request: Request, client=connector):
        j = get_job(job_id)
        if j["kind"] not in ("fetch_preview", "fetch_original"):
            raise err(400, "invalid", "job does not take content")
        if j["state"] not in ("running", "pending"):
            raise err(409, "conflict", f"job is {j['state']}")
        if vis.is_tombstoned(j["asset_id"]):
            # Rejected before the body is read; the body is discarded and the job removed. Nothing is cached.
            with db.tx() as c:
                c.execute("DELETE FROM job_watchers WHERE job_id=?", (job_id,))
                c.execute("DELETE FROM jobs WHERE id=?", (job_id,))
            raise err(404, "not_found", "asset not found")
        get_asset(j["asset_id"])
        expected = (request.headers.get("x-content-sha256") or "").lower()
        if not valid_sha256(expected):
            raise err(400, "invalid", "X-Content-SHA256 header required (64 hex)")
        kind = "preview" if j["kind"] == "fetch_preview" else "original"
        max_bytes = s.max_preview_bytes if kind == "preview" else s.max_upload_bytes
        cl = _content_length(request)
        if cl is not None and cl > max_bytes:
            raise err(413, "payload_too_large", "content too large")
        await require_room(cl or 0)
        tmp, n, digest = await stream_to_temp(request, max_bytes)
        if not ct_equal(digest, expected):
            tmp.unlink(missing_ok=True)
            audit("content_sha256_mismatch", client["id"], 400, job_id=job_id)
            raise err(400, "invalid", "sha256_mismatch")
        # Previews are always served as JPEG; originals only as image/* or video/*, else octet-stream.
        ctype = "image/jpeg" if kind == "preview" else media_mime(request.headers.get("content-type"))
        if not still_visible(j["asset_id"]):  # tombstoned or deleted while the body streamed
            tmp.unlink(missing_ok=True)
            raise err(404, "not_found", "asset not found")
        await asyncio.to_thread(st.cache_put, kind, j["asset_id"], tmp, n, digest, ctype,
                                _safe_filename(request.headers.get("x-filename")))
        if not still_visible(j["asset_id"]):  # lost a race with a purge: remove what was just cached
            await asyncio.to_thread(purge_files, [j["asset_id"]])
            raise err(404, "not_found", "asset not found")
        if kind == "original":  # the original's size is its file_size (videos get no other detail pass)
            db.run("UPDATE assets SET file_size=COALESCE(file_size, ?) WHERE id=?", (n, j["asset_id"]))
        db.run("UPDATE jobs SET state='done', error=NULL, lease_expires_at=NULL, updated_at=? WHERE id=?",
               (utcnow(), job_id))
        audit("job_done", client["id"], "done", job_id=job_id, kind=j["kind"])
        return {"ok": True, "size": n}

    # ---- module tasks (connector), docs/api-reference.md section 5c ------------------------------------------------------
    def get_task(task_id: str) -> sqlite3.Row:
        """A task the connector may act on. A task that references a tombstoned asset is dropped (rows and content
        file) and answers 404, like a fetch job for a tombstoned asset; the error never echoes an asset id."""
        if not TASK_ID_RE.fullmatch(task_id or ""):
            raise err(404, "not_found", "task not found")
        t = tq.get(task_id)
        if t is None:
            raise err(404, "not_found", "task not found")
        if tq.blocked(task_id):
            tq.drop(task_id)
            raise err(404, "not_found", "task not found")
        if registry.split_task_kind(t["kind"]) is None:
            raise err(409, "conflict", "task kind is not registered on this hub")
        return t

    def require_leaseholder(t: sqlite3.Row, client_id: str) -> None:
        """Only the connector the task was leased to may upload its content or complete it."""
        if t["leased_to"] is None or not ct_equal(t["leased_to"], client_id):
            raise err(403, "forbidden", "task is not leased to this connector")

    @app.put("/api/v1/connector/tasks/{task_id}/content")
    async def task_content(task_id: str, request: Request, client=connector):
        t = get_task(task_id)
        require_leaseholder(t, client["id"])
        if t["state"] != "running":
            raise err(409, "conflict", f"task is {t['state']}")
        expected = (request.headers.get("x-content-sha256") or "").lower()
        if not valid_sha256(expected):
            raise err(400, "invalid", "X-Content-SHA256 header required (64 hex)")
        ctype = (request.headers.get("content-type") or "").split(";")[0].strip().lower()
        if not valid_mime(ctype):
            raise err(400, "invalid", "Content-Type required")
        cl = _content_length(request)
        if cl is not None and cl > s.max_upload_bytes:
            raise err(413, "payload_too_large", "content too large")
        # Total quota for data/tasks (CB_TASK_CONTENT_QUOTA_BYTES); a replaced upload of this task does not count.
        used = tq.content_bytes() - (t["content_size"] or 0)
        room_left = max(0, s.task_content_quota_bytes - used)
        if room_left == 0 or (cl is not None and cl > room_left):
            raise err(507, "insufficient_storage", "task content quota exceeded")
        await require_room(cl or 0)
        tmp, n, digest = await stream_to_temp(request, s.max_upload_bytes)  # quota re-checked below on the real size
        if n == 0:
            tmp.unlink(missing_ok=True)
            raise err(400, "invalid", "empty body")
        if tq.content_bytes() - (t["content_size"] or 0) + n > s.task_content_quota_bytes:  # concurrent uploads
            tmp.unlink(missing_ok=True)
            raise err(507, "insufficient_storage", "task content quota exceeded")
        if not ct_equal(digest, expected):
            tmp.unlink(missing_ok=True)
            audit("content_sha256_mismatch", client["id"], 400, task_id=task_id)
            raise err(400, "invalid", "sha256_mismatch")
        dest = tq.content_path(task_id)
        if tq.get(task_id) is None or tq.blocked(task_id):  # purged or tombstoned while the body streamed
            tmp.unlink(missing_ok=True)
            if tq.get(task_id) is not None:
                tq.drop(task_id)
            raise err(404, "not_found", "task not found")
        os.replace(tmp, dest)
        if not tq.set_content(task_id, digest, n, ctype, client["id"]):  # lost a race with a purge or a completion
            dest.unlink(missing_ok=True)
            if tq.get(task_id) is not None and tq.blocked(task_id):
                tq.drop(task_id)
            raise err(404, "not_found", "task not found")
        audit("task_content", client["id"], 200, task_id=task_id, kind=t["kind"])
        return {"ok": True, "size": n}

    @app.post("/api/v1/connector/tasks/{task_id}/complete")
    async def task_complete(task_id: str, request: Request, client=connector):
        body: TaskCompleteIn = await read_json(request, TaskCompleteIn, s.max_json_small_bytes)
        t = get_task(task_id)
        require_leaseholder(t, client["id"])
        if t["state"] in ("done", "failed"):  # a retried completion (the first response was lost) changes nothing
            return {"ok": True, "state": t["state"]}
        state = tq.complete(task_id, body.ok, body.result, body.error, client["id"])
        if state is None:
            if tq.get(task_id) is not None and tq.blocked(task_id):
                tq.drop(task_id)
            raise err(404, "not_found", "task not found")
        audit("task_complete", client["id"], state, task_id=task_id, kind=t["kind"])
        return {"ok": True, "state": state}

    # ---- private gallery (connector), docs/api-reference.md section 5a ---------------------------------------------------
    def require_private_job_id(value: str) -> str:
        if not isinstance(value, str) or not PRIVATE_JOB_ID_RE.fullmatch(value):
            raise err(404, "not_found", "job not found")
        return value

    def claim_private(job_id: str):
        try:
            return relay.claim(require_private_job_id(job_id))
        except RelayGone:
            raise err(404, "not_found", "job not found or expired")
        except RelayConflict:
            raise err(409, "conflict", "job already answered")

    def private_list_body(raw: bytes, scope: str) -> bytes:
        """Validates a connector listing and re-serializes only the contract fields (docs/api-reference.md section 5a). Under scope
        `synthetic` every item must be flagged synthetic by the connector, otherwise the whole answer is refused."""
        try:
            parsed = json.loads(raw, parse_constant=_reject_constant)
        except (RecursionError, ValueError):
            raise err(400, "invalid", "body is not valid JSON")
        if not isinstance(parsed, dict) or not isinstance(parsed.get("items"), list) or len(parsed["items"]) > 500:
            raise err(400, "invalid", "body must be {items: [...], total: N}")
        total = parsed.get("total")
        if not isinstance(total, int) or isinstance(total, bool) or not 0 <= total <= MAX_INT:
            raise err(400, "invalid", "invalid total")
        # The connector may report its effective scope; the stricter of it and the hub's applies.
        mac_scope = parsed.get("scope")
        if mac_scope is not None and mac_scope not in ("synthetic", "all"):
            raise err(400, "invalid", "invalid scope")
        if mac_scope == "synthetic":
            scope = "synthetic"
        items = []
        for it in parsed["items"]:
            if not isinstance(it, dict):
                raise err(400, "invalid", "invalid item")
            pid, created, mt = it.get("id"), it.get("created_at"), it.get("media_type")
            w, h, dur, syn = it.get("width"), it.get("height"), it.get("duration_s"), it.get("synthetic")
            if (not isinstance(pid, str) or not PRIVATE_ID_RE.fullmatch(pid)
                    or not isinstance(created, str) or not _PRIVATE_CREATED.fullmatch(created)
                    or mt not in ("image", "video")
                    or any(not isinstance(v, int) or isinstance(v, bool) or not 0 <= v <= 1_000_000 for v in (w, h))
                    or not (dur is None or (isinstance(dur, (int, float)) and not isinstance(dur, bool)
                                            and 0 <= dur <= 1e7))
                    or not isinstance(syn, bool)):
                raise err(400, "invalid", "invalid item")
            if scope == "synthetic" and syn is not True:
                raise err(400, "invalid", "non-synthetic item under synthetic scope")
            items.append({"id": pid, "created_at": created, "media_type": mt, "width": w, "height": h,
                          "duration_s": dur})
        if s.private_scope == "synthetic":
            synthetic_ids.add(it["id"] for it in items)
        return json.dumps({"items": items, "total": total, "scope": scope}, separators=(",", ":")).encode()

    @private_router.put("/api/v1/connector/private/{job_id}/content")
    async def private_content(job_id: str, request: Request, client=connector):
        cl = _content_length(request)
        job = claim_private(job_id)
        finished = False
        buf = bytearray()
        try:
            ctype = (request.headers.get("content-type") or "").split(";")[0].strip().lower()
            total = expected = None
            if job.kind == "private.original":
                if ctype not in _PRIVATE_ORIGINAL_CTYPES:
                    raise err(415, "invalid", "wrong content type for this job")
                raw_total = (request.headers.get("x-private-total") or "").strip()
                if not _PRIVATE_TOTAL.fullmatch(raw_total) or int(raw_total) > MAX_INT:
                    raise err(400, "invalid", "X-Private-Total is required")
                total = int(raw_total)
                expected = max(0, min(job.range_length, total - job.range_start))
                want = ctype
            else:
                want = _PRIVATE_CTYPE[job.kind]
                if ctype != want:
                    raise err(415, "invalid", "wrong content type for this job")
            if cl is not None and cl > s.private_max_bytes:
                raise err(413, "payload_too_large", "private content exceeds the maximum size")
            try:
                async for chunk in request.stream():
                    if not chunk:
                        continue
                    if len(buf) + len(chunk) > s.private_max_bytes:
                        raise err(413, "payload_too_large", "private content exceeds the maximum size")
                    buf += chunk
            except ClientDisconnect:
                raise err(400, "invalid", "client disconnected")
            if job.kind == "private.original":
                if len(buf) != expected:
                    raise err(400, "invalid", "body length does not match the requested range")
                body = bytes(buf)
            elif not buf:
                raise err(400, "invalid", "empty body")
            elif want == "image/jpeg":
                if len(buf) < 4 or buf[:3] != b"\xff\xd8\xff":
                    raise err(400, "invalid", "body is not a JPEG")
                body = bytes(buf)
            else:
                body = private_list_body(bytes(buf), job.scope)
            finished = True
            if not relay.finish(job, Outcome("ok", body, want, total)):
                raise err(404, "not_found", "job not found or expired")
            return {"ok": True}
        finally:
            buf.clear()
            if not finished:
                relay.fail(job)  # the device gets a generic 502 at once instead of waiting for the timeout

    @private_router.post("/api/v1/connector/private/{job_id}/fail")
    async def private_fail(job_id: str, request: Request, client=connector):
        require_private_job_id(job_id)
        body: PrivateFailIn = await read_json(request, PrivateFailIn, s.max_json_small_bytes)
        if not PRIVATE_ERROR_RE.fullmatch(body.error):
            raise err(422, "invalid", "error must match [a-z0-9_.#-]{1,64}")
        job = claim_private(job_id)
        # The category is validated and then dropped: never stored, logged or echoed to the device. The one exception
        # is the fixed category `busy` (the Mac's private job queue was full), which only selects a retryable
        # `503 busy` instead of the generic `502`; the category text itself still never reaches the device.
        relay.fail(job, busy=body.error == "busy")
        return {"ok": True}

    @app.get("/api/v1/connector/uploads/{upload_id}/content")
    async def upload_content(upload_id: str, request: Request, client=connector):
        require_id(upload_id, "upload id")
        r = db.one("SELECT * FROM uploads WHERE id=?", (upload_id,))
        if r is None:
            raise err(404, "not_found", "upload not found")
        if r["state"] not in ("import_queued", "importing", "imported"):
            raise err(409, "conflict", f"upload is {r['state']}")
        path = st.backup_bin(r["client_id"], upload_id)
        if not path.exists():
            raise err(404, "not_found", "backup file not present")
        if r["state"] == "import_queued":
            db.run("UPDATE uploads SET state='importing', updated_at=? WHERE id=?", (utcnow(), upload_id))
        headers = {"X-Content-SHA256": r["sha256"]}
        fname = _safe_filename(r["filename"])
        if fname:
            headers["X-Filename"] = quote(fname, safe="")
        if r["captured_at"]:
            headers["X-Captured-At"] = r["captured_at"]
        return _file_response(path, r["size"], media_mime(r["mime"]), request, headers)

    @app.post("/api/v1/connector/jobs/{job_id}/complete")
    async def job_complete(job_id: str, request: Request, client=connector):
        body: JobCompleteIn = await read_json(request, JobCompleteIn, s.max_json_small_bytes)
        j = get_job(job_id)
        if j["state"] not in ("running", "pending", "done") or (j["state"] == "done" and j["kind"] == "import_upload"):
            raise err(409, "conflict", f"job is {j['state']}")
        error = (body.error or "")[:200] or None
        if j["kind"] == "import_upload":
            r = db.one("SELECT * FROM uploads WHERE id=?", (j["upload_id"],))
            if r is None:
                raise err(404, "not_found", "upload not found")
            if r["state"] not in ("import_queued", "importing", "imported"):
                # e.g. cancelled because the uploading client was revoked
                raise err(409, "conflict", f"upload is {r['state']}")
            if body.ok:
                if body.photos_asset_id is not None:
                    require_id(body.photos_asset_id, "photos_asset_id")
                # Never store a pointer to a hidden asset (the import is still confirmed).
                pid = body.photos_asset_id
                if pid is not None and vis.is_tombstoned(pid):
                    pid = None
                with db.tx() as c:
                    c.execute("UPDATE jobs SET state='done', error=NULL, photos_asset_id=?, lease_expires_at=NULL, "
                              "updated_at=? WHERE id=?", (pid, utcnow(), job_id))
                    c.execute("UPDATE uploads SET state='asset_confirmed', photos_asset_id=?, error=NULL, "
                              "file_deleted=1, updated_at=? WHERE id=?", (pid, utcnow(), r["id"]))
                # Only now, after PhotoKit created and re-fetched the asset, is the backup file deleted.
                st.backup_bin(r["client_id"], r["id"]).unlink(missing_ok=True)
                audit("upload_asset_confirmed", r["client_id"], "asset_confirmed", upload_id=r["id"], job_id=job_id)
            else:
                with db.tx() as c:
                    c.execute("UPDATE jobs SET state='failed', error=?, lease_expires_at=NULL, updated_at=? WHERE id=?",
                              (error or "import_failed", utcnow(), job_id))
                    c.execute("UPDATE uploads SET state='failed', error=?, updated_at=? WHERE id=?",
                              (error or "import_failed", utcnow(), r["id"]))
                audit("upload_import_failed", r["client_id"], "failed", upload_id=r["id"], job_id=job_id)
            drop_lock(r["id"])
            return {"ok": True}
        if body.ok:
            kind = "preview" if j["kind"] == "fetch_preview" else "original"
            has = db.one("SELECT 1 FROM cache_entries WHERE kind=? AND asset_id=?", (kind, j["asset_id"]))
            state, e = ("done", None) if has else ("failed", "no_content")
        else:
            state, e = "failed", error or "fetch_failed"
        db.run("UPDATE jobs SET state=?, error=?, lease_expires_at=NULL, updated_at=? WHERE id=?",
               (state, e, utcnow(), job_id))
        audit("job_complete", client["id"], state, job_id=job_id, kind=j["kind"])
        return {"ok": True, "state": state}

    if s.private_mounted:
        app.include_router(private_router)
    app.state.private_gallery_enabled = s.private_mounted

    # Track 2 device routes (Live Photo video, metadata search), all behind the visibility expiry gate.
    app.include_router(libmod.build_router(libmod.RouterDeps(
        db=db, tq=tq, err=err, visual_device_dep=visual_device_dep, get_asset=get_asset, require_id=require_id,
        encode_cursor=_encode_cursor, decode_cursor=_decode_cursor, media=media, gazetteer=gazetteer)))

    # Module routers (/api/v1/m/<id>, /api/v1/connector/m/<id>) plus role-scoped 404 catch-alls. Mounted last so
    # Photos' un-namespaced routes keep precedence.
    ctx = HubContext(db=db, vis=vis, st=st, settings=s, audit=audit, err=err, device_dep=device_dep,
                     visual_device_dep=visual_device_dep, connector_dep=connector_dep, get_asset=get_asset,
                     connector_online=connector_online, not_tombstoned=not_tombstoned, tasks=tq)
    mount_modules(app, registry, ctx, not_found=lambda: err(404, "not_found", "unknown module or route"))
    app.state.modules = registry
    app.state.hub_context = ctx

    app.add_middleware(GuardMiddleware, settings=s, ip_bucket=ip_rl)
    return app
