# SPDX-FileCopyrightText: 2026 CloudBridge contributors
# SPDX-License-Identifier: AGPL-3.0-only

"""Local AI module (docs/AI.md, docs/api-reference.md section 9 "AI"). Optional and off by default (CB_AI_ENABLED).

Everything stays on the hub host. The model runs in a separate, stateless sidecar container (`ai/`, `network_mode: none`)
reachable only through a 0600 Unix socket; this module is the hub side:

- `ai_embeddings`: one row per asset: the unit-norm image embedding of its 256-px hub thumbnail (float16 LE BLOB), a
  64-bit perceptual hash and a Laplacian blur score. `ai_failures`: thumbnails the sidecar could not process, with
  backoff. Both tables carry tombstone-blocking triggers and are covered by the `ai` purge hook (docs/MODULES.md
  section 6); trigger `ai_tomb_purge` also deletes a new tombstone's rows in the same statement, so the purge holds
  even under a hub that does not load this module (rollback, module switched off).
- The indexer (one background thread) sends thumbnails to the sidecar in batches and stores the results. It does
  nothing unless AI is enabled (opt-in, kv `ai:enabled`), and it pauses while visibility is expired (docs/api-reference.md section 5b):
  results computed while visibility expired are discarded.
- Device routes (all `visual`, so 423 while visibility is expired): text search, similar photos, duplicate groups,
  blurry photos, status, settings and a one-action wipe. They only ever list assets that are in the index and not
  tombstoned, re-checked in SQL at response time, whatever the in-memory vector cache holds.
- Nothing is ever deleted, hidden or changed in Apple Photos: duplicate and blur review are lists only.

Faces are not implemented: they need a separate, explicit consent step (ADR section 6).

Configuration (config.py `Settings`): `ai_enabled` (`CB_AI_ENABLED=true`) registers the module at hub start;
`ai_socket` (`CB_AI_SOCKET`) is the sidecar socket path. Registering the module creates its tables at the
next start (module schema `ai` v1): that is a schema change, so back up the database before enabling it.

numpy is imported lazily: a hub without the module (the default) does not need it.
"""

from __future__ import annotations

import asyncio
import json
import logging
import os
import socket
import stat
import struct
import threading
import time
from pathlib import Path
from typing import Any

from fastapi import APIRouter, Query
from pydantic import BaseModel, ConfigDict

from . import HubModule, ModuleRegistry, PurgeHook

log = logging.getLogger("cloudbridge.ai")

MODULE_ID = "ai"
MODULE_SCHEMA_VERSION = 1
KV_ENABLED = "ai:enabled"
TABLES = ("ai_embeddings", "ai_failures")

# Sidecar wire protocol (ai/cloudbridge_ai/protocol.py is the other end): a frame is a 4-byte big-endian header length,
# a UTF-8 JSON header, then the binary blobs whose byte lengths the header lists under "blobs".
PROTOCOL_VERSION = 1
MAX_HEADER_BYTES = 64 * 1024
MAX_BLOB_BYTES = 1024 * 1024
MAX_BLOBS = 256

BATCH = 64
MAX_THUMB_BYTES = 512 * 1024
QUERY_MAX_CHARS = 256
SEARCH_MAX_LIMIT = 100
RELOAD_AFTER_ADD_S = 60.0      # new rows reach the search cache within this; purges drop it immediately
PHASH_MAX_DISTANCE = 6         # duplicates: pHash Hamming distance <= 6 ...
DUPLICATE_MIN_COSINE = 0.92    # ... and embedding cosine >= 0.92
DUPLICATE_MAX_BUCKET = 4000
BLUR_DEFAULT_THRESHOLD = 60.0  # Laplacian variance on the 256-px thumbnail; lower is blurrier
FAILURE_BACKOFF_MAX_S = 86400.0


def _np():
    try:
        import numpy
    except ImportError as e:  # pragma: no cover - the test image always has it
        raise RuntimeError("the ai module needs numpy (hub/requirements.txt)") from e
    return numpy


