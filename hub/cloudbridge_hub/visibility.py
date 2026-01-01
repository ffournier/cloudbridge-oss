# SPDX-FileCopyrightText: 2026 CloudBridge contributors
# SPDX-License-Identifier: AGPL-3.0-only

"""Visibility enforcement on the hub (docs/api-reference.md section 5b).

Hidden Apple Photos assets must never be exposed through ordinary routes. The hub keeps a persisted set of
ordinary-namespace asset ids known to be hidden (``hidden_tombstones``):

- a tombstoned id is deleted from ``assets``, ``album_members``, ``jobs``, ``cache_entries`` and the thumbnail/cache
  files, and SQLite triggers stop any code (including an older hub after a rollback) from writing it back;
- it is dropped if the connector re-sends it in an index upsert;
- it is excluded from every device response, and direct GETs return 404.

Every tombstone and every asset deletion gets a monotonically increasing ``revoke_seq`` (the AUTOINCREMENT key of
``revocations``) that devices use to purge their own caches (``GET /api/v1/assets/revoked``).

Ordering: every sweep and delta carries ``generation`` (the connector's snapshot time in ms, stamped before it reads
the hidden set). Adds always apply (generation = max); an un-tombstone applies only if strictly newer than the
tombstone; a sweep not newer than the last applied sweep is rejected.

Expiry: device visual/listing routes answer ``423 visibility_expired`` unless a **final** authoritative sweep
completed within the policy window, measured both on the wall clock and on a monotonic anchor captured at
verification. Verification is wiped on every process start and on every policy relaxation.

Purge hooks (schema v5, docs/MODULES.md section 6): the task queue and every registered module add their own
per-asset rows; their ``purge_rows`` runs right after the core purge, in the same transaction, each under a SAVEPOINT
so that a failing hook never aborts the tombstone. The core purge itself is unchanged.

Privacy: asset/tombstone ids are opaque hashes but are still never logged or echoed in errors. Only counts and seq
numbers are audited. File removal is done by the caller (Storage.delete_asset_files) with the purged ids returned
from here, after the database transaction commits.
"""

from __future__ import annotations

import json
import re
import sqlite3
import threading
import time
from dataclasses import dataclass
from datetime import datetime, timezone
from typing import Iterable

from .db import Database, _fmt
from .security import audit

POLICIES: dict[str, int] = {"strict": 900, "balanced": 86400, "extended": 604800}
DEFAULT_POLICY = "strict"
# All validation uses re.fullmatch (`$` would also accept a trailing newline).
HIDDEN_ID_RE = re.compile(r"[a-z2-7]{26}")
ASSET_ID_RE = HIDDEN_ID_RE  # ordinary asset ids have the same shape (connector: base32 of SHA-256, 26 chars)
SWEEP_ID_RE = re.compile(r"[0-9a-f]{32}")
MAX_IDS_PER_CHUNK = 5000
GENERATION_FUTURE_MS = 60_000          # a generation more than 60 s ahead of the hub clock is refused
SHRINK_MAX_IDS = 100                   # a final sweep may un-tombstone at most this many ids ...
SHRINK_MAX_FRACTION = 0.2              # ... and at most this fraction of the tombstones, unless allow_shrink
TOMBSTONE_PRUNE_ABSENT_SWEEPS = 10     # tombstones absent from this many consecutive final sweeps ...
TOMBSTONE_PRUNE_MIN_AGE_S = 30 * 86400  # ... and older than this are pruned by housekeeping
FEED_RESET_OFFSET = 1_000_000          # reset_feed jumps the floor by this much
UNTOMBSTONE_WINDOW_S = 86400           # the cumulative shrink guard looks back this far
# Core purge kinds. A Visibility built with purge hooks (schema v5: the task queue, then registered modules) records
# PURGE_KINDS + ",<hook kind>..." in purge_queue.kinds (informational; the worker always runs every kind).
PURGE_KINDS = "thumb,preview,original,cache_entries,photos_asset_id"
# (table, column) pairs holding asset ids that the core purge covers: _purge_rows/_purge_all_tombstoned (rows) and
# the purge-queue worker (cache_entries via Storage.delete_asset_files). Hooks declare their own (PurgeHook.columns).
# tests/test_invariants.py requires every asset-referencing column in the schema to be covered by one or the other.
CORE_PURGE_COLUMNS = frozenset({("assets", "id"), ("album_members", "asset_id"), ("albums", "cover_id"),
                                ("jobs", "asset_id"), ("jobs", "photos_asset_id"), ("uploads", "photos_asset_id"),
                                ("cache_entries", "asset_id")})
# Visibility bookkeeping that holds tombstoned ids by design (never served to devices as assets).
TOMBSTONE_BOOKKEEPING_COLUMNS = frozenset({("revocations", "asset_id"), ("purge_queue", "asset_id")})
PURGE_BACKOFF_BASE_S = 5               # purge queue retry: 5 s, 10 s, 20 s ...
PURGE_BACKOFF_CAP_S = 600              # ... capped at 10 min, retried indefinitely
PURGE_ALERT_AGE_S = 3600               # an item older than this raises an audit alert
DISCLOSURE = ("Photos you hide on another Apple device are only detected after your Mac receives the change. Until "
              "then they may remain visible in CloudBridge for up to your policy's window.")
_SQL_IN_CHUNK = 500


HOOK_SLOW_S = 0.1                      # a purge-hook call slower than this is audited (budget: docs/MODULES.md §6)
HOOK_AUDIT_INTERVAL_S = 60.0           # purge_hook_error is audited at most once per hook and reason per minute
_hook_audit_state: dict[tuple[str, str], list[float]] = {}  # (kind, reason) -> [last emitted, suppressed count]
_hook_audit_lock = threading.Lock()


