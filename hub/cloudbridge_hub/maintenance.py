# SPDX-FileCopyrightText: 2026 CloudBridge contributors
# SPDX-License-Identifier: AGPL-3.0-only

"""Upload housekeeping shared by the server (reaper) and the admin CLI (revoke)."""

from __future__ import annotations

from datetime import datetime, timedelta, timezone

from .db import Database, _fmt, utcnow
from .security import audit
from .storage import Storage, StorageError


def _unlink_upload_files(st: Storage, client_id: str, upload_id: str) -> None:
    for fn in (st.backup_part, st.backup_bin):
        try:
            fn(client_id, upload_id).unlink(missing_ok=True)
        except StorageError:
            pass


def reap_abandoned(db: Database, st: Storage, idle_timeout_s: int) -> list[tuple[str, str]]:
    """Fail `uploading` rows idle longer than idle_timeout_s, delete their .part files, release their quota.

    Returns the (client_id, upload_id) pairs reaped."""
    cutoff = _fmt(datetime.now(timezone.utc) - timedelta(seconds=idle_timeout_s))
    rows = db.all("SELECT id, client_id FROM uploads WHERE state='uploading' AND updated_at<?", (cutoff,))
    reaped = []
    for r in rows:
        n = db.run("UPDATE uploads SET state='failed', error='abandoned', received_bytes=0, file_deleted=1, "
                   "updated_at=? WHERE id=? AND state='uploading' AND updated_at<?", (utcnow(), r["id"], cutoff))
        if n:
            _unlink_upload_files(st, r["client_id"], r["id"])
            reaped.append((r["client_id"], r["id"]))
            audit("upload_abandoned", r["client_id"], "failed", upload_id=r["id"], reason="idle_timeout")
    return reaped


def fail_client_uploads(db: Database, st: Storage, client_id: str, reason: str = "client_revoked") -> int:
    """Fail every non-final upload of a client, cancel its import jobs and delete its backup files.

    Confirmed uploads (asset_confirmed) keep their metadata; their files are already gone."""
    rows = db.all("SELECT id, state FROM uploads WHERE client_id=? AND "
                  "(file_deleted=0 OR state NOT IN ('asset_confirmed','failed'))", (client_id,))
    for r in rows:
        with db.tx() as c:
            if r["state"] != "asset_confirmed":
                c.execute("UPDATE uploads SET state='failed', error=?, file_deleted=1, updated_at=? WHERE id=?",
                          (reason, utcnow(), r["id"]))
            else:
                c.execute("UPDATE uploads SET file_deleted=1 WHERE id=?", (r["id"],))
            c.execute("UPDATE jobs SET state='failed', error=?, lease_expires_at=NULL, updated_at=? "
                      "WHERE upload_id=? AND state IN ('pending','running')", (reason, utcnow(), r["id"]))
        _unlink_upload_files(st, client_id, r["id"])
    if rows:
        audit("uploads_cancelled", client_id, "failed", reason=reason, count=len(rows))
    return len(rows)