# ---- schema (module `ai` v1) -----------------------------------------------------------------------------------
_SCHEMA_V1 = (
    """CREATE TABLE IF NOT EXISTS ai_embeddings (
        asset_id TEXT PRIMARY KEY,
        model TEXT NOT NULL,
        dim INTEGER NOT NULL,
        vec BLOB NOT NULL,
        phash INTEGER,
        blur REAL,
        thumb_etag TEXT,
        created_at REAL NOT NULL
    ) WITHOUT ROWID""",
    "CREATE INDEX IF NOT EXISTS ai_embeddings_blur ON ai_embeddings (model, blur)",
    """CREATE TABLE IF NOT EXISTS ai_failures (
        asset_id TEXT PRIMARY KEY,
        attempts INTEGER NOT NULL,
        next_attempt_at REAL NOT NULL,
        thumb_etag TEXT
    ) WITHOUT ROWID""",
    *(f"CREATE TRIGGER IF NOT EXISTS tomb_block_{t}_{op[:3].lower()} BEFORE {op} ON {t} "
      "WHEN EXISTS (SELECT 1 FROM hidden_tombstones WHERE id = NEW.asset_id) BEGIN SELECT RAISE(IGNORE); END"
      for t in TABLES for op in ("INSERT", "UPDATE")),
    # Same rule as tomb_purge_tasks: a new tombstone removes the id's AI rows in the same statement, whichever hub
    # version writes it and whether or not this module is loaded.
    """CREATE TRIGGER IF NOT EXISTS ai_tomb_purge AFTER INSERT ON hidden_tombstones BEGIN
        DELETE FROM ai_embeddings WHERE asset_id = NEW.id;
        DELETE FROM ai_failures WHERE asset_id = NEW.id;
    END""",
)


def migrate(c, from_version: int) -> None:
    if from_version < 1:
        for stmt in _SCHEMA_V1:
            c.execute(stmt)


# ---- sidecar client ----------------------------------------------------------------------------------------------
class SidecarError(Exception):
    """The sidecar is unreachable, misconfigured or answered something invalid."""


def _recv_exact(sock: socket.socket, n: int) -> bytes:
    buf = bytearray()
    while len(buf) < n:
        chunk = sock.recv(min(n - len(buf), 1 << 20))
        if not chunk:
            raise SidecarError("connection closed")
        buf += chunk
    return bytes(buf)


def encode_frame(header: dict, blobs: list[bytes] = ()) -> bytes:
    blobs = list(blobs)
    hdr = json.dumps({**header, "blobs": [len(b) for b in blobs]}, separators=(",", ":")).encode()
    if len(hdr) > MAX_HEADER_BYTES or len(blobs) > MAX_BLOBS or any(len(b) > MAX_BLOB_BYTES for b in blobs):
        raise SidecarError("frame exceeds protocol limits")
    return struct.pack(">I", len(hdr)) + hdr + b"".join(blobs)


def read_frame(sock: socket.socket) -> tuple[dict, list[bytes]]:
    (n,) = struct.unpack(">I", _recv_exact(sock, 4))
    if n == 0 or n > MAX_HEADER_BYTES:
        raise SidecarError("bad header length")
    try:
        header = json.loads(_recv_exact(sock, n))
    except ValueError as e:
        raise SidecarError("bad header") from e
    sizes = header.get("blobs", []) if isinstance(header, dict) else None
    if not isinstance(sizes, list) or len(sizes) > MAX_BLOBS or \
            not all(isinstance(s, int) and 0 <= s <= MAX_BLOB_BYTES for s in sizes):
        raise SidecarError("bad blob list")
    return header, [_recv_exact(sock, s) for s in sizes]