class HookBrokeTransaction(Exception):
    """A purge hook rolled back the caller's transaction (the tombstone insert is gone): redo without hooks."""


def _hook_audit(kind: str, reason: str) -> None:
    """Rate-limited `purge_hook_error` audit line: kind, reason and how many were folded in. Never ids."""
    now = time.monotonic()
    with _hook_audit_lock:
        st = _hook_audit_state.setdefault((kind, reason), [float("-inf"), 0])
        st[1] += 1
        if now - st[0] < HOOK_AUDIT_INTERVAL_S:
            return
        count, st[0], st[1] = st[1], now, 0
    audit("purge_hook_error", None, "error", kind=kind, reason=reason, count=count)


def not_tombstoned(col: str) -> str:
    """SQL fragment: true when the asset id in column `col` is NOT tombstoned. Used by every device listing."""
    return f"NOT EXISTS (SELECT 1 FROM hidden_tombstones t WHERE t.id={col})"


def _now() -> float:
    """Wall clock used by every visibility decision (tests monkeypatch this)."""
    return time.time()


def _mono() -> float:
    """Monotonic clock for the expiry anchor (tests monkeypatch this together with _now)."""
    return time.monotonic()


def _rfc(ts: float | None) -> str | None:
    if ts is None:
        return None
    return _fmt(datetime.fromtimestamp(ts, tz=timezone.utc))


def normalize_policy(value: str | None) -> tuple[str, bool]:
    """(policy, valid). Unknown or empty values fail closed to strict."""
    v = (value or "").strip().lower()
    if v in POLICIES:
        return v, True
    return DEFAULT_POLICY, False


def valid_hidden_id(value) -> bool:
    return isinstance(value, str) and bool(HIDDEN_ID_RE.fullmatch(value))


class SweepError(Exception):
    def __init__(self, status: int, code: str, message: str, detail: str | None = None):
        self.status, self.code, self.message, self.detail = status, code, message, detail


@dataclass
class Applied:
    """Result of a tombstone change. `purged` holds asset ids whose files the caller must delete: never log it."""
    purged: list[str]
    scrub: tuple[str, ...] = ()  # every id the change covered: the caller removes any leftover thumbnail file
    added: int = 0
    removed: int = 0
    stale: int = 0  # un-tombstone requests ignored because they were not newer than the tombstone
    tombstones: int = 0
    verified_at: float | None = None
    complete: bool = False
    retry: bool = False  # a retried, already-applied final chunk
    shrink_allowed: bool = False
    shrink_kind: str | None = None  # "single" | "cumulative" when a guard would have refused (allow_shrink given)

    def __repr__(self) -> str:  # never ids
        return f"<Applied added={self.added} removed={self.removed} stale={self.stale} purged={len(self.purged)}>"


def _chunks(seq: list[str], n: int = _SQL_IN_CHUNK) -> Iterable[list[str]]:
    for i in range(0, len(seq), n):
        yield seq[i:i + n]


def _kv_put(c, key: str, value) -> None:
    c.execute("INSERT INTO kv(key,value) VALUES(?,?) ON CONFLICT(key) DO UPDATE SET value=excluded.value",
              (key, None if value is None else str(value)))


