# SPDX-FileCopyrightText: 2026 CloudBridge contributors
# SPDX-License-Identifier: AGPL-3.0-only

"""Start-up and upgrade guards: exposure checks for `serve`, and the automatic pre-migration backup."""

from __future__ import annotations

import shutil
import sqlite3
import time
from pathlib import Path

from .backups import BackupError, online_db_copy, schema_version_of
from .config import Settings
from .netpolicy import classify_host
from .security import audit


def bind_problem(s: Settings) -> str | None:
    """Why `serve` must not listen on CB_BIND_HOST, or None. Public addresses are always refused; a wildcard only
    outside a container (inside, it is the container's own namespace and the host publish address decides)."""
    host = s.bind_host or "0.0.0.0"
    kind = classify_host(host)
    if kind == "public":
        return f"CB_BIND_HOST={host} is a public address; CloudBridge listens on LAN/overlay addresses only"
    if kind == "wildcard" and not s.in_container:
        return (f"CB_BIND_HOST={host} would listen on every interface of this host; set it to the LAN address "
                "(or deploy with deploy/compose.yaml, which publishes the configured LAN address only)")
    return None


def migration_pending(s: Settings) -> tuple[int, int] | None:
    """(on-disk version, this hub's version) when starting would migrate an existing database."""
    from .db import SCHEMA_VERSION

    v = schema_version_of(s.db_path)
    if v is None or v >= SCHEMA_VERSION:
        return None
    return v, SCHEMA_VERSION


def _db_bytes(s: Settings) -> int:
    return sum(p.stat().st_size for p in (s.db_path, Path(str(s.db_path) + "-wal")) if p.exists())


def backup_space_problem(s: Settings) -> str | None:
    """The copy needs about the database size, and must not push the volume below CB_MIN_FREE_DISK_BYTES' half
    (the hub's own floor for writes is the full value; a backup may dip into the margin, not exhaust it)."""
    need = _db_bytes(s)
    free = shutil.disk_usage(s.data_dir).free
    if free - need < s.min_free_disk_bytes // 2:
        return f"not enough free disk for a pre-migration backup (need about {need} bytes, {free} free)"
    return None


def premigration_backup(s: Settings) -> Path | None:
    """Back the database up before this hub migrates it. Returns the backup path, or None when no migration is
    pending. Raises BackupError when the backup cannot be made (serve then refuses to start)."""
    pending = migration_pending(s)
    if pending is None:
        return None
    old, new = pending
    problem = backup_space_problem(s)
    if problem:
        raise BackupError(problem)
    ts = time.strftime("%Y%m%dT%H%M%SZ", time.gmtime())
    dest = s.data_dir / "backups" / f"pre-migrate-v{old}-to-v{new}-{ts}.db"
    try:
        version = online_db_copy(s.db_path, dest)
    except (OSError, sqlite3.Error) as e:
        raise BackupError(f"pre-migration backup failed: {type(e).__name__}") from e
    if version != old:
        raise BackupError("the database changed version while it was being backed up")
    audit("premigration_backup", None, "ok", reason=f"v{old}->v{new}")
    return dest