class SidecarClient:
    """Blocking client, one connection per call. It refuses a socket path that is not a socket owned by this uid with
    mode 0600 (no group/other bits), so nothing else on the host can stand in for the sidecar or share it."""

    def __init__(self, path: str | os.PathLike, timeout: float = 60.0):
        self.path = str(path)
        self.timeout = timeout
        self._hello: dict | None = None

    def _check_socket(self) -> None:
        try:
            st = os.lstat(self.path)
        except OSError as e:
            raise SidecarError("socket missing") from e
        if not stat.S_ISSOCK(st.st_mode):
            raise SidecarError("not a socket")
        if st.st_uid != os.getuid() or st.st_mode & 0o077:
            raise SidecarError("socket must be owned by the hub user with mode 0600")

    def call(self, header: dict, blobs: list[bytes] = ()) -> tuple[dict, list[bytes]]:
        self._check_socket()
        frame = encode_frame(header, blobs)
        s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        s.settimeout(self.timeout)
        try:
            s.connect(self.path)
            s.sendall(frame)
            resp, out = read_frame(s)
        except OSError as e:
            raise SidecarError("sidecar unavailable") from e
        finally:
            s.close()
        if resp.get("ok") is not True:
            raise SidecarError(str(resp.get("error", "error"))[:64])
        return resp, out

    def hello(self, refresh: bool = False) -> dict:
        if self._hello is None or refresh:
            resp, _ = self.call({"op": "hello", "v": PROTOCOL_VERSION})
            model, dim = resp.get("model"), resp.get("dim")
            if not isinstance(model, str) or not model or not isinstance(dim, int) or not 16 <= dim <= 4096:
                raise SidecarError("bad hello")
            self._hello = {"model": model[:200], "dim": dim, "device": str(resp.get("device", ""))[:16]}
        return self._hello

    def embed_images(self, jpegs: list[bytes]) -> list[dict | None]:
        """Per input: {"vec": float32 array, "phash": int (signed 64-bit), "blur": float}, or None if the sidecar
        could not process that image."""
        np = _np()
        dim = self.hello()["dim"]
        resp, blobs = self.call({"op": "embed_images", "v": PROTOCOL_VERSION}, jpegs)
        items = resp.get("items")
        if not isinstance(items, list) or len(items) != len(jpegs):
            raise SidecarError("bad response")
        out: list[dict | None] = []
        bi = 0
        for it in items:
            if not isinstance(it, dict) or it.get("ok") is not True:
                out.append(None)
                continue
            if bi >= len(blobs) or len(blobs[bi]) != 4 * dim:
                raise SidecarError("bad vector")
            vec = np.frombuffer(blobs[bi], dtype="<f4").astype(np.float32)
            bi += 1
            ph, bl = it.get("phash"), it.get("blur")
            try:
                ph_int = int(ph, 16) if isinstance(ph, str) and len(ph) == 16 else None
            except ValueError:
                ph_int = None
            if ph_int is not None and ph_int >= 1 << 63:
                ph_int -= 1 << 64  # stored as SQLite's signed 64-bit INTEGER
            out.append({"vec": _unit(vec), "phash": ph_int,
                        "blur": float(bl) if isinstance(bl, (int, float)) and bl == bl and bl >= 0 else None})
        if bi != len(blobs):
            raise SidecarError("bad response")
        return out

    def embed_text(self, text: str):
        np = _np()
        dim = self.hello()["dim"]
        _, blobs = self.call({"op": "embed_text", "v": PROTOCOL_VERSION, "text": text})
        if len(blobs) != 1 or len(blobs[0]) != 4 * dim:
            raise SidecarError("bad vector")
        return _unit(np.frombuffer(blobs[0], dtype="<f4").astype(np.float32))


def _unit(v):
    np = _np()
    n = float(np.linalg.norm(v))
    if not np.isfinite(n) or n == 0.0:
        raise SidecarError("degenerate vector")
    return (v / n).astype(np.float32)


