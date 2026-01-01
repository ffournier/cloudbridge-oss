# SPDX-FileCopyrightText: 2026 CloudBridge contributors
# SPDX-License-Identifier: AGPL-3.0-only

"""SQLite store (WAL, one writer process). All access goes through Database, guarded by one lock."""

from __future__ import annotations

import os
import sqlite3
import threading
import time
from contextlib import contextmanager
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Iterator

# v1 -> v2 is additive only (new table job_watchers, new index uploads_state_updated); no data is rewritten.
# v2 -> v3 (hub 0.2.0, docs/api-reference.md section 5b) is additive only: tables hidden_tombstones, revocations,
# visibility_sweeps, visibility_sweep_ids, hidden_albums; tombstone-blocking triggers; nullable columns
# clients.stepup_public_key and clients.paired_revoke_seq; kv revocations_floor and the revocations AUTOINCREMENT
# start. No existing row is rewritten. Hub 0.1.x can still open a v3 database, and the triggers keep it from
# writing tombstoned ids back.
# v3 -> v4 (hub 0.2.1) is additive only: table purge_queue, the persistent at-rest cleanup queue for
# tombstoned ids (files, cache_entries, photos_asset_id references), retried with backoff until verifiably done.
# v4 -> v5 (hub 0.3.0) is additive only: tables tasks and task_assets (module task queue,
# docs/api-reference.md section 5c) with tombstone-blocking triggers on task_assets; trigger tomb_purge_tasks (a new tombstone
# deletes every task that references the id, in the same statement, whichever hub version writes the tombstone);
# triggers that null a tombstoned uploads/jobs photos_asset_id; nine nullable assets columns for the Apple Photos
# viewer (modified_at, has_adjustments, adjustment_format, burst_id, represents_burst, playback_style, source_type,
# has_live_video, place_id). No existing row is rewritten. Hub 0.2.x opens a v5 database unchanged: it ignores the new
# tables and columns, sets user_version back to 4, and the triggers keep working under it.
SCHEMA_VERSION = 5

