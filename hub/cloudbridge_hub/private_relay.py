# SPDX-FileCopyrightText: 2026 CloudBridge contributors
# SPDX-License-Identifier: AGPL-3.0-only

"""In-memory relay for the Private gallery (Hidden album), docs/api-reference.md section 5a (v2).

Rule: hidden photos and their metadata are never stored outside the Mac. This registry is the only place the
hub ever holds anything private, and it lives in process memory only:

- no SQLite row, no file, no cache entry, no log line; a hub restart empties it;
- jobs are bounded (``max_pending``) and expire ``ttl_s`` after creation;
- answered job ids (random, carrying no private data) are remembered for ``ttl_s`` only so that a second answer
  gets ``409`` instead of ``404``;
- reprs never include job ids, private ids, offsets or payloads, so a stray traceback cannot leak them.

The registry is thread-safe and does not assume a single event loop: each waiting device request owns a Future on
its own loop, and other loops/threads settle it with ``call_soon_threadsafe``. (Production runs one uvicorn loop;
the test client runs one loop per request.)
"""

from __future__ import annotations

import asyncio
import re
import secrets
import threading
import time
from dataclasses import dataclass, field
from typing import Any

PRIVATE_KINDS = ("private.list", "private.thumb", "private.preview", "private.original")
PRIVATE_SCOPES = ("synthetic", "all")
# All validation uses re.fullmatch (`$` would also accept a trailing newline).
PRIVATE_ID_RE = re.compile(r"[a-z2-7]{26}")
PRIVATE_JOB_ID_RE = re.compile(r"[0-9a-f]{32}")
PRIVATE_ERROR_RE = re.compile(r"[a-z0-9_.#-]{1,64}")
TOMBSTONE_MAX = 4096


class RelayBusy(Exception):
    """The registry already holds ``max_pending`` jobs."""


class RelayGone(Exception):
    """Unknown job id, or the job expired / its device request already ended."""


class RelayConflict(Exception):
    """The job was already answered (or is being answered)."""


@dataclass(repr=False)
class Outcome:
    status: str  # "ok" | "failed" | "busy" (the Mac's private job queue was full: retryable) | "timeout"
    body: bytes | None = field(default=None)
    content_type: str | None = None
    total: int | None = None  # private.original: the full size of the resource

    def __repr__(self) -> str:  # never the payload
        return f"<Outcome {self.status}>"


@dataclass(eq=False, repr=False)
class PrivateJob:
    job_id: str
    kind: str
    private_id: str | None
    offset: int | None
    limit: int | None
    deadline: float
    loop: asyncio.AbstractEventLoop
    future: asyncio.Future
    state: str = "pending"  # pending -> running (handed out) -> answering (connector PUT/fail in progress)
    range_start: int | None = None   # private.original only
    range_length: int | None = None
    scope: str = "synthetic"         # the hub's scope; the connector applies the stricter of this and its own

    def handout(self) -> dict[str, Any]:
        return {"job_id": self.job_id, "kind": self.kind, "private_id": self.private_id,
                "offset": self.offset, "limit": self.limit, "range_start": self.range_start,
                "range_length": self.range_length, "scope": self.scope}

    def __repr__(self) -> str:  # never ids or parameters
        return f"<PrivateJob {self.kind} {self.state}>"


def _settle(job: PrivateJob, outcome: Outcome) -> None:
    fut, loop = job.future, job.loop

    def _set() -> None:
        if not fut.done():
            fut.set_result(outcome)

    try:
        current = asyncio.get_running_loop()
    except RuntimeError:
        current = None
    try:
        if current is loop:
            _set()
        else:
            loop.call_soon_threadsafe(_set)
    except RuntimeError:  # the waiter's loop is already closed: nobody is waiting any more
        pass


