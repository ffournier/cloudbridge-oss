# SPDX-FileCopyrightText: 2026 CloudBridge contributors
# SPDX-License-Identifier: AGPL-3.0-only

"""Online SQLite copies shared by `backup-db`, the encrypted archive and the pre-migration backup."""

from __future__ import annotations

import os
import sqlite3
import time
from pathlib import Path

PARTIAL_SUFFIX = ".partial"


class BackupError(Exception):
    pass


def schema_version_of(db_path: Path) -> int | None:
    """PRAGMA user_version of a database file, read without migrating it (None if there is no file)."""
    if not db_path.exists():
        return None
    con = sqlite3.connect(f"file:{db_path}?mode=ro", uri=True, timeout=10)
    try:
        return int(con.execute("PRAGMA user_version").fetchone()[0])
    finally:
        con.close()


def online_db_copy(src_path: Path, dest: Path) -> int:
    """Consistent copy of a live hub database with the SQLite online backup API. Returns its schema version.

    A raw connection, never `Database()`: opening through Database would run the schema migration first, and a
    pre-upgrade backup must capture the database exactly as the old version left it. The copy is rebuilt with
    secure_delete + VACUUM so it holds live rows only (no free pages with purged hidden rows). It is written under
    a temporary name and renamed only when complete, so a failed copy never looks like a backup."""
    if not src_path.exists():
        raise BackupError("no database to back up")
    if dest.exists():
        raise BackupError("destination exists; refusing to overwrite")
    dest.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    tmp = dest.with_name(dest.name + PARTIAL_SUFFIX)
    tmp.unlink(missing_ok=True)
    ok = False
    src = sqlite3.connect(str(src_path), timeout=10)  # no schema statements are executed on this connection
    try:
        target = sqlite3.connect(str(tmp))
        try:
            src.backup(target)
            version = int(src.execute("PRAGMA user_version").fetchone()[0])
            target.execute("PRAGMA secure_delete=ON")
            target.execute("VACUUM")
        finally:
            target.close()
        os.chmod(tmp, 0o600)
        os.replace(tmp, dest)
        ok = True
    finally:
        src.close()
        if not ok:
            for p in (tmp, Path(str(tmp) + "-journal")):
                p.unlink(missing_ok=True)
    return version


def latest_backup(backups_dir: Path) -> tuple[Path, float] | None:
    """Newest complete backup (*.db or *.cbbk) in a directory and its age in seconds."""
    if not backups_dir.is_dir():
        return None
    cands = [p for p in backups_dir.iterdir()
             if p.is_file() and not p.is_symlink() and p.suffix in (".db", ".cbbk")]
    if not cands:
        return None
    newest = max(cands, key=lambda p: p.stat().st_mtime)
    return newest, max(0.0, time.time() - newest.stat().st_mtime)