SCHEMA = """
CREATE TABLE IF NOT EXISTS clients (
    id TEXT PRIMARY KEY,
    role TEXT NOT NULL CHECK (role IN ('device','connector')),
    name TEXT NOT NULL,
    device_name TEXT,
    platform TEXT,
    app_version TEXT,
    token_hash TEXT NOT NULL UNIQUE,
    created_at TEXT NOT NULL,
    revoked_at TEXT,
    last_seen TEXT
);

CREATE TABLE IF NOT EXISTS pair_codes (
    code_hash TEXT PRIMARY KEY,
    role TEXT NOT NULL,
    name TEXT NOT NULL,
    expires_at REAL NOT NULL,
    used_at TEXT
);

CREATE TABLE IF NOT EXISTS assets (
    id TEXT PRIMARY KEY,
    created_at TEXT NOT NULL,
    media_type TEXT NOT NULL,
    subtypes TEXT NOT NULL DEFAULT '[]',
    subtype_mask INTEGER NOT NULL DEFAULT 0,
    width INTEGER,
    height INTEGER,
    duration_s REAL,
    favorite INTEGER NOT NULL DEFAULT 0,
    filename TEXT,
    uti TEXT,
    file_size INTEGER,
    exif TEXT,
    lat REAL,
    lon REAL,
    has_thumb INTEGER NOT NULL DEFAULT 0,
    thumb_etag TEXT,
    thumb_size INTEGER NOT NULL DEFAULT 0,
    original_cached INTEGER NOT NULL DEFAULT 0,
    updated_at TEXT NOT NULL
) WITHOUT ROWID;
CREATE INDEX IF NOT EXISTS assets_order ON assets (created_at DESC, id DESC);
CREATE INDEX IF NOT EXISTS assets_missing_thumb ON assets (id) WHERE has_thumb = 0;

CREATE TABLE IF NOT EXISTS albums (
    id TEXT PRIMARY KEY,
    title TEXT,
    kind TEXT NOT NULL DEFAULT 'album',
    parent_id TEXT,
    cover_id TEXT
);

CREATE TABLE IF NOT EXISTS album_members (
    album_id TEXT NOT NULL,
    asset_id TEXT NOT NULL,
    PRIMARY KEY (album_id, asset_id)
) WITHOUT ROWID;
CREATE INDEX IF NOT EXISTS album_members_asset ON album_members (asset_id);

CREATE TABLE IF NOT EXISTS cache_entries (
    kind TEXT NOT NULL CHECK (kind IN ('preview','original')),
    asset_id TEXT NOT NULL,
    size INTEGER NOT NULL,
    sha256 TEXT NOT NULL,
    content_type TEXT NOT NULL,
    filename TEXT,
    last_access REAL NOT NULL,
    PRIMARY KEY (kind, asset_id)
);
CREATE INDEX IF NOT EXISTS cache_lru ON cache_entries (kind, last_access);

CREATE TABLE IF NOT EXISTS jobs (
    id TEXT PRIMARY KEY,
    kind TEXT NOT NULL CHECK (kind IN ('fetch_preview','fetch_original','import_upload')),
    asset_id TEXT,
    upload_id TEXT,
    state TEXT NOT NULL CHECK (state IN ('pending','running','done','failed')),
    error TEXT,
    photos_asset_id TEXT,
    lease_expires_at REAL,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS jobs_state ON jobs (state, created_at);
CREATE INDEX IF NOT EXISTS jobs_asset ON jobs (kind, asset_id, state);

CREATE TABLE IF NOT EXISTS uploads (
    id TEXT PRIMARY KEY,
    client_id TEXT NOT NULL,
    sha256 TEXT NOT NULL,
    size INTEGER NOT NULL,
    filename TEXT,
    mime TEXT,
    captured_at TEXT,
    media_type TEXT,
    device_media_id TEXT,
    state TEXT NOT NULL,
    received_bytes INTEGER NOT NULL DEFAULT 0,
    error TEXT,
    photos_asset_id TEXT,
    file_deleted INTEGER NOT NULL DEFAULT 0,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL,
    UNIQUE (client_id, sha256)
);
CREATE INDEX IF NOT EXISTS uploads_client_updated ON uploads (client_id, updated_at);
CREATE INDEX IF NOT EXISTS uploads_state_updated ON uploads (state, updated_at);

-- v2: which clients may read a job's status (GET /api/v1/jobs/{id} is scoped to them).
CREATE TABLE IF NOT EXISTS job_watchers (
    job_id TEXT NOT NULL,
    client_id TEXT NOT NULL,
    PRIMARY KEY (job_id, client_id)
) WITHOUT ROWID;

CREATE TABLE IF NOT EXISTS kv (
    key TEXT PRIMARY KEY,
    value TEXT
);

-- v3: visibility enforcement (docs/api-reference.md section 5b). Ordinary-namespace asset ids known to be hidden.
CREATE TABLE IF NOT EXISTS hidden_tombstones (
    id TEXT PRIMARY KEY,
    revoke_seq INTEGER NOT NULL,
    created_at TEXT,
    -- connector snapshot time (ms since epoch) of the newest op that hid this id; an un-tombstone must be newer
    generation INTEGER NOT NULL DEFAULT 0,
    -- consecutive final sweeps that did not list this id while it was kept (stale); used for pruning
    absent_sweeps INTEGER NOT NULL DEFAULT 0
) WITHOUT ROWID;
CREATE INDEX IF NOT EXISTS hidden_tombstones_seq ON hidden_tombstones (revoke_seq);

-- v4: persistent cleanup queue. A row is enqueued in the same transaction as the tombstone and removed only when every
-- artifact of the id (thumbnail, preview and original files, cache_entries rows, photos_asset_id references) is
-- verifiably gone. Times are RFC 3339 UTC (fixed width, so they compare as text).
CREATE TABLE IF NOT EXISTS purge_queue (
    asset_id TEXT PRIMARY KEY,
    kinds TEXT,
    attempts INTEGER NOT NULL DEFAULT 0,
    next_attempt_at TEXT NOT NULL,
    last_error_category TEXT,
    created_at TEXT NOT NULL
) WITHOUT ROWID;
CREATE INDEX IF NOT EXISTS purge_queue_due ON purge_queue (next_attempt_at);

-- v3: albums emptied by a hide (all their members were tombstoned) are not shown to devices.
CREATE TABLE IF NOT EXISTS hidden_albums (
    album_id TEXT PRIMARY KEY
) WITHOUT ROWID;

-- v3: rows for tombstoned ids can never be (re)written, by any code: this hub, or an older hub (0.1.x) after a
-- rollback. RAISE(IGNORE) silently skips the offending row; the rest of the statement proceeds.
CREATE TRIGGER IF NOT EXISTS tomb_block_assets_ins BEFORE INSERT ON assets
    WHEN EXISTS (SELECT 1 FROM hidden_tombstones WHERE id = NEW.id) BEGIN SELECT RAISE(IGNORE); END;
CREATE TRIGGER IF NOT EXISTS tomb_block_assets_upd BEFORE UPDATE ON assets
    WHEN EXISTS (SELECT 1 FROM hidden_tombstones WHERE id = NEW.id) BEGIN SELECT RAISE(IGNORE); END;
CREATE TRIGGER IF NOT EXISTS tomb_block_members_ins BEFORE INSERT ON album_members
    WHEN EXISTS (SELECT 1 FROM hidden_tombstones WHERE id = NEW.asset_id) BEGIN SELECT RAISE(IGNORE); END;
CREATE TRIGGER IF NOT EXISTS tomb_block_members_upd BEFORE UPDATE ON album_members
    WHEN EXISTS (SELECT 1 FROM hidden_tombstones WHERE id = NEW.asset_id) BEGIN SELECT RAISE(IGNORE); END;
CREATE TRIGGER IF NOT EXISTS tomb_block_jobs_ins BEFORE INSERT ON jobs
    WHEN EXISTS (SELECT 1 FROM hidden_tombstones WHERE id = NEW.asset_id) BEGIN SELECT RAISE(IGNORE); END;
CREATE TRIGGER IF NOT EXISTS tomb_block_jobs_upd BEFORE UPDATE ON jobs
    WHEN EXISTS (SELECT 1 FROM hidden_tombstones WHERE id = NEW.asset_id) BEGIN SELECT RAISE(IGNORE); END;
CREATE TRIGGER IF NOT EXISTS tomb_block_cache_ins BEFORE INSERT ON cache_entries
    WHEN EXISTS (SELECT 1 FROM hidden_tombstones WHERE id = NEW.asset_id) BEGIN SELECT RAISE(IGNORE); END;
CREATE TRIGGER IF NOT EXISTS tomb_block_cache_upd BEFORE UPDATE ON cache_entries
    WHEN EXISTS (SELECT 1 FROM hidden_tombstones WHERE id = NEW.asset_id) BEGIN SELECT RAISE(IGNORE); END;
CREATE TRIGGER IF NOT EXISTS tomb_null_album_cover_ins AFTER INSERT ON albums
    WHEN EXISTS (SELECT 1 FROM hidden_tombstones WHERE id = NEW.cover_id)
    BEGIN UPDATE albums SET cover_id = NULL WHERE id = NEW.id; END;
CREATE TRIGGER IF NOT EXISTS tomb_null_album_cover_upd AFTER UPDATE OF cover_id ON albums
    WHEN EXISTS (SELECT 1 FROM hidden_tombstones WHERE id = NEW.cover_id)
    BEGIN UPDATE albums SET cover_id = NULL WHERE id = NEW.id; END;

-- v3: every tombstone and every asset deletion; seq is the device-facing revoke_seq.
CREATE TABLE IF NOT EXISTS revocations (
    seq INTEGER PRIMARY KEY AUTOINCREMENT,
    asset_id TEXT NOT NULL,
    reason TEXT,
    at TEXT
);
CREATE INDEX IF NOT EXISTS revocations_at ON revocations (at);

-- v3: chunks of an in-progress authoritative sweep (discarded after 5 min without a final chunk).
CREATE TABLE IF NOT EXISTS visibility_sweeps (
    sweep_id TEXT PRIMARY KEY,
    started_at REAL NOT NULL,
    next_seq INTEGER NOT NULL,
    start_revoke_seq INTEGER NOT NULL,
    id_count INTEGER NOT NULL DEFAULT 0,
    generation INTEGER NOT NULL
);
CREATE TABLE IF NOT EXISTS visibility_sweep_ids (
    sweep_id TEXT NOT NULL,
    id TEXT NOT NULL,
    PRIMARY KEY (sweep_id, id)
) WITHOUT ROWID;

-- v5: module task queue (docs/api-reference.md section 5c). kind is '<module>.<action>', validated against the module registry
-- in code (no CHECK, so a new module never needs a table rebuild). idempotency_key is stored namespaced by its
-- creator ('<client_id>:<key>', or 'hub:<key>'). payload and result are JSON text. Every asset a task touches is
-- listed in task_assets, which is what tombstones and purges act on; a task never stores asset ids anywhere else.
CREATE TABLE IF NOT EXISTS tasks (
    id TEXT PRIMARY KEY,
    kind TEXT NOT NULL,
    module TEXT NOT NULL,
    idempotency_key TEXT NOT NULL UNIQUE,
    client_id TEXT,
    state TEXT NOT NULL CHECK (state IN ('pending','running','done','failed')),
    payload TEXT NOT NULL DEFAULT '{}',
    result TEXT,
    error TEXT,
    content_sha256 TEXT,
    content_size INTEGER,
    content_type TEXT,
    -- the connector client that holds the lease; only it may upload content or complete the task
    leased_to TEXT,
    lease_expires_at REAL,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS tasks_state ON tasks (state, created_at);
CREATE INDEX IF NOT EXISTS tasks_client ON tasks (client_id);

CREATE TABLE IF NOT EXISTS task_assets (
    task_id TEXT NOT NULL,
    asset_id TEXT NOT NULL,
    PRIMARY KEY (task_id, asset_id)
) WITHOUT ROWID;
CREATE INDEX IF NOT EXISTS task_assets_asset ON task_assets (asset_id);

-- v5: same rule as the v3 triggers: a tombstoned id can never be linked to a task, by any code.
CREATE TRIGGER IF NOT EXISTS tomb_block_task_assets_ins BEFORE INSERT ON task_assets
    WHEN EXISTS (SELECT 1 FROM hidden_tombstones WHERE id = NEW.asset_id) BEGIN SELECT RAISE(IGNORE); END;
CREATE TRIGGER IF NOT EXISTS tomb_block_task_assets_upd BEFORE UPDATE ON task_assets
    WHEN EXISTS (SELECT 1 FROM hidden_tombstones WHERE id = NEW.asset_id) BEGIN SELECT RAISE(IGNORE); END;
-- v5: a new tombstone removes every task that references the id (and all of those tasks' links) in the same
-- statement. This also holds under hub 0.2.x after a rollback, which knows nothing about tasks.
CREATE TRIGGER IF NOT EXISTS tomb_purge_tasks AFTER INSERT ON hidden_tombstones BEGIN
    DELETE FROM tasks WHERE id IN (SELECT task_id FROM task_assets WHERE asset_id = NEW.id);
    DELETE FROM task_assets WHERE task_id IN (SELECT task_id FROM task_assets WHERE asset_id = NEW.id);
END;
-- v5: a photos_asset_id pointer to a tombstoned id is never kept (the code already nulls it; this is the rollback
-- guard, modelled on tomb_null_album_cover_*).
CREATE TRIGGER IF NOT EXISTS tomb_null_uploads_pid_ins AFTER INSERT ON uploads
    WHEN EXISTS (SELECT 1 FROM hidden_tombstones WHERE id = NEW.photos_asset_id)
    BEGIN UPDATE uploads SET photos_asset_id = NULL WHERE id = NEW.id; END;
CREATE TRIGGER IF NOT EXISTS tomb_null_uploads_pid_upd AFTER UPDATE OF photos_asset_id ON uploads
    WHEN EXISTS (SELECT 1 FROM hidden_tombstones WHERE id = NEW.photos_asset_id)
    BEGIN UPDATE uploads SET photos_asset_id = NULL WHERE id = NEW.id; END;
CREATE TRIGGER IF NOT EXISTS tomb_null_jobs_pid_ins AFTER INSERT ON jobs
    WHEN EXISTS (SELECT 1 FROM hidden_tombstones WHERE id = NEW.photos_asset_id)
    BEGIN UPDATE jobs SET photos_asset_id = NULL WHERE id = NEW.id; END;
CREATE TRIGGER IF NOT EXISTS tomb_null_jobs_pid_upd AFTER UPDATE OF photos_asset_id ON jobs
    WHEN EXISTS (SELECT 1 FROM hidden_tombstones WHERE id = NEW.photos_asset_id)
    BEGIN UPDATE jobs SET photos_asset_id = NULL WHERE id = NEW.id; END;
"""