class PrivateRelay:
    def __init__(self, max_pending: int = 64, ttl_s: float = 30.0):
        self.max_pending = int(max_pending)
        self.ttl_s = float(ttl_s)
        self._jobs: dict[str, PrivateJob] = {}
        self._answered: dict[str, float] = {}  # job id -> expiry (monotonic); ids only, insertion = expiry order
        self._waiters: set[tuple[asyncio.AbstractEventLoop, asyncio.Event]] = set()
        self._lock = threading.Lock()

    # ---- internal --------------------------------------------------------------------------------------
    def _sweep_locked(self, now: float) -> list[PrivateJob]:
        expired = [j for j in self._jobs.values() if now >= j.deadline]
        for j in expired:
            del self._jobs[j.job_id]
        while self._answered:
            jid, exp = next(iter(self._answered.items()))
            if now < exp:
                break
            del self._answered[jid]
        return expired

    def _sweep(self) -> None:
        with self._lock:
            expired = self._sweep_locked(time.monotonic())
        for j in expired:
            _settle(j, Outcome("timeout"))

    def _wake(self) -> None:
        with self._lock:
            waiters = list(self._waiters)
        for loop, ev in waiters:
            try:
                loop.call_soon_threadsafe(ev.set)
            except RuntimeError:
                pass

    # ---- device side -----------------------------------------------------------------------------------
    def submit(self, kind: str, private_id: str | None = None, offset: int | None = None,
               limit: int | None = None, range_start: int | None = None, range_length: int | None = None,
               scope: str = "synthetic") -> PrivateJob:
        if kind not in PRIVATE_KINDS:
            raise ValueError("unknown private job kind")
        if scope not in PRIVATE_SCOPES:
            raise ValueError("unknown private scope")
        if kind == "private.original" and (range_start is None or range_start < 0 or not range_length
                                           or range_length < 1):
            raise ValueError("private.original needs a byte range")
        loop = asyncio.get_running_loop()
        now = time.monotonic()
        with self._lock:
            expired = self._sweep_locked(now)
            if len(self._jobs) >= self.max_pending:
                busy = True
            else:
                busy = False
                jid = secrets.token_hex(16)
                while jid in self._jobs or jid in self._answered:
                    jid = secrets.token_hex(16)
                job = PrivateJob(jid, kind, private_id, offset, limit, now + self.ttl_s, loop, loop.create_future(),
                                 range_start=range_start, range_length=range_length, scope=scope)
                self._jobs[jid] = job
        for j in expired:
            _settle(j, Outcome("timeout"))
        if busy:
            raise RelayBusy()
        self._wake()
        return job

    async def wait(self, job: PrivateJob) -> Outcome:
        remaining = job.deadline - time.monotonic()
        if remaining <= 0:
            return Outcome("timeout")
        try:
            return await asyncio.wait_for(job.future, remaining)
        except TimeoutError:
            return Outcome("timeout")

    def discard(self, job: PrivateJob) -> None:
        """The device request is over (answered, timed out or disconnected): forget the job."""
        with self._lock:
            if self._jobs.get(job.job_id) is job:
                del self._jobs[job.job_id]

    # ---- connector side --------------------------------------------------------------------------------
    def take_pending(self, n: int) -> list[dict[str, Any]]:
        if n <= 0:
            return []
        out: list[dict[str, Any]] = []
        with self._lock:
            expired = self._sweep_locked(time.monotonic())
            for job in self._jobs.values():
                if job.state == "pending":
                    job.state = "running"
                    out.append(job.handout())
                    if len(out) >= n:
                        break
        for j in expired:
            _settle(j, Outcome("timeout"))
        return out

    def claim(self, job_id: str) -> PrivateJob:
        """Reserve a job for one connector answer. RelayGone if unknown/expired, RelayConflict if answered."""
        with self._lock:
            expired = self._sweep_locked(time.monotonic())
            job = self._jobs.get(job_id)
            if job is None:
                conflict = job_id in self._answered
            else:
                conflict = job.state == "answering"
                if not conflict:
                    job.state = "answering"
        for j in expired:
            _settle(j, Outcome("timeout"))
        if job is None and not conflict:
            raise RelayGone()
        if conflict:
            raise RelayConflict()
        return job

    def finish(self, job: PrivateJob, outcome: Outcome) -> bool:
        """Hand the outcome to the waiting device request. False if that request is already gone."""
        with self._lock:
            if self._jobs.get(job.job_id) is not job:
                return False
            del self._jobs[job.job_id]
            self._answered[job.job_id] = time.monotonic() + self.ttl_s
            while len(self._answered) > TOMBSTONE_MAX:
                del self._answered[next(iter(self._answered))]
        _settle(job, outcome)
        return True

    def fail(self, job: PrivateJob, busy: bool = False) -> bool:
        """``busy``: the connector was overloaded (retryable); anything else is a generic failure."""
        return self.finish(job, Outcome("busy" if busy else "failed"))

    async def wait_for_work(self, timeout: float) -> None:
        """Block a connector long-poll until a private job is submitted, or ``timeout`` elapses."""
        entry = (asyncio.get_running_loop(), asyncio.Event())
        with self._lock:
            if any(j.state == "pending" for j in self._jobs.values()):
                return
            self._waiters.add(entry)
        try:
            await asyncio.wait_for(entry[1].wait(), timeout)
        except TimeoutError:
            pass
        finally:
            with self._lock:
                self._waiters.discard(entry)

    # ---- introspection / lifecycle ---------------------------------------------------------------------
    def pending_count(self) -> int:
        self._sweep()
        with self._lock:
            return sum(1 for j in self._jobs.values() if j.state == "pending")

    def __len__(self) -> int:
        self._sweep()
        with self._lock:
            return len(self._jobs)

    def clear(self) -> None:
        """Hub shutdown: drop everything; waiting device requests get a generic failure."""
        with self._lock:
            jobs = list(self._jobs.values())
            self._jobs.clear()
            self._answered.clear()
        for j in jobs:
            _settle(j, Outcome("failed"))