class Visibility:
    def __init__(self, db: Database, default_policy: str = DEFAULT_POLICY, sweep_ttl_s: int = 300,
                 max_sweep_ids: int = 1_000_000, retention_s: int = 90 * 86400, max_revocations: int = 1_000_000,
                 purge_hooks: Iterable = ()):
        self.db = db
        # modules.PurgeHook instances (duck-typed here to avoid an import cycle), run after the core purge in the same
        # transaction. Core behaviour is unchanged when there are none.
        self.purge_hooks: tuple = tuple(purge_hooks)
        self.purge_kinds = PURGE_KINDS + "".join("," + h.kind for h in self.purge_hooks)
        # True only while an operation is redone because a hook destroyed its transaction (always under db.lock).
        self._hooks_off = False
        self.default_policy, self.default_policy_valid = normalize_policy(default_policy)
        self.sweep_ttl_s = sweep_ttl_s
        self.max_sweep_ids = max_sweep_ids
        self.retention_s = retention_s
        self.max_revocations = max_revocations
        # (verified_at wall time, monotonic time corresponding to it). Process memory only.
        self._anchor: tuple[float, float] | None = None
        self._anchor_lock = threading.Lock()

    # ---- policy / expiry ---------------------------------------------------------------------------------
    def policy(self) -> str:
        stored = self.db.kv_get("visibility_policy")
        if stored is not None:
            p, ok = normalize_policy(stored)
            return p if ok else DEFAULT_POLICY
        return self.default_policy

    def window_s(self, policy: str | None = None) -> int:
        return POLICIES[policy or self.policy()]

    def verified_at(self) -> float | None:
        v = self.db.kv_get("visibility_verified_at")
        try:
            return float(v) if v not in (None, "") else None
        except ValueError:
            return None

    def _elapsed(self) -> float | None:
        """Seconds since verification: the larger of the wall-clock and monotonic measurements, so moving the
        system clock back cannot extend access. None = never verified; inf = verified_at in the future (invalid)."""
        v = self.verified_at()
        if v is None:
            return None
        now = _now()
        if v > now:
            return float("inf")
        el = now - v
        with self._anchor_lock:
            a = self._anchor
        if a is not None and a[0] == v:
            el = max(el, _mono() - a[1])
        return el

    def expired(self) -> bool:
        el = self._elapsed()
        return el is None or el > self.window_s()

    def sweep_required(self) -> bool:
        """Heartbeat hint: never verified in this process, or more than half the window has elapsed."""
        el = self._elapsed()
        return el is None or el > self.window_s() / 2

    def _set_anchor(self, verified: float) -> None:
        with self._anchor_lock:
            self._anchor = (verified, _mono() - max(0.0, _now() - verified))

    def clear_verification(self) -> None:
        with self.db.tx() as c:
            c.execute("DELETE FROM kv WHERE key='visibility_verified_at'")
        with self._anchor_lock:
            self._anchor = None

    def reset_verification(self) -> None:
        """Deny by default: called on every hub process start (and therefore after any restore or recovery). A
        stored verified_at is never trusted across a restart; incomplete sweeps are discarded too. Tombstones and
        the last applied sweep generation are kept, so enforcement and stale-sweep rejection continue."""
        with self.db.tx() as c:
            c.execute("DELETE FROM kv WHERE key='visibility_verified_at'")
            c.execute("DELETE FROM visibility_sweep_ids")
            c.execute("DELETE FROM visibility_sweeps")
        with self._anchor_lock:
            self._anchor = None

    def sweep_generation(self) -> int | None:
        v = self.db.kv_get("visibility_sweep_generation")
        return int(v) if v not in (None, "") else None

    def reset_sweep_generation(self) -> int | None:
        """Admin: forget the last applied sweep generation (e.g. after a connector clock error far in the future).
        Returns the previous value."""
        old = self.sweep_generation()
        with self.db.tx() as c:
            c.execute("DELETE FROM kv WHERE key='visibility_sweep_generation'")
        return old

    def revoke_seq(self) -> int:
        row = self.db.one("SELECT seq FROM sqlite_sequence WHERE name='revocations'")
        seq = int(row["seq"]) if row else 0
        return max(seq, self.floor())

    def floor(self) -> int:
        return int(self.db.kv_get("revocations_floor", 1) or 1)

    def status(self) -> dict:
        p = self.policy()
        v = self.verified_at()
        return {"policy": p, "window_s": POLICIES[p], "verified_at": _rfc(v), "expired": self.expired()}

    def state(self) -> dict:
        return {**self.status(), "revoke_seq": self.revoke_seq(), "disclosure": DISCLOSURE}

    def is_relaxation(self, new: str) -> bool:
        return POLICIES[new] > POLICIES[self.policy()]

    def set_policy(self, new: str, extended_consent: bool) -> tuple[str, str, bool]:
        """Store a policy. The caller has already verified the step-up for a relaxation. `extended` needs explicit
        consent. A relaxation clears verification (a fresh final sweep is needed); tightening keeps it.
        Returns (old, new, relaxed)."""
        if new not in POLICIES:
            raise SweepError(422, "invalid", "unknown policy")
        old = self.policy()
        if new == "extended" and old != "extended" and not extended_consent:
            raise SweepError(422, "consent_required", "the extended policy requires extended_consent: true")
        relaxed = POLICIES[new] > POLICIES[old]
        # One transaction: no reader can ever see the relaxed policy together with the old verification.
        with self.db.tx() as c:
            _kv_put(c, "visibility_policy", new)
            if relaxed:
                c.execute("DELETE FROM kv WHERE key='visibility_verified_at'")
        if relaxed:
            with self._anchor_lock:
                self._anchor = None
        return old, new, relaxed

    def reset_policy(self) -> tuple[str, str]:
        """Admin/restore: drop the stored policy so the configured default (CB_VISIBILITY_POLICY) applies again.
        Returns (old, new). Verification is cleared in the same transaction."""
        old = self.policy()
        with self.db.tx() as c:
            c.execute("DELETE FROM kv WHERE key='visibility_policy'")
            c.execute("DELETE FROM kv WHERE key='visibility_verified_at'")
        with self._anchor_lock:
            self._anchor = None
        return old, self.default_policy

    # ---- tombstones --------------------------------------------------------------------------------------
    def is_tombstoned(self, asset_id: str) -> bool:
        return self.db.one("SELECT 1 FROM hidden_tombstones WHERE id=?", (asset_id,)) is not None

    @staticmethod
    def tombstoned_subset(c, ids: Iterable[str]) -> set[str]:
        ids = list(dict.fromkeys(ids))
        out: set[str] = set()
        for part in _chunks(ids):
            q = ",".join("?" * len(part))
            out.update(r[0] for r in c.execute(f"SELECT id FROM hidden_tombstones WHERE id IN ({q})", part))
        return out

    @staticmethod
    def record_revocation(c, asset_id: str, reason: str, at: str) -> int:
        return int(c.execute("INSERT INTO revocations(asset_id,reason,at) VALUES(?,?,?)",
                             (asset_id, reason, at)).lastrowid)

    @staticmethod
    def _hide_emptied_albums(c, album_ids: Iterable[str]) -> None:
        """Albums that lost members to a hide and now have none left are hidden from devices (their existence and
        title would otherwise hint at the hidden content). A later index batch with visible members unhides them."""
        for aid in set(album_ids):
            if c.execute("SELECT 1 FROM album_members WHERE album_id=? LIMIT 1", (aid,)).fetchone() is None:
                c.execute("INSERT OR IGNORE INTO hidden_albums(album_id) VALUES(?)", (aid,))

    @classmethod
    def _purge_rows(cls, c, ids: list[str]) -> None:
        for part in _chunks(ids):
            q = ",".join("?" * len(part))
            albums = [r[0] for r in c.execute(f"SELECT DISTINCT album_id FROM album_members WHERE asset_id IN ({q})",
                                              part)]
            c.execute(f"DELETE FROM assets WHERE id IN ({q})", part)
            c.execute(f"DELETE FROM album_members WHERE asset_id IN ({q})", part)
            c.execute(f"UPDATE albums SET cover_id=NULL WHERE cover_id IN ({q})", part)
            c.execute(f"DELETE FROM job_watchers WHERE job_id IN (SELECT id FROM jobs WHERE asset_id IN ({q}))", part)
            c.execute(f"DELETE FROM jobs WHERE asset_id IN ({q})", part)
            # Upload and import-job records keep no pointer to a hidden asset at rest.
            c.execute(f"UPDATE uploads SET photos_asset_id=NULL WHERE photos_asset_id IN ({q})", part)
            c.execute(f"UPDATE jobs SET photos_asset_id=NULL WHERE photos_asset_id IN ({q})", part)
            cls._hide_emptied_albums(c, albums)

    def _tombstone(self, c, ids: list[str], at: str, generation: int) -> list[str]:
        """Tombstone ids (always applied): new ids get one revocation each and their rows are purged; existing
        tombstones keep max(existing generation, generation). Every listed id's absence counter is reset.
        Returns the new ids."""
        ids = list(dict.fromkeys(ids))
        existing = self.tombstoned_subset(c, ids)
        new = [i for i in ids if i not in existing]
        for i in new:
            seq = self.record_revocation(c, i, "hidden", at)
            c.execute("INSERT INTO hidden_tombstones(id,revoke_seq,created_at,generation) VALUES(?,?,?,?)",
                      (i, seq, at, generation))
        for part in _chunks(list(existing)):
            c.execute(f"UPDATE hidden_tombstones SET generation=MAX(generation, ?), absent_sweeps=0 "
                      f"WHERE id IN ({','.join('?' * len(part))})", [generation, *part])
        self._purge_rows(c, new)
        for h in self._active_hooks():  # module/task rows, same transaction (schema v5)
            self._run_hook(c, h, new)
        self._enqueue(c, new, self.purge_kinds)  # same transaction as the tombstone insert
        return new

    # ---- purge hooks (schema v5, docs/MODULES.md section 6) ---------------------------------------------------
    def _active_hooks(self) -> tuple:
        """The hooks to run in this transaction: none while an operation is being redone because a hook destroyed
        its transaction (the ids are then queued for the purge-queue worker, which runs the hooks again)."""
        return () if self._hooks_off else self.purge_hooks

    @staticmethod
    def _guarded(c, hook, fn):
        """Run hook code `fn(c)` inside the caller's transaction, under a SAVEPOINT, surviving any misbehaviour.

        Returns (ok, value). On an exception (anything but KeyboardInterrupt, including SystemExit) its changes are
        rolled back to the savepoint. If the hook ended the outer transaction: a COMMIT is survived (a new transaction
        is begun so the caller continues; everything before it is already durable, including the tombstone); a
        ROLLBACK raises HookBrokeTransaction, because the caller's work (the tombstone insert itself) is gone and the
        whole operation must be redone without hooks. A temp-table marker written before the savepoint tells the two
        apart. Never logs ids."""
        c.execute("CREATE TEMP TABLE IF NOT EXISTS cb_tx_marker (n INTEGER)")
        c.execute("INSERT INTO temp.cb_tx_marker(n) VALUES(1)")
        c.execute("SAVEPOINT cb_purge_hook")
        ok, value, t0 = True, None, time.monotonic()
        try:
            value = fn(c)
        except KeyboardInterrupt:
            raise
        except BaseException:  # noqa: BLE001 - any module error, SystemExit included; never the ids
            ok = False
        elapsed = time.monotonic() - t0
        if c.in_transaction:
            try:
                if ok:
                    c.execute("RELEASE cb_purge_hook")
                else:
                    c.execute("ROLLBACK TO cb_purge_hook")
                    c.execute("RELEASE cb_purge_hook")
            except sqlite3.Error:  # the hook released or rolled back our savepoint itself
                ok = False
        try:
            marker = c.execute("SELECT COUNT(*) FROM temp.cb_tx_marker").fetchone()[0]
        except sqlite3.Error:  # the temp table was created in a transaction the hook rolled back
            marker = 0
        lost = marker == 0
        ended = not c.in_transaction
        if ended:
            ok = False
            c.execute("BEGIN IMMEDIATE")  # the caller's db.tx() commits (or rolls back) this one
        elif lost:
            ok = False  # rolled back and began again: still lost
        try:
            c.execute("DELETE FROM temp.cb_tx_marker")
        except sqlite3.Error:
            pass
        if not ok:
            _hook_audit(hook.kind, "transaction" if lost or ended else "error")
        elif elapsed > HOOK_SLOW_S:
            _hook_audit(hook.kind, "slow")
        if lost:
            raise HookBrokeTransaction(hook.kind)
        return ok, value

    @classmethod
    def _run_hook(cls, c, hook, ids: list[str]) -> bool:
        """Run one hook's purge_rows (chunks of <= 500 ids) under `_guarded`. A failing hook has its own partial
        changes rolled back; it never aborts the tombstone, which keeps the asset inaccessible, and the purge queue
        retries the rows. Returns False on failure."""
        if not ids:
            return True

        def run(conn):
            for part in _chunks(list(dict.fromkeys(ids))):
                hook.purge_rows(conn, part)

        return cls._guarded(c, hook, run)[0]

    @classmethod
    def _hook_stale(cls, c, hooks) -> list[str]:
        """Defensive pass for hooks: purge every tombstoned id that still has hook rows. Returns the ids to queue."""
        found: list[str] = []
        for h in hooks:
            ok, cand = cls._guarded(c, h, lambda conn, h=h: list(h.stale_ids(conn)))
            if ok:
                # Never trust a hook to name only tombstoned ids: purging a visible asset's rows would be data loss.
                tomb = cls.tombstoned_subset(c, cand) if cand else set()
                stale = [i for i in dict.fromkeys(cand) if i in tomb]
            else:  # detection failed: purge for every tombstoned id instead
                stale = [r[0] for r in c.execute("SELECT id FROM hidden_tombstones").fetchall()]
            if stale:
                purged = cls._run_hook(c, h, stale)
                if ok or not purged:
                    found.extend(stale)
        return found

    # ---- persistent purge queue (schema v4) -----------------------------------------------------------------
    @staticmethod
    def _enqueue(c, ids: Iterable[str], kinds: str = PURGE_KINDS) -> None:
        """Queue ids for at-rest cleanup, due now. Re-enqueueing an id already queued makes it due now again."""
        now = _fmt(datetime.fromtimestamp(_now(), tz=timezone.utc))
        c.executemany(
            "INSERT INTO purge_queue(asset_id,kinds,attempts,next_attempt_at,last_error_category,created_at) "
            "VALUES(?,?,0,?,NULL,?) ON CONFLICT(asset_id) DO UPDATE SET next_attempt_at=excluded.next_attempt_at",
            [(i, kinds, now, now) for i in dict.fromkeys(ids)])

    def enqueue(self, ids: Iterable[str]) -> None:
        ids = list(ids)
        if ids:
            with self.db.tx() as c:
                self._enqueue(c, ids, self.purge_kinds)

    def due_purges(self, limit: int = 500) -> list[str]:
        now = _fmt(datetime.fromtimestamp(_now(), tz=timezone.utc))
        return [r[0] for r in self.db.all("SELECT asset_id FROM purge_queue WHERE next_attempt_at<=? "
                                          "ORDER BY next_attempt_at LIMIT ?", (now, limit))]

    def purge_done(self, asset_id: str) -> None:
        self.db.run("DELETE FROM purge_queue WHERE asset_id=?", (asset_id,))

    def purge_failed(self, asset_id: str, category: str) -> int:
        """Record a failed attempt; exponential backoff 5 s, 10 s, 20 s ... capped at 10 min, retried forever.
        Returns the delay in seconds."""
        r = self.db.one("SELECT attempts FROM purge_queue WHERE asset_id=?", (asset_id,))
        attempts = (r[0] if r else 0) + 1
        delay = min(PURGE_BACKOFF_BASE_S * 2 ** min(attempts - 1, 20), PURGE_BACKOFF_CAP_S)
        nxt = _fmt(datetime.fromtimestamp(_now() + delay, tz=timezone.utc))
        self.db.run("UPDATE purge_queue SET attempts=?, next_attempt_at=?, last_error_category=? WHERE asset_id=?",
                    (attempts, nxt, category, asset_id))
        return delay

    def purge_queue_stats(self) -> dict:
        """Counts only, never ids: depth, age of the oldest item, items that have failed at least once, items older
        than PURGE_ALERT_AGE_S."""
        now = _now()
        r = self.db.one("SELECT COUNT(*) AS n, MIN(created_at) AS oldest, COALESCE(SUM(attempts>0),0) AS failing "
                        "FROM purge_queue")
        oldest = None
        if r["oldest"]:
            oldest = max(0, int(now - datetime.fromisoformat(r["oldest"].replace("Z", "+00:00")).timestamp()))
        cutoff = _fmt(datetime.fromtimestamp(now - PURGE_ALERT_AGE_S, tz=timezone.utc))
        stale = self.db.one("SELECT COUNT(*) AS n FROM purge_queue WHERE created_at<?", (cutoff,))["n"]
        return {"depth": int(r["n"]), "oldest_age_s": oldest, "failing": int(r["failing"]), "over_1h": int(stale)}

    def _purge_all(self, c) -> list[str]:
        """The defensive purge with this instance's hooks and purge kinds."""
        return self._purge_all_tombstoned(c, self._active_hooks(), self.purge_kinds)

    def _with_hook_recovery(self, body, quarantine: Iterable[str] | None):
        """Run body(c) in one transaction. If a purge hook rolled that transaction back (HookBrokeTransaction), redo
        the whole body with hooks off, so the tombstone and the core purge still happen, and queue the affected ids
        (`quarantine`, or every tombstone when None) for the purge-queue worker with category `module_hook`; the
        worker runs the hooks again with retries. Hiding never fails because of a hook."""
        try:
            with self.db.tx() as c:
                return body(c)
        except HookBrokeTransaction:
            pass
        with self.db.lock:
            self._hooks_off = True
            try:
                with self.db.tx() as c:
                    out = body(c)
                    ids = list(quarantine) if quarantine is not None else \
                        [r[0] for r in c.execute("SELECT id FROM hidden_tombstones")]
                    tomb = self.tombstoned_subset(c, ids) if ids else set()
                    ids = [i for i in dict.fromkeys(ids) if i in tomb]
                    self._enqueue(c, ids, self.purge_kinds)
                    for part in _chunks(ids):
                        c.execute(f"UPDATE purge_queue SET last_error_category='module_hook' "
                                  f"WHERE asset_id IN ({','.join('?' * len(part))})", part)
            finally:
                self._hooks_off = False
        return out

    @classmethod
    def _purge_all_tombstoned(cls, c, hooks=(), kinds: str = PURGE_KINDS) -> list[str]:
        """Defense in depth: remove any row that still references a tombstoned id. Returns those asset ids.
        Core tables first (unchanged), then each purge hook (`_hook_stale`)."""
        stale = [r[0] for r in c.execute("SELECT a.id FROM assets a JOIN hidden_tombstones t ON t.id=a.id")]
        stale_cache = [r[0] for r in c.execute(
            "SELECT DISTINCT e.asset_id FROM cache_entries e JOIN hidden_tombstones t ON t.id=e.asset_id")]
        albums = [r[0] for r in c.execute(
            "SELECT DISTINCT m.album_id FROM album_members m JOIN hidden_tombstones t ON t.id=m.asset_id")]
        c.execute("DELETE FROM assets WHERE id IN (SELECT id FROM hidden_tombstones)")
        c.execute("DELETE FROM album_members WHERE asset_id IN (SELECT id FROM hidden_tombstones)")
        c.execute("UPDATE albums SET cover_id=NULL WHERE cover_id IN (SELECT id FROM hidden_tombstones)")
        c.execute("DELETE FROM job_watchers WHERE job_id IN (SELECT j.id FROM jobs j JOIN hidden_tombstones t "
                  "ON t.id=j.asset_id)")
        c.execute("DELETE FROM jobs WHERE asset_id IN (SELECT id FROM hidden_tombstones)")
        c.execute("UPDATE uploads SET photos_asset_id=NULL WHERE photos_asset_id IN (SELECT id FROM hidden_tombstones)")
        c.execute("UPDATE jobs SET photos_asset_id=NULL WHERE photos_asset_id IN (SELECT id FROM hidden_tombstones)")
        cls._hide_emptied_albums(c, albums)
        found = list(dict.fromkeys(stale + stale_cache + (cls._hook_stale(c, hooks) if hooks else [])))
        cls._enqueue(c, found, kinds)  # their files get the same guaranteed, retried cleanup
        return found

    def purge_tombstoned(self) -> list[str]:
        return self._with_hook_recovery(self._purge_all, None)

    def tombstoned_ids(self) -> list[str]:
        """All tombstoned ids (for file sweeps). Never log the result."""
        return [r["id"] for r in self.db.all("SELECT id FROM hidden_tombstones")]

    def count(self) -> int:
        return int(self.db.one("SELECT COUNT(*) AS n FROM hidden_tombstones")["n"])

    def prune_tombstones(self) -> int:
        """Housekeeping: drop tombstones absent from the last TOMBSTONE_PRUNE_ABSENT_SWEEPS final sweeps and older
        than TOMBSTONE_PRUNE_MIN_AGE_S (e.g. kept only because of a bad generation). Returns the count."""
        cutoff = _fmt(datetime.fromtimestamp(_now() - TOMBSTONE_PRUNE_MIN_AGE_S, tz=timezone.utc))
        with self.db.tx() as c:
            return c.execute("DELETE FROM hidden_tombstones WHERE absent_sweeps>=? AND created_at<?",
                             (TOMBSTONE_PRUNE_ABSENT_SWEEPS, cutoff)).rowcount

    # ---- sweeps ------------------------------------------------------------------------------------------
    @staticmethod
    def _drop_sweep(c, sweep_id: str) -> None:
        c.execute("DELETE FROM visibility_sweep_ids WHERE sweep_id=?", (sweep_id,))
        c.execute("DELETE FROM visibility_sweeps WHERE sweep_id=?", (sweep_id,))

    def _expire_sweeps(self, c, now: float) -> int:
        old = [r[0] for r in c.execute("SELECT sweep_id FROM visibility_sweeps WHERE started_at<?",
                                       (now - self.sweep_ttl_s,))]
        for sid in old:
            self._drop_sweep(c, sid)
        return len(old)

    def expire_sweeps(self) -> int:
        with self.db.tx() as c:
            return self._expire_sweeps(c, _now())

    @staticmethod
    def check_generation(generation: int) -> None:
        if generation > _now() * 1000 + GENERATION_FUTURE_MS:
            raise SweepError(422, "generation_in_future", "generation is ahead of the hub clock")

    def sweep(self, sweep_id: str, seq: int, ids: list[str], final: bool, generation: int, *, ready: bool = True,
              allow_shrink: bool = False) -> Applied:
        """Apply one chunk of an authoritative sweep (see module docstring and docs/HUB_OPERATIONS.md).

        Each chunk's ids are tombstoned immediately with the sweep's generation; un-tombstoning waits for the final
        chunk. Every transaction covers at most one chunk (<= 5000 ids), so the database lock is never held for a
        whole large sweep. Refusals are raised after the transaction commits."""
        self.check_generation(generation)
        if final and not ready:
            raise SweepError(409, "connector_not_ready",
                             "the connector's last heartbeat reports Photos unauthorized or the library unavailable")
        now = _now()
        out = self._with_hook_recovery(
            lambda c: self._sweep_locked(c, now, sweep_id, seq, ids, final, generation, allow_shrink), ids)
        if isinstance(out, SweepError):
            raise out
        if out.complete and not out.retry and out.verified_at is not None:
            self._set_anchor(out.verified_at)
        return out

    @staticmethod
    def _last_generation(c) -> int | None:
        r = c.execute("SELECT value FROM kv WHERE key='visibility_sweep_generation'").fetchone()
        return int(r[0]) if r and r[0] not in (None, "") else None

    def _sweep_locked(self, c, now: float, sweep_id: str, seq: int, ids: list[str], final: bool, generation: int,
                      allow_shrink: bool):
        """Body of sweep(), inside its transaction. Returns Applied, or a SweepError for the caller to raise."""
        at = _fmt(datetime.fromtimestamp(now, tz=timezone.utc))
        self._expire_sweeps(c, now)
        last_gen = self._last_generation(c)
        row = c.execute("SELECT * FROM visibility_sweeps WHERE sweep_id=?", (sweep_id,)).fetchone()
        if row is None:
            last = c.execute("SELECT value FROM kv WHERE key='visibility_last_sweep'").fetchone()
            if last is not None and last[0] == f"{sweep_id}:{seq}" and generation == last_gen:
                # Retry of an already-applied final chunk (its response was lost). The purge and scrub run again.
                # After a restart verification is gone: report that, never a fake success.
                verified = self._verified(c)
                return Applied(self._purge_all(c),
                               scrub=tuple(r[0] for r in c.execute("SELECT id FROM hidden_tombstones")),
                               tombstones=self._count(c), verified_at=verified, complete=verified is not None,
                               retry=True)
            if seq != 0:
                return SweepError(409, "sweep_unknown", "unknown or expired sweep; restart it with seq 0")
            if last_gen is not None and generation <= last_gen:
                return SweepError(409, "stale_sweep", "sweep generation is not newer than the last applied sweep")
            for (other,) in c.execute("SELECT sweep_id FROM visibility_sweeps").fetchall():
                self._drop_sweep(c, other)
            c.execute("INSERT INTO visibility_sweeps(sweep_id,started_at,next_seq,start_revoke_seq,id_count,"
                      "generation) VALUES(?,?,0,?,0,?)", (sweep_id, now, self._revoke_seq(c), generation))
            # The shrink guard measures against the tombstone count before this sweep added anything (kv, so no
            # schema change; one sweep is in progress at a time).
            _kv_put(c, "visibility_sweep_pre_count", f"{sweep_id}:{self._count(c)}")
            row = c.execute("SELECT * FROM visibility_sweeps WHERE sweep_id=?", (sweep_id,)).fetchone()
        if generation != row["generation"]:
            return SweepError(422, "invalid", "generation differs from the sweep's first chunk")
        if seq < row["next_seq"]:
            # A replayed chunk changes nothing, but re-runs the purge and the scrub for its ids.
            # Only ids that are still tombstoned: an id un-hidden since must keep its (new) thumbnail.
            tomb = self.tombstoned_subset(c, ids)
            chunk_ids = tuple(i for i in dict.fromkeys(ids) if i in tomb)
            return Applied(self._purge_all(c), scrub=chunk_ids, tombstones=self._count(c),
                           verified_at=self._verified(c), complete=False)
        if seq > row["next_seq"]:
            return SweepError(409, "sweep_out_of_order", "chunk out of order; expected the next seq")
        if final and last_gen is not None and generation <= last_gen:  # another sweep was applied meanwhile
            self._drop_sweep(c, sweep_id)
            return SweepError(409, "stale_sweep", "sweep generation is not newer than the last applied sweep")
        added = 0
        chunk = list(dict.fromkeys(ids))
        for i in chunk:
            added += c.execute("INSERT OR IGNORE INTO visibility_sweep_ids(sweep_id,id) VALUES(?,?)",
                               (sweep_id, i)).rowcount
        total = row["id_count"] + added
        if total > self.max_sweep_ids:
            self._drop_sweep(c, sweep_id)
            return SweepError(413, "payload_too_large", "sweep exceeds the maximum number of hidden ids")
        c.execute("UPDATE visibility_sweeps SET next_seq=?, id_count=? WHERE sweep_id=?", (seq + 1, total, sweep_id))
        # Adds are always safe: apply this chunk's ids now, with the sweep's generation.
        new_ids = self._tombstone(c, chunk, at, generation)
        if not final:
            return Applied(list(dict.fromkeys(new_ids + self._purge_all(c))), scrub=tuple(chunk),
                           added=len(new_ids), tombstones=self._count(c), verified_at=self._verified(c))

        union_set = {r[0] for r in c.execute("SELECT id FROM visibility_sweep_ids WHERE sweep_id=?", (sweep_id,))}
        # Un-tombstone ids absent from the union only if the sweep is strictly newer than the tombstone (generation)
        # and the tombstone already existed when the sweep started (revoke_seq). Everything else is "stale".
        absent = [(r[0], r[1], r[2]) for r in c.execute("SELECT id, generation, revoke_seq FROM hidden_tombstones")
                  if r[0] not in union_set]
        drop = [i for i, g, rs in absent if g < generation and rs <= row["start_revoke_seq"]]
        # Shrink guards. Single: against the tombstone count before this sweep began. Cumulative: everything sweeps
        # un-tombstoned over the last 24 h plus this sweep, so repeated small sweeps cannot drain the set either.
        pc = c.execute("SELECT value FROM kv WHERE key='visibility_sweep_pre_count'").fetchone()
        pre = int(pc[0].split(":", 1)[1]) if pc and pc[0].startswith(sweep_id + ":") else self._count(c)
        log = self._untombstone_log(c, now)
        window = sum(n for _, n in log)
        single_big = len(drop) > SHRINK_MAX_IDS or len(drop) > SHRINK_MAX_FRACTION * pre
        cum = window + len(drop)
        cum_big = cum > SHRINK_MAX_IDS or cum > SHRINK_MAX_FRACTION * (pre + window)
        shrink_kind = "single" if single_big else ("cumulative" if cum_big else None)
        if drop and shrink_kind and not allow_shrink:
            self._drop_sweep(c, sweep_id)
            return SweepError(409, "sweep_shrink_refused",
                              "the sweep would un-hide too many assets (" + shrink_kind + " guard); resend with "
                              "allow_shrink: true if intended", detail=shrink_kind)
        if drop:
            log.append([now, len(drop)])
            _kv_put(c, "visibility_untombstone_log", json.dumps(log, separators=(",", ":")))
        drop_set = set(drop)
        for part in _chunks(drop):
            c.execute(f"DELETE FROM hidden_tombstones WHERE id IN ({','.join('?' * len(part))})", part)
        kept_absent = [i for i, _, _ in absent if i not in drop_set]
        for part in _chunks(kept_absent):
            c.execute(f"UPDATE hidden_tombstones SET absent_sweeps=absent_sweeps+1 "
                      f"WHERE id IN ({','.join('?' * len(part))})", part)
        purged = list(dict.fromkeys(new_ids + self._purge_all(c)))
        # Conservative: the snapshot is no newer than its generation stamp nor the first chunk's arrival.
        verified = min(float(row["started_at"]), generation / 1000.0)
        _kv_put(c, "visibility_verified_at", repr(verified))
        _kv_put(c, "visibility_last_sweep", f"{sweep_id}:{seq}")
        _kv_put(c, "visibility_sweep_generation", generation)
        c.execute("DELETE FROM kv WHERE key='visibility_sweep_pre_count'")
        self._drop_sweep(c, sweep_id)
        return Applied(purged, scrub=tuple(chunk), added=len(new_ids), removed=len(drop),
                       stale=len(kept_absent), tombstones=self._count(c), verified_at=verified, complete=True,
                       shrink_allowed=bool(drop and shrink_kind), shrink_kind=shrink_kind if drop else None)

    @staticmethod
    def _untombstone_log(c, now: float) -> list[list[float]]:
        """[[time, count], ...] of sweep un-tombstonings within the last 24 h (kv, bounded)."""
        r = c.execute("SELECT value FROM kv WHERE key='visibility_untombstone_log'").fetchone()
        try:
            log = json.loads(r[0]) if r and r[0] else []
        except ValueError:
            log = []
        return [[float(t), int(n)] for t, n in log if now - float(t) < UNTOMBSTONE_WINDOW_S][-1000:]

    def delta(self, add: list[str], remove: list[str], generation: int) -> Applied:
        """Immediate change from the connector's PhotoKit observer. Never refreshes verified_at. Adds are always
        applied (generation = max); a removal applies only if `generation` is strictly greater than the tombstone's
        generation, otherwise it is ignored and counted as stale."""
        self.check_generation(generation)
        at = _fmt(datetime.fromtimestamp(_now(), tz=timezone.utc))

        def body(c):
            new_ids = self._tombstone(c, add, at, generation) if add else []
            removed = stale = 0
            for part in _chunks(list(dict.fromkeys(remove))):
                q = ",".join("?" * len(part))
                present = c.execute(f"SELECT COUNT(*) FROM hidden_tombstones WHERE id IN ({q})", part).fetchone()[0]
                n = c.execute(f"DELETE FROM hidden_tombstones WHERE id IN ({q}) AND generation<?",
                              [*part, generation]).rowcount
                removed += n
                stale += present - n
            purged = list(dict.fromkeys(new_ids + self._purge_all(c)))
            return Applied(purged, scrub=tuple(dict.fromkeys(add)), added=len(new_ids), removed=removed,
                           stale=stale, tombstones=self._count(c), verified_at=self._verified(c))

        return self._with_hook_recovery(body, add)

    @staticmethod
    def _count(c) -> int:
        return int(c.execute("SELECT COUNT(*) FROM hidden_tombstones").fetchone()[0])

    @staticmethod
    def _verified(c) -> float | None:
        r = c.execute("SELECT value FROM kv WHERE key='visibility_verified_at'").fetchone()
        try:
            return float(r[0]) if r and r[0] not in (None, "") else None
        except ValueError:
            return None

    @staticmethod
    def _revoke_seq(c) -> int:
        r = c.execute("SELECT seq FROM sqlite_sequence WHERE name='revocations'").fetchone()
        f = c.execute("SELECT value FROM kv WHERE key='revocations_floor'").fetchone()
        return max(int(r[0]) if r else 0, int(f[0]) if f else 1)

    # ---- revocation feed ---------------------------------------------------------------------------------
    def revoked(self, since: int, limit: int, client_floor: int = 0) -> dict:
        """Ids revoked after `since`, never older than the client's pairing (`client_floor` = revoke_seq when it
        paired): a device only learns ids it could have held. reset=true when the client's position predates the
        oldest retained revocation or its pairing (purge everything, continue from next_seq), or is ahead of the
        hub (hub data loss/restore)."""
        with self.db.tx() as c:
            current = self._revoke_seq(c)
            fl = c.execute("SELECT value FROM kv WHERE key='revocations_floor'").fetchone()
            floor = max(int(fl[0]) if fl else 1, client_floor)
            if since < floor or since > current:
                return {"ids": [], "next_seq": current, "reset": True, "more": False}
            rows = c.execute("SELECT seq, asset_id FROM revocations WHERE seq>? ORDER BY seq LIMIT ?",
                             (since, limit + 1)).fetchall()
        more = len(rows) > limit
        rows = rows[:limit]
        nxt = rows[-1][0] if rows else current
        return {"ids": [r[1] for r in rows], "next_seq": int(nxt), "reset": False, "more": more}

    def prune_revocations(self) -> tuple[int, int]:
        """Drop revocations older than the retention window, and the oldest beyond max_revocations. Raises the floor
        to the highest pruned seq so clients behind it get reset=true. Returns (pruned, floor)."""
        cutoff = _fmt(datetime.fromtimestamp(_now() - self.retention_s, tz=timezone.utc))
        with self.db.tx() as c:
            hi_age = c.execute("SELECT MAX(seq) FROM revocations WHERE at<?", (cutoff,)).fetchone()[0]
            total = c.execute("SELECT COUNT(*) FROM revocations").fetchone()[0]
            hi_cnt = None
            if total > self.max_revocations:
                hi_cnt = c.execute("SELECT seq FROM revocations ORDER BY seq LIMIT 1 OFFSET ?",
                                   (total - self.max_revocations - 1,)).fetchone()[0]
            hi = max(x for x in (hi_age, hi_cnt, 0) if x is not None)
            fl = c.execute("SELECT value FROM kv WHERE key='revocations_floor'").fetchone()
            floor = int(fl[0]) if fl else 1
            if hi <= 0:
                return 0, floor
            n = c.execute("DELETE FROM revocations WHERE seq<=?", (hi,)).rowcount
            if hi > floor:
                floor = hi
                _kv_put(c, "revocations_floor", floor)
            return n, floor

    def reset_feed(self) -> int:
        """Force every device to purge its whole cache (e.g. after restoring an older hub database). The floor jumps
        FEED_RESET_OFFSET past the current seq (so it is also past anything a phone consumed from a newer database
        that was lost), and the sequence moves to the floor so new revocations stay above it."""
        with self.db.tx() as c:
            floor = self._revoke_seq(c) + FEED_RESET_OFFSET
            _kv_put(c, "revocations_floor", floor)
            c.execute("UPDATE sqlite_sequence SET seq=? WHERE name='revocations'", (floor,))
            return floor