# v5: nullable assets columns for the Apple Photos viewer, added with ALTER TABLE so that existing rows
# keep NULL. All optional in /connector/index; an older connector never sends them.
ASSET_V5_COLUMNS: tuple[tuple[str, str], ...] = (
    ("modified_at", "TEXT"),
    ("has_adjustments", "INTEGER"),
    ("adjustment_format", "TEXT"),
    ("burst_id", "TEXT"),
    ("represents_burst", "INTEGER"),
    ("playback_style", "TEXT"),
    ("source_type", "TEXT"),
    ("has_live_video", "INTEGER"),
    ("place_id", "TEXT"),
)


def _seed_v5(c: sqlite3.Connection) -> None:
    """Idempotent v5 step: the nullable assets columns (tables, indexes and triggers come from SCHEMA)."""
    cols = {r[1] for r in c.execute("PRAGMA table_info(assets)")}
    for name, typ in ASSET_V5_COLUMNS:
        if name not in cols:
            c.execute(f"ALTER TABLE assets ADD COLUMN {name} {typ}")


def _seed_v3(c: sqlite3.Connection) -> None:
    """Idempotent v3 seed (kv visibility_sweep_generation is written by the first final sweep). revocations_floor starts at 1 and the revocations sequence starts at the floor, so the
    first real revoke_seq is 2 and a client that has never synced (since=0) gets reset=true once."""
    c.execute("INSERT INTO kv(key,value) SELECT 'revocations_floor','1' "
              "WHERE NOT EXISTS (SELECT 1 FROM kv WHERE key='revocations_floor')")
    # clients gains two nullable columns: the Keystore-bound step-up key (set only at pairing) and the revoke_seq at
    # pairing (the device's floor in the revocation feed). Pre-v3 clients have NULL for both.
    cols = {r[1] for r in c.execute("PRAGMA table_info(clients)")}
    if "stepup_public_key" not in cols:
        c.execute("ALTER TABLE clients ADD COLUMN stepup_public_key TEXT")
    if "paired_revoke_seq" not in cols:
        c.execute("ALTER TABLE clients ADD COLUMN paired_revoke_seq INTEGER")
    floor = int(c.execute("SELECT value FROM kv WHERE key='revocations_floor'").fetchone()[0])
    row = c.execute("SELECT seq FROM sqlite_sequence WHERE name='revocations'").fetchone()
    if row is None:
        c.execute("INSERT INTO sqlite_sequence(name,seq) VALUES('revocations',?)", (floor,))
    elif int(row[0]) < floor:
        c.execute("UPDATE sqlite_sequence SET seq=? WHERE name='revocations'", (floor,))