# ---- in-memory vector cache --------------------------------------------------------------------------------------
class VectorIndex:
    """float32 matrix of every current-model embedding, for brute-force cosine search (112k x 768 is ~330 MB and
    ~10 ms per query on the GB10 CPU). It is only a cache: every result is re-checked in SQL. A purge or wipe drops it
    at once (no hidden asset's vector stays in memory); new rows are picked up at most RELOAD_AFTER_ADD_S later."""

    def __init__(self) -> None:
        self._lock = threading.Lock()
        self._snap: tuple | None = None   # (model, ids, matrix, phashes, row_of)
        self._loaded_at = 0.0
        self._added = False
        self.generation = 0

    def invalidate(self) -> None:
        with self._lock:
            self._snap = None
            self.generation += 1

    def note_added(self) -> None:
        self._added = True

    def get(self, db, model: str):
        with self._lock:
            snap = self._snap
            fresh = snap is not None and snap[0] == model and not (
                self._added and time.monotonic() - self._loaded_at >= RELOAD_AFTER_ADD_S)
            if fresh:
                return snap
            gen = self.generation
        snap = self._load(db, model)
        with self._lock:
            if self.generation == gen:  # no purge raced with the load; otherwise serve it once, uncached
                self._snap, self._loaded_at, self._added = snap, time.monotonic(), False
        return snap

    @staticmethod
    def _load(db, model: str):
        np = _np()
        rows = db.all("SELECT asset_id, dim, vec, phash FROM ai_embeddings WHERE model=? ORDER BY asset_id",
                      (model,))
        dims = {r["dim"] for r in rows}
        if not rows or len(dims) != 1:
            return (model, [], np.zeros((0, 1), np.float32), np.zeros(0, np.int64), {})
        dim = dims.pop()
        ids = [r["asset_id"] for r in rows]
        mat = np.frombuffer(b"".join(r["vec"] for r in rows), dtype="<f2").reshape(len(rows), dim).astype(np.float32)
        ph = np.array([0 if r["phash"] is None else r["phash"] for r in rows], dtype=np.int64)
        return (model, ids, mat, ph, {a: i for i, a in enumerate(ids)})


def top_k(mat, q, k: int, exclude: int | None = None) -> list[tuple[int, float]]:
    np = _np()
    n = mat.shape[0]
    if n == 0 or k <= 0:
        return []
    scores = mat @ q
    if exclude is not None:
        scores[exclude] = -np.inf
    k = min(k, n)
    idx = np.argpartition(-scores, k - 1)[:k]
    idx = idx[np.argsort(-scores[idx], kind="stable")]
    return [(int(i), float(scores[i])) for i in idx if np.isfinite(scores[i])]


def duplicate_groups(ids: list[str], mat, phashes, has_phash) -> list[list[int]]:
    """Groups (row indices) of near-duplicates: pHash Hamming distance <= PHASH_MAX_DISTANCE and cosine >=
    DUPLICATE_MIN_COSINE, joined transitively. Candidates come from 8 bands of 8 bits: two hashes within distance 7
    share at least one band exactly (pigeonhole), so no pair within the threshold is missed. Oversized buckets (for
    example thousands of uniform black frames) are compared in DUPLICATE_MAX_BUCKET-sized blocks."""
    np = _np()
    n = len(ids)
    parent = list(range(n))

    def find(x):
        while parent[x] != x:
            parent[x] = parent[parent[x]]
            x = parent[x]
        return x

    u = phashes.astype(np.uint64)
    valid = np.nonzero(has_phash)[0]
    seen_pairs = 0
    for band in range(8):
        keys = ((u[valid] >> np.uint64(8 * band)) & np.uint64(0xFF)).astype(np.int64)
        order = np.argsort(keys, kind="stable")
        sk = keys[order]
        bounds = np.flatnonzero(np.diff(sk)) + 1
        for grp in np.split(valid[order], bounds):
            if len(grp) < 2:
                continue
            for s in range(0, len(grp), DUPLICATE_MAX_BUCKET):
                blk = grp[s:s + DUPLICATE_MAX_BUCKET]
                ham = np.bitwise_count(u[blk][:, None] ^ u[blk][None, :])
                cos = mat[blk] @ mat[blk].T
                ii, jj = np.nonzero(np.triu((ham <= PHASH_MAX_DISTANCE) & (cos >= DUPLICATE_MIN_COSINE), 1))
                seen_pairs += len(ii)
                for a, b in zip(blk[ii].tolist(), blk[jj].tolist()):
                    ra, rb = find(a), find(b)
                    if ra != rb:
                        parent[max(ra, rb)] = min(ra, rb)
    groups: dict[int, list[int]] = {}
    for i in valid.tolist():
        groups.setdefault(find(i), []).append(i)
    return [g for g in groups.values() if len(g) > 1]


