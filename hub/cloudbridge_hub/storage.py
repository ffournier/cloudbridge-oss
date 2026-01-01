# SPDX-FileCopyrightText: 2026 CloudBridge contributors
# SPDX-License-Identifier: AGPL-3.0-only

"""File storage: safe paths under the data dir, secure temp files, LRU caches, disk-space guard, Range parsing."""

from __future__ import annotations

import hashlib
import os
import shutil
import tempfile
from pathlib import Path

from .config import Settings
from .db import Database, now_ts
from .security import valid_id

CACHE_KINDS = ("preview", "original")


class StorageError(Exception):
    pass


def _safe_child(base: Path, *parts: str) -> Path:
    for p in parts:
        if not valid_id(p.split(".", 1)[0]) or "/" in p or "\\" in p or p.startswith("."):
            raise StorageError("invalid path component")
    path = base.joinpath(*parts)
    resolved = path.resolve()
    if not resolved.is_relative_to(base.resolve()):
        raise StorageError("path escapes data dir")
    return path


class Storage:
    def __init__(self, settings: Settings, db: Database):
        self.s = settings
        self.db = db

    # ---- paths -------------------------------------------------------------------------------------------
    def thumb_path(self, asset_id: str) -> Path:
        return _safe_child(self.s.thumbs_dir, asset_id[:2], f"{asset_id}.jpg")

    def cache_path(self, kind: str, asset_id: str) -> Path:
        if kind not in CACHE_KINDS:
            raise StorageError("bad cache kind")
        return _safe_child(self.s.cache_dir / kind, f"{asset_id}.bin")

    def backup_part(self, client_id: str, upload_id: str) -> Path:
        return _safe_child(self.s.backup_dir, client_id, f"{upload_id}.part")

    def backup_bin(self, client_id: str, upload_id: str) -> Path:
        return _safe_child(self.s.backup_dir, client_id, f"{upload_id}.bin")

    # ---- disk --------------------------------------------------------------------------------------------
    def disk_free(self) -> int:
        return shutil.disk_usage(self.s.data_dir).free

    def has_room(self, extra: int = 0) -> bool:
        return self.disk_free() - max(0, extra) >= self.s.min_free_disk_bytes

    # ---- temp files --------------------------------------------------------------------------------------
    def secure_tempfile(self) -> tuple[int, Path]:
        """mkstemp creates the file with O_EXCL and mode 0600 in the data volume tmp dir."""
        fd, name = tempfile.mkstemp(prefix="cb-", suffix=".tmp", dir=self.s.tmp_dir)
        return fd, Path(name)

    def clean_tmp(self) -> None:
        for p in self.s.tmp_dir.glob("cb-*.tmp"):
            try:
                p.unlink()
            except OSError:
                pass

    # ---- caches ------------------------------------------------------------------------------------------
    def cache_limit(self, kind: str) -> int:
        return self.s.preview_cache_limit_bytes if kind == "preview" else self.s.original_cache_limit_bytes

    def cache_bytes(self, kind: str) -> int:
        row = self.db.one("SELECT COALESCE(SUM(size),0) AS n FROM cache_entries WHERE kind=?", (kind,))
        return int(row["n"])

    def cache_get(self, kind: str, asset_id: str):
        row = self.db.one("SELECT * FROM cache_entries WHERE kind=? AND asset_id=?", (kind, asset_id))
        if row is None:
            return None
        path = self.cache_path(kind, asset_id)
        if not path.exists():
            self._cache_forget(kind, asset_id)
            return None
        self.db.run("UPDATE cache_entries SET last_access=? WHERE kind=? AND asset_id=?", (now_ts(), kind, asset_id))
        return row, path

    def cache_put(self, kind: str, asset_id: str, tmp_path: Path, size: int, sha256: str, content_type: str,
                  filename: str | None) -> None:
        dest = self.cache_path(kind, asset_id)
        os.replace(tmp_path, dest)
        with self.db.tx() as c:
            c.execute(
                "INSERT INTO cache_entries(kind,asset_id,size,sha256,content_type,filename,last_access) "
                "VALUES(?,?,?,?,?,?,?) ON CONFLICT(kind,asset_id) DO UPDATE SET size=excluded.size, "
                "sha256=excluded.sha256, content_type=excluded.content_type, filename=excluded.filename, "
                "last_access=excluded.last_access",
                (kind, asset_id, size, sha256, content_type, filename, now_ts()),
            )
            if kind == "original":
                c.execute("UPDATE assets SET original_cached=1 WHERE id=?", (asset_id,))
        self.evict(kind, keep=asset_id)

    def _cache_forget(self, kind: str, asset_id: str) -> None:
        with self.db.tx() as c:
            c.execute("DELETE FROM cache_entries WHERE kind=? AND asset_id=?", (kind, asset_id))
            if kind == "original":
                c.execute("UPDATE assets SET original_cached=0 WHERE id=?", (asset_id,))

    def cache_delete(self, kind: str, asset_id: str) -> None:
        """Unlink the cache file, then forget its row. A missing file (ENOENT) still forgets the row; any other
        unlink error propagates and keeps the row, so the next purge retries."""
        try:
            path = self.cache_path(kind, asset_id)
        except StorageError:
            return
        try:
            path.unlink()
        except FileNotFoundError:
            pass
        self._cache_forget(kind, asset_id)

    def evict(self, kind: str, keep: str | None = None) -> int:
        """Delete least-recently-used entries until the cache fits its limit. Returns entries evicted."""
        limit = self.cache_limit(kind)
        total = self.cache_bytes(kind)
        evicted = 0
        if total <= limit:
            return 0
        rows = self.db.all("SELECT asset_id,size FROM cache_entries WHERE kind=? ORDER BY last_access ASC", (kind,))
        for r in rows:
            if total <= limit:
                break
            if r["asset_id"] == keep:
                continue
            self.cache_delete(kind, r["asset_id"])
            total -= r["size"]
            evicted += 1
        return evicted

    def delete_asset_files(self, asset_id: str) -> None:
        """Attempt every cache kind and the thumbnail even if one of them fails; then re-raise the first error so the
        caller can count it (the remaining rows/files are retried by the next purge)."""
        first: BaseException | None = None
        for kind in CACHE_KINDS:
            try:
                self.cache_delete(kind, asset_id)
            except Exception as e:  # noqa: BLE001 - re-raised below
                first = first or e
        try:
            self.thumb_path(asset_id).unlink(missing_ok=True)
        except StorageError:
            pass
        except Exception as e:  # noqa: BLE001
            first = first or e
        if first is not None:
            raise first


def sha256_file(path: Path, bufsize: int = 4 * 1024 * 1024) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as f:
        while True:
            b = f.read(bufsize)
            if not b:
                break
            h.update(b)
    return h.hexdigest()


def parse_range(header: str, size: int) -> tuple[int, int] | None:
    """Parse a single 'bytes=' range. Returns inclusive (start, end) or None if unsatisfiable/invalid.

    Raises ValueError for a syntactically invalid header (caller ignores it and serves the full body)."""
    h = header.strip()
    if not h.lower().startswith("bytes="):
        raise ValueError("unsupported unit")
    spec = h[6:].strip()
    if "," in spec:
        raise ValueError("multiple ranges not supported")
    if "-" not in spec:
        raise ValueError("bad range")
    a, b = spec.split("-", 1)
    a, b = a.strip(), b.strip()
    if a == "":
        if not b.isdigit():
            raise ValueError("bad suffix")
        n = int(b)
        if n == 0 or size == 0:
            return None
        return max(0, size - n), size - 1
    if not a.isdigit() or (b and not b.isdigit()):
        raise ValueError("bad range")
    start = int(a)
    end = int(b) if b else size - 1
    if start >= size or end < start:
        return None
    return start, min(end, size - 1)