def utcnow() -> str:
    return _fmt(datetime.now(timezone.utc))


def _fmt(dt: datetime) -> str:
    """RFC 3339 UTC with millisecond precision, e.g. 2026-11-25T19:00:00.123Z."""
    dt = dt.astimezone(timezone.utc)
    return dt.strftime("%Y-%m-%dT%H:%M:%S.") + f"{dt.microsecond // 1000:03d}Z"


def iso_seconds(dt: datetime) -> str:
    return dt.astimezone(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def parse_rfc3339(value: str) -> datetime:
    dt = datetime.fromisoformat(value.strip().replace("z", "Z"))
    if dt.tzinfo is None:
        dt = dt.replace(tzinfo=timezone.utc)
    return dt.astimezone(timezone.utc)


class Database:
    def __init__(self, path: Path):
        self.path = path
        new = not path.exists()
        self.conn = sqlite3.connect(str(path), check_same_thread=False, isolation_level=None, timeout=10)
        if new:
            os.chmod(path, 0o600)
        self.conn.row_factory = sqlite3.Row
        self.lock = threading.RLock()
        # Set when this open migrated an existing database: (from_version, to_version).
        self.migrated: tuple[int, int] | None = None
        with self.lock:
            self.conn.execute("PRAGMA journal_mode=WAL")
            self.conn.execute("PRAGMA synchronous=NORMAL")
            self.conn.execute("PRAGMA foreign_keys=ON")
            self.conn.execute("PRAGMA busy_timeout=10000")
            self.conn.execute("PRAGMA temp_store=MEMORY")
            # Deleted rows (purged hidden assets) are overwritten with zeros instead of lingering in free pages.
            self.conn.execute("PRAGMA secure_delete=ON")
            current = int(self.conn.execute("PRAGMA user_version").fetchone()[0])
            self.conn.executescript(SCHEMA)  # CREATE ... IF NOT EXISTS: additive, safe to re-run after a crash
            self.conn.execute("BEGIN IMMEDIATE")
            try:
                _seed_v3(self.conn)
                _seed_v5(self.conn)
                # Written unconditionally: an older hub opening a newer file sets its own (lower) version, which is
                # what lets a re-upgrade run the idempotent steps again (docs/HUB_OPERATIONS.md, rollback notes).
                self.conn.execute(f"PRAGMA user_version={SCHEMA_VERSION}")
            except BaseException:
                self.conn.execute("ROLLBACK")
                raise
            self.conn.execute("COMMIT")
            if not new and current < SCHEMA_VERSION:
                self.migrated = (current, SCHEMA_VERSION)

    def close(self) -> None:
        with self.lock:
            self.conn.close()

    @contextmanager
    def tx(self) -> Iterator[sqlite3.Connection]:
        with self.lock:
            self.conn.execute("BEGIN IMMEDIATE")
            try:
                yield self.conn
            except BaseException:
                if self.conn.in_transaction:  # a misbehaving purge hook may already have ended it
                    self.conn.execute("ROLLBACK")
                raise
            else:
                self.conn.execute("COMMIT")

    def one(self, sql: str, params: tuple | list = ()) -> sqlite3.Row | None:
        with self.lock:
            return self.conn.execute(sql, params).fetchone()

    def all(self, sql: str, params: tuple | list = ()) -> list[sqlite3.Row]:
        with self.lock:
            return self.conn.execute(sql, params).fetchall()

    def run(self, sql: str, params: tuple | list = ()) -> int:
        with self.lock:
            return self.conn.execute(sql, params).rowcount

    def kv_get(self, key: str, default: Any = None) -> Any:
        row = self.one("SELECT value FROM kv WHERE key=?", (key,))
        return row["value"] if row else default

    def kv_set(self, key: str, value: Any) -> None:
        self.run(
            "INSERT INTO kv(key,value) VALUES(?,?) ON CONFLICT(key) DO UPDATE SET value=excluded.value",
            (key, None if value is None else str(value)),
        )

    def checkpoint(self, attempts: int = 5) -> bool:
        """Fold the WAL into the main file and truncate it, so purged rows do not survive as old WAL frames.
        The result row is (busy, log_frames, checkpointed_frames); busy=1 means another reader blocked it, so retry.
        Returns True when a full TRUNCATE checkpoint completed."""
        for i in range(attempts):
            with self.lock:
                try:
                    row = self.conn.execute("PRAGMA wal_checkpoint(TRUNCATE)").fetchone()
                except sqlite3.Error:
                    row = None
            if row is not None and row[0] == 0:
                return True
            time.sleep(0.05 * (i + 1))
        return False

    def backup_to(self, dest: Path) -> None:
        """Consistent online copy using the SQLite backup API."""
        target = sqlite3.connect(str(dest))
        try:
            with self.lock:
                self.conn.backup(target)
        finally:
            target.close()
        os.chmod(dest, 0o600)


def now_ts() -> float:
    return time.time()