# ---- the indexer -------------------------------------------------------------------------------------------------
class Indexer:
    """Embeds thumbnails through the sidecar. `run_once` processes one batch and returns what it did; the thread
    calls it in a loop with backoff. All database writes are guarded by the tombstone triggers and re-check that the
    asset and its thumbnail are unchanged, so a hide or a new thumbnail that races with a batch is never overwritten."""

    def __init__(self, ctx, client: SidecarClient | None, index: VectorIndex, batch: int = BATCH,
                 clock=time.time):
        self.ctx, self.client, self.index, self.batch, self.clock = ctx, client, index, batch, clock
        self._cursor = ""
        self.state = "idle"
        self._stop = threading.Event()
        self._thread: threading.Thread | None = None

    def enabled(self) -> bool:
        return self.ctx.db.kv_get(KV_ENABLED) == "true"

    def _select(self, model: str, now: float) -> list:
        nt = self.ctx.not_tombstoned("a.id")
        return self.ctx.db.all(
            "SELECT a.id, a.thumb_etag FROM assets a "
            "LEFT JOIN ai_embeddings e ON e.asset_id=a.id "
            "LEFT JOIN ai_failures f ON f.asset_id=a.id "
            f"WHERE a.id > ? AND a.has_thumb=1 AND {nt} "
            "AND (e.asset_id IS NULL OR e.model<>? OR e.thumb_etag IS NOT a.thumb_etag) "
            "AND (f.asset_id IS NULL OR f.next_attempt_at<=? OR f.thumb_etag IS NOT a.thumb_etag) "
            "ORDER BY a.id LIMIT ?", (self._cursor, model, now, self.batch))

    def collect_garbage(self) -> int:
        """Rows of assets that left the library (deleted, not hidden: hides are purged by the hook and trigger)."""
        with self.ctx.db.tx() as c:
            n = sum(c.execute(f"DELETE FROM {t} WHERE asset_id NOT IN (SELECT id FROM assets)").rowcount
                    for t in TABLES)
        if n:
            self.index.invalidate()
        return n

    def run_once(self) -> dict:
        if not self.enabled():
            self.state = "disabled"
            return {"state": self.state, "embedded": 0, "failed": 0}
        if self.ctx.vis.expired():
            self.state = "paused_visibility"
            return {"state": self.state, "embedded": 0, "failed": 0}
        if self.client is None:
            self.state = "sidecar_unconfigured"
            return {"state": self.state, "embedded": 0, "failed": 0}
        try:
            model = self.client.hello()["model"]
        except SidecarError:
            self.state = "sidecar_unavailable"
            return {"state": self.state, "embedded": 0, "failed": 0}
        now = self.clock()
        rows = self._select(model, now)
        if not rows and self._cursor:
            self._cursor = ""
            self.collect_garbage()
            rows = self._select(model, now)
        if not rows:
            self.state = "idle"
            return {"state": self.state, "embedded": 0, "failed": 0}
        self._cursor = rows[-1]["id"]
        blobs, keep, failed = [], [], []
        for r in rows:
            try:
                p = self.ctx.st.thumb_path(r["id"])
                if os.path.getsize(p) > MAX_THUMB_BYTES:
                    raise OSError("thumbnail too large")
                blobs.append(Path(p).read_bytes())
                keep.append(r)
            except Exception:  # noqa: BLE001 - missing/unreadable thumbnail: back off, never log the id
                failed.append(r)
        try:
            results = self.client.embed_images(blobs) if blobs else []
        except SidecarError:
            self._cursor = ""  # retry the same batch later
            self.client._hello = None
            self.state = "sidecar_unavailable"
            return {"state": self.state, "embedded": 0, "failed": 0}
        if self.ctx.vis.expired():  # expired while the sidecar worked: store nothing
            self._cursor = ""
            self.state = "paused_visibility"
            return {"state": self.state, "embedded": 0, "failed": 0}
        dim = self.client.hello()["dim"]
        np = _np()
        embedded = 0
        with self.ctx.db.tx() as c:
            for r, res in zip(keep, results):
                if res is None:
                    failed.append(r)
                    continue
                vec = np.asarray(res["vec"], dtype="<f2").tobytes()
                n = c.execute(
                    "INSERT OR REPLACE INTO ai_embeddings(asset_id,model,dim,vec,phash,blur,thumb_etag,created_at) "
                    "SELECT ?,?,?,?,?,?,?,? WHERE EXISTS (SELECT 1 FROM assets WHERE id=? AND has_thumb=1 "
                    "AND thumb_etag IS ?)",
                    (r["id"], model, dim, vec, res["phash"], res["blur"], r["thumb_etag"], now, r["id"],
                     r["thumb_etag"])).rowcount
                if n:
                    embedded += 1
                    c.execute("DELETE FROM ai_failures WHERE asset_id=?", (r["id"],))
            for r in failed:
                prev = c.execute("SELECT attempts FROM ai_failures WHERE asset_id=?", (r["id"],)).fetchone()
                attempts = (prev[0] if prev else 0) + 1
                c.execute("INSERT OR REPLACE INTO ai_failures(asset_id,attempts,next_attempt_at,thumb_etag) "
                          "SELECT ?,?,?,? WHERE EXISTS (SELECT 1 FROM assets WHERE id=?)",
                          (r["id"], attempts, now + min(FAILURE_BACKOFF_MAX_S, 60.0 * 2 ** min(attempts, 20)),
                           r["thumb_etag"], r["id"]))
        if embedded:
            self.index.note_added()
        if failed:
            self.ctx.audit("ai_index_failures", None, "retry_later", count=len(failed))
        self.state = "indexing"
        return {"state": self.state, "embedded": embedded, "failed": len(failed)}

    # ---- thread ----
    def start(self) -> None:
        if self._thread is None:
            self._thread = threading.Thread(target=self._loop, name="cloudbridge-ai-indexer", daemon=True)
            self._thread.start()

    def stop(self) -> None:
        self._stop.set()

    def _loop(self) -> None:
        backoff = 5.0
        while not self._stop.is_set():
            try:
                res = self.run_once()
            except Exception:  # noqa: BLE001 - never kill the thread; never log ids
                log.exception("ai indexer pass failed")
                res = {"state": "error", "embedded": 0, "failed": 0}
            if res["state"] == "indexing":
                backoff = 5.0
                continue
            if res["state"] in ("sidecar_unavailable", "error"):
                self._stop.wait(backoff)
                backoff = min(backoff * 2, 300.0)
            else:
                self._stop.wait(30.0)


