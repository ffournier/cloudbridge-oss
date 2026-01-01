# SPDX-FileCopyrightText: 2026 CloudBridge contributors
# SPDX-License-Identifier: AGPL-3.0-only

"""Local-only metrics: Prometheus text exposition, produced on demand by `cloudbridge-hub metrics`.

There is no telemetry and no listener: the CLI prints to stdout, or writes a file atomically for a LOCAL scraper
(for example node_exporter's textfile collector). Nothing is ever sent anywhere by the hub.

Only aggregate counts, sizes, ages and states are exported: never an asset id, tombstone id, client id or name,
file name, location, EXIF value or token.
"""

from __future__ import annotations

import datetime as dt
import os
import shutil
import time
from pathlib import Path

from . import __version__, tlsutil
from .backups import latest_backup
from .config import Settings


def _esc(v: str) -> str:
    return v.replace("\\", "\\\\").replace("\n", "\\n").replace('"', '\\"')


class _Out:
    def __init__(self) -> None:
        self.lines: list[str] = []
        self._seen: set[str] = set()

    def add(self, name: str, kind: str, help_: str, value: float | int | None, **labels: str) -> None:
        if value is None:
            return
        full = f"cloudbridge_{name}"
        if full not in self._seen:
            self._seen.add(full)
            self.lines.append(f"# HELP {full} {help_}")
            self.lines.append(f"# TYPE {full} {kind}")
        lab = ",".join(f'{k}="{_esc(str(v))}"' for k, v in sorted(labels.items()))
        self.lines.append(f"{full}{{{lab}}} {value}" if lab else f"{full} {value}")

    def text(self) -> str:
        return "\n".join(self.lines) + "\n"


def _ts(iso: str) -> float:
    return dt.datetime.fromisoformat(iso).timestamp()


def collect(s: Settings) -> str:
    """Prometheus text for this hub. Opens the database read-only; never migrates it."""
    import sqlite3

    from .db import SCHEMA_VERSION

    o = _Out()
    o.add("build_info", "gauge", "Hub version (always 1).", 1, version=__version__)
    o.add("schema_supported", "gauge", "Schema version this hub writes.", SCHEMA_VERSION)
    if s.data_dir.is_dir():
        du = shutil.disk_usage(s.data_dir)
        o.add("disk_free_bytes", "gauge", "Free bytes on the data volume.", du.free)
        o.add("disk_min_free_bytes", "gauge", "Configured CB_MIN_FREE_DISK_BYTES.", s.min_free_disk_bytes)
    if s.db_path.exists():
        con = sqlite3.connect(f"file:{s.db_path}?mode=ro", uri=True, timeout=10)
        con.row_factory = sqlite3.Row
        try:
            one = lambda q: con.execute(q).fetchone()  # noqa: E731
            o.add("schema_version", "gauge", "Schema version of the database file.",
                  int(one("PRAGMA user_version")[0]))
            a = one("SELECT COUNT(*) n, COALESCE(SUM(has_thumb),0) t, COALESCE(SUM(thumb_size),0) tb FROM assets")
            o.add("assets", "gauge", "Indexed assets.", a["n"])
            o.add("thumbs", "gauge", "Assets with a thumbnail.", a["t"])
            o.add("thumbs_bytes", "gauge", "Bytes of stored thumbnails.", a["tb"])
            o.add("albums", "gauge", "Indexed albums.", one("SELECT COUNT(*) n FROM albums")["n"])
            for r in con.execute("SELECT role, COALESCE(SUM(revoked_at IS NULL),0) act, "
                                 "COALESCE(SUM(revoked_at IS NOT NULL),0) rev FROM clients GROUP BY role"):
                o.add("clients", "gauge", "Paired clients by role and state.", r["act"], role=r["role"],
                      state="active")
                o.add("clients", "gauge", "Paired clients by role and state.", r["rev"], role=r["role"],
                      state="revoked")
            for table, metric in (("jobs", "jobs"), ("uploads", "uploads"), ("tasks", "tasks")):
                try:
                    for r in con.execute(f"SELECT state, COUNT(*) n FROM {table} GROUP BY state"):
                        o.add(metric, "gauge", f"{table.capitalize()} by state.", r["n"], state=r["state"])
                except sqlite3.OperationalError:
                    pass  # table absent in an older schema
            for r in con.execute("SELECT kind, COALESCE(SUM(size),0) b FROM cache_entries GROUP BY kind"):
                o.add("cache_bytes", "gauge", "Cache usage by kind.", r["b"], kind=r["kind"])
            o.add("backup_queue_bytes", "gauge", "Pending Android backup bytes on disk.",
                  one("SELECT COALESCE(SUM(size),0) b FROM uploads WHERE file_deleted=0")["b"])
            try:
                o.add("hidden_tombstones", "gauge", "Hidden-asset tombstones (count only).",
                      one("SELECT COUNT(*) n FROM hidden_tombstones")["n"])
                pq = one("SELECT COUNT(*) n, MIN(created_at) oldest, COALESCE(SUM(attempts>0),0) f "
                         "FROM purge_queue")
                o.add("purge_queue_depth", "gauge", "Items waiting in the at-rest purge queue.", pq["n"])
                o.add("purge_queue_failing", "gauge", "Purge-queue items that failed at least once.", pq["f"])
                if pq["oldest"]:
                    o.add("purge_queue_oldest_age_seconds", "gauge", "Age of the oldest purge-queue item.",
                          max(0, int(time.time() - _ts(pq["oldest"].replace("Z", "+00:00")))))
            except sqlite3.OperationalError:
                pass  # schema older than v4
            kv = {r["key"]: r["value"] for r in con.execute(
                "SELECT key, value FROM kv WHERE key IN ('connector_last_heartbeat','visibility_verified_at')")}
            hb = kv.get("connector_last_heartbeat")
            if hb:
                age = max(0.0, time.time() - float(hb))
                o.add("connector_heartbeat_age_seconds", "gauge", "Seconds since the last connector heartbeat.",
                      round(age, 1))
                o.add("connector_online", "gauge", "1 if the connector sent a heartbeat recently.",
                      int(age <= s.connector_online_s))
            else:
                o.add("connector_online", "gauge", "1 if the connector sent a heartbeat recently.", 0)
        finally:
            con.close()
    try:
        o.add("tls_server_cert_expiry_timestamp_seconds", "gauge", "Server certificate notAfter (Unix time).",
              int(_ts(tlsutil.server_cert_info(s.tls_dir)["not_after"])))
        o.add("tls_ca_expiry_timestamp_seconds", "gauge", "CA certificate notAfter (Unix time).",
              int(_ts(tlsutil.ca_info(s.tls_dir)["not_after"])))
    except (FileNotFoundError, ValueError):
        pass
    last = latest_backup(s.data_dir / "backups")
    o.add("last_backup_age_seconds", "gauge", "Age of the newest backup in backups/ (absent if none).",
          int(last[1]) if last else None)
    return o.text()


def write_textfile(text: str, dest: Path) -> None:
    """Atomic write (tmp + rename), mode 0644: a local scraper reads it; it holds no secret and no ids."""
    tmp = dest.with_name(f".{dest.name}.{os.getpid()}.tmp")
    fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o644)
    try:
        os.write(fd, text.encode())
        os.fsync(fd)
    finally:
        os.close(fd)
    os.chmod(tmp, 0o644)
    os.replace(tmp, dest)