# ---- the module ----------------------------------------------------------------------------------------------------
class SettingsIn(BaseModel):
    model_config = ConfigDict(extra="forbid")
    enabled: bool


def make_module(socket_path: str | os.PathLike | None = None, start_worker: bool = True,
                client: SidecarClient | None = None) -> HubModule:
    _np()  # fail at start-up, not at the first request, if numpy is missing
    index = VectorIndex()
    if client is None and socket_path:
        client = SidecarClient(socket_path)
    state: dict[str, Any] = {}

    def purge_rows(c, ids):
        index.invalidate()  # before and after: a concurrent load must not keep a hidden vector
        q = ",".join("?" * len(ids))
        for t in TABLES:
            c.execute(f"DELETE FROM {t} WHERE asset_id IN ({q})", ids)
        index.invalidate()

    def rows_present(c, aid):
        return any(c.execute(f"SELECT 1 FROM {t} WHERE asset_id=?", (aid,)).fetchone() for t in TABLES)

    def stale_ids(c):
        return [r[0] for r in c.execute(" UNION ".join(
            f"SELECT x.asset_id FROM {t} x JOIN hidden_tombstones h ON h.id=x.asset_id" for t in TABLES))]

    hook = PurgeHook(kind="ai", columns=tuple((t, "asset_id") for t in TABLES), purge_rows=purge_rows,
                     rows_present=rows_present, stale_ids=stale_ids)

    def build(ctx):
        indexer = Indexer(ctx, client, index)
        state["indexer"], state["ctx"], state["index"] = indexer, ctx, index
        dev = APIRouter()
        nt = ctx.not_tombstoned

        def model_or_503() -> str:
            if client is None:
                raise ctx.err(503, "ai_unavailable", "local AI is not configured on this hub")
            try:
                return client.hello()["model"]
            except SidecarError:
                raise ctx.err(503, "ai_unavailable", "local AI is not available right now")

        def require_enabled() -> None:
            if not indexer.enabled():
                raise ctx.err(409, "ai_disabled", "local AI is switched off")

        def summaries(ranked: list[tuple[str, float]], model: str, limit: int) -> list[dict]:
            """Asset summaries for ranked ids, in rank order, keeping only ids that are still in the index for this
            model and not tombstoned (checked here, whatever the cache held)."""
            out: list[dict] = []
            for s in range(0, len(ranked), 500):
                part = ranked[s:s + 500]
                q = ",".join("?" * len(part))
                rows = ctx.db.all(
                    "SELECT a.id, a.created_at, a.media_type, a.width, a.height, a.duration_s, a.favorite "
                    f"FROM assets a JOIN ai_embeddings e ON e.asset_id=a.id AND e.model=? "
                    f"WHERE a.id IN ({q}) AND {nt('a.id')}", (model, *[i for i, _ in part]))
                by_id = {r["id"]: r for r in rows}
                for aid, score in part:
                    r = by_id.get(aid)
                    if r is not None:
                        out.append({"id": r["id"], "created_at": r["created_at"], "media_type": r["media_type"],
                                    "width": r["width"], "height": r["height"], "duration_s": r["duration_s"],
                                    "favorite": bool(r["favorite"]), "score": round(score, 4)})
                        if len(out) >= limit:
                            return out
            return out

        @dev.get("/status")
        async def status():
            model = None
            if client is not None:
                try:
                    model = (await asyncio.to_thread(client.hello, True))["model"]
                except SidecarError:
                    model = None
            eligible = ctx.db.one(f"SELECT COUNT(*) AS n FROM assets a WHERE a.has_thumb=1 AND {nt('a.id')}")["n"]
            indexed = ctx.db.one(f"SELECT COUNT(*) AS n FROM ai_embeddings e JOIN assets a ON a.id=e.asset_id "
                                 f"WHERE e.model=? AND {nt('a.id')}", (model or "",))["n"] if model else 0
            return {"enabled": indexer.enabled(), "sidecar": "ready" if model else "unavailable", "model": model,
                    "state": indexer.state, "indexed": indexed, "eligible": eligible, "faces": "not_available"}

        @dev.put("/settings")
        async def put_settings(body: SettingsIn):
            ctx.db.kv_set(KV_ENABLED, "true" if body.enabled else "false")
            ctx.audit("ai_settings", None, "ok", reason="enabled" if body.enabled else "disabled")
            return {"enabled": body.enabled}

        @dev.delete("/index")
        async def wipe():
            """One action removes every AI row of every asset (the sidecar keeps nothing)."""
            with ctx.db.tx() as c:
                n = sum(c.execute(f"DELETE FROM {t}").rowcount for t in TABLES)
            index.invalidate()
            if not ctx.db.checkpoint():
                ctx.audit("wal_checkpoint_busy", None, "retry_later")
            ctx.audit("ai_index_wiped", None, "ok", count=n)
            return {"deleted": n}

        @dev.get("/search")
        async def search(q: str = Query(min_length=1, max_length=QUERY_MAX_CHARS),
                         limit: int = Query(default=50, ge=1, le=SEARCH_MAX_LIMIT)):
            require_enabled()
            text = " ".join(q.split())
            if not text:
                raise ctx.err(400, "invalid", "empty query")
            model = model_or_503()
            try:
                qv = await asyncio.to_thread(client.embed_text, text)
            except SidecarError:
                raise ctx.err(503, "ai_unavailable", "local AI is not available right now")
            _, ids, mat, _, _ = await asyncio.to_thread(index.get, ctx.db, model)
            if mat.shape[0] == 0 or mat.shape[1] != qv.shape[0]:
                return {"items": [], "model": model}
            ranked = [(ids[i], s) for i, s in top_k(mat, qv, limit * 2 + 20)]
            return {"items": summaries(ranked, model, limit), "model": model}

        @dev.get("/similar/{asset_id}")
        async def similar(asset_id: str, limit: int = Query(default=50, ge=1, le=SEARCH_MAX_LIMIT)):
            require_enabled()
            ctx.get_asset(asset_id)  # 404 for unknown or tombstoned, never echoing the id
            model = model_or_503()
            _, ids, mat, _, row_of = await asyncio.to_thread(index.get, ctx.db, model)
            i = row_of.get(asset_id)
            if i is None:
                row = ctx.db.one("SELECT 1 FROM ai_embeddings WHERE asset_id=? AND model=?", (asset_id, model))
                raise ctx.err(409, "pending", "this photo is not indexed yet" if row is None else
                              "the search index is refreshing")
            ranked = [(ids[j], s) for j, s in top_k(mat, mat[i].copy(), limit * 2 + 20, exclude=i)]
            return {"items": summaries(ranked, model, limit), "model": model}

        @dev.get("/duplicates")
        async def duplicates(offset: int = Query(default=0, ge=0, le=1_000_000),
                             limit: int = Query(default=20, ge=1, le=100)):
            """Groups of near-identical photos, largest first. A list for review only: nothing is ever deleted."""
            require_enabled()
            model = model_or_503()
            snap = await asyncio.to_thread(index.get, ctx.db, model)
            cache = state.get("dups")
            if cache is None or cache[0] is not snap:
                _, ids, mat, ph, _ = snap
                has = await asyncio.to_thread(_has_phash, ctx.db, model, ids)
                groups = await asyncio.to_thread(duplicate_groups, ids, mat, ph, has)
                groups = [[ids[i] for i in g] for g in groups]
                groups.sort(key=lambda g: (-len(g), min(g)))
                state["dups"] = cache = (snap, groups)
            groups = cache[1]
            out = []
            pos = offset
            while pos < len(groups) and len(out) < limit:
                items = summaries([(a, 1.0) for a in groups[pos]], model, 10_000)
                pos += 1
                if len(items) > 1:
                    out.append({"items": [{k: v for k, v in it.items() if k != "score"} for it in items]})
            return {"groups": out, "next_offset": pos if pos < len(groups) else None}

        @dev.get("/blurry")
        async def blurry(threshold: float = Query(default=BLUR_DEFAULT_THRESHOLD, ge=0, le=100000),
                         offset: int = Query(default=0, ge=0, le=1_000_000),
                         limit: int = Query(default=50, ge=1, le=200)):
            """Photos whose thumbnail is likely out of focus, blurriest first. A list for review only."""
            require_enabled()
            model = model_or_503()
            rows = ctx.db.all(
                "SELECT a.id, a.created_at, a.media_type, a.width, a.height, a.duration_s, a.favorite, e.blur "
                "FROM ai_embeddings e JOIN assets a ON a.id=e.asset_id "
                f"WHERE e.model=? AND e.blur IS NOT NULL AND e.blur < ? AND {nt('a.id')} "
                "ORDER BY e.blur, e.asset_id LIMIT ? OFFSET ?", (model, threshold, limit + 1, offset))
            items = [{"id": r["id"], "created_at": r["created_at"], "media_type": r["media_type"],
                      "width": r["width"], "height": r["height"], "duration_s": r["duration_s"],
                      "favorite": bool(r["favorite"]), "blur": round(r["blur"], 2)} for r in rows[:limit]]
            return {"items": items, "next_offset": offset + limit if len(rows) > limit else None}

        if start_worker and client is not None:
            indexer.start()
        return dev, None

    mod = HubModule(id=MODULE_ID, build=build, visual=True, purge=(hook,), schema_version=MODULE_SCHEMA_VERSION,
                    migrate=migrate)
    mod.ai_state = state  # tests and operators reach the indexer and cache through this
    return mod


def _has_phash(db, model: str, ids: list[str]):
    np = _np()
    have = {r[0] for r in db.all("SELECT asset_id FROM ai_embeddings WHERE model=? AND phash IS NOT NULL", (model,))}
    return np.array([a in have for a in ids], dtype=bool)


def ensure_registered(registry: ModuleRegistry, settings: Any) -> HubModule | None:
    """Registration at hub start: only with `Settings.ai_enabled` (CB_AI_ENABLED=true; off by default, the module
    creates its own tables). The sidecar socket is `Settings.ai_socket` (CB_AI_SOCKET)."""
    if not settings.ai_enabled:
        return None
    existing = registry.get(MODULE_ID)
    if existing is not None:
        return existing
    return registry.register(make_module(socket_path=settings.ai_socket or None))
