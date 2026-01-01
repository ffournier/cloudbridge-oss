# SPDX-FileCopyrightText: 2026 CloudBridge contributors
# SPDX-License-Identifier: AGPL-3.0-only

"""Private gallery v2 sessions and step-up challenges (docs/api-reference.md section 5a, docs/architecture.md).

A private session is the second authorization factor for every private content request, next to the device's
bearer token. It is opened only with a fresh ECDSA P-256 signature over ``"cloudbridge-private:v1:<client_id>:<nonce>"``,
made through BiometricPrompt by the device's Hidden album key: a Keystore key usable only after a strong biometric,
registered at pairing and stored in ``private_keys`` (private_keys.py). The section 5b step-up key is never accepted.

Everything here lives in process memory only:

- no SQLite row, no file, no log line; a hub restart empties both stores;
- session tokens are kept only as SHA-256 digests; challenge nonces are random and carry no data;
- reprs never include tokens, digests, nonces or addresses, so a stray traceback cannot leak them.

Both stores are thread-safe (one lock each) and take an injectable monotonic clock for tests.
"""

from __future__ import annotations

import base64
import hashlib
import os
import re
import secrets
import threading
import time
from dataclasses import dataclass
from typing import Callable

PRIVATE_SESSION_CONTEXT = "cloudbridge-private:v1:{client_id}:{nonce}"
PRIVATE_NONCE_TTL_S = 120
PRIVATE_MAX_NONCES_PER_CLIENT = 4
PRIVATE_MIN_EVICT_AGE_S = 10
PRIVATE_MAX_SESSIONS = 16
NONCE_RE = re.compile(r"[A-Za-z0-9_-]{43}")    # 32 bytes, base64url without padding
TOKEN_RE = re.compile(r"[A-Za-z0-9_-]{43}")


def _digest(token: str) -> str:
    return hashlib.sha256(token.encode("ascii")).hexdigest()


class SessionInvalid(Exception):
    """The presented session cannot be used. ``reason`` is one of the fixed audit reasons."""

    def __init__(self, reason: str):
        super().__init__(reason)
        self.reason = reason


class TooManyChallenges(Exception):
    def __init__(self, retry_after: float):
        super().__init__("too many outstanding challenges")
        self.retry_after = retry_after


@dataclass(eq=False, repr=False)
class PrivateSession:
    client_id: str
    addr: str
    created: float          # monotonic
    last_used: float        # monotonic
    created_wall: float     # wall clock, for the RFC 3339 times reported to the app

    def __repr__(self) -> str:  # never the client, address or token
        return "<PrivateSession>"


class PrivateChallenges:
    """Single-use step-up challenges for opening a private session, bound to the requesting client."""

    def __init__(self, ttl_s: float = PRIVATE_NONCE_TTL_S, max_per_client: int = PRIVATE_MAX_NONCES_PER_CLIENT,
                 min_evict_age_s: float = PRIVATE_MIN_EVICT_AGE_S, clock: Callable[[], float] = time.monotonic):
        self.ttl_s, self.max_per_client, self.min_evict_age_s = float(ttl_s), int(max_per_client), float(min_evict_age_s)
        self._clock = clock
        self._nonces: dict[str, tuple[str, float]] = {}  # nonce -> (client_id, expires_at monotonic)
        self._lock = threading.Lock()

    def _prune_locked(self, now: float) -> None:
        for k in [k for k, (_, exp) in self._nonces.items() if exp <= now]:
            del self._nonces[k]

    def issue(self, client_id: str) -> tuple[str, float]:
        """Returns (nonce, seconds until it expires). Keeps the newest ``max_per_client`` nonces of a client; the
        oldest is evicted for a new one unless it is younger than ``min_evict_age_s`` (then TooManyChallenges)."""
        with self._lock:
            now = self._clock()
            self._prune_locked(now)
            mine = sorted((exp, k) for k, (cid, exp) in self._nonces.items() if cid == client_id)
            excess = mine[:max(0, len(mine) - self.max_per_client + 1)]
            for exp, _ in excess:
                age = now - (exp - self.ttl_s)
                if age < self.min_evict_age_s:
                    raise TooManyChallenges(self.min_evict_age_s - age)
            for _, k in excess:
                del self._nonces[k]
            nonce = base64.urlsafe_b64encode(os.urandom(32)).rstrip(b"=").decode()
            self._nonces[nonce] = (client_id, now + self.ttl_s)
            return nonce, self.ttl_s

    def consume(self, nonce: str, client_id: str) -> bool:
        """Single use: the nonce is removed whatever the outcome. True only if it was issued to ``client_id`` and has
        not expired."""
        if not isinstance(nonce, str) or not NONCE_RE.fullmatch(nonce):
            return False
        with self._lock:
            entry = self._nonces.pop(nonce, None)
            now = self._clock()
        return entry is not None and secrets.compare_digest(entry[0], client_id) and entry[1] > now

    def drop_client(self, client_id: str) -> None:
        with self._lock:
            for k in [k for k, (cid, _) in self._nonces.items() if cid == client_id]:
                del self._nonces[k]

    def clear(self) -> None:
        with self._lock:
            self._nonces.clear()

    def __len__(self) -> int:
        with self._lock:
            self._prune_locked(self._clock())
            return len(self._nonces)

    def __repr__(self) -> str:
        return "<PrivateChallenges>"


class PrivateSessions:
    """Short-lived private sessions: sliding idle timeout, absolute lifetime, one per device, bounded hub-wide.

    ``open`` returns the token exactly once; only its SHA-256 is stored. ``check`` validates a presented token for the
    authenticated client and source address and slides the idle timeout. Every invalidation path removes the session
    and reports a fixed reason (for the audit line) through ``SessionInvalid`` or the return value of ``drop_*``.
    """

    def __init__(self, idle_s: float, max_s: float, max_sessions: int = PRIVATE_MAX_SESSIONS,
                 clock: Callable[[], float] = time.monotonic, wall: Callable[[], float] = time.time):
        self.idle_s, self.max_s, self.max_sessions = float(idle_s), float(max_s), int(max_sessions)
        self._clock, self._wall = clock, wall
        self._by_digest: dict[str, PrivateSession] = {}
        self._lock = threading.Lock()

    # ---- internal ------------------------------------------------------------------------------------------
    def _expiry_reason(self, sess: PrivateSession, now: float) -> str | None:
        if now - sess.created >= self.max_s:
            return "expired"
        if now - sess.last_used >= self.idle_s:
            return "idle"
        return None

    def _prune_locked(self, now: float) -> list[tuple[str, str]]:
        """Removes expired sessions; returns (client_id, reason) for each, for auditing."""
        gone: list[tuple[str, str]] = []
        for d, sess in list(self._by_digest.items()):
            reason = self._expiry_reason(sess, now)
            if reason:
                del self._by_digest[d]
                gone.append((sess.client_id, reason))
        return gone

    def times(self, sess: PrivateSession) -> dict:
        """Wall-clock expiry times of a session (seconds since the epoch), for the app."""
        offset = sess.created_wall - sess.created
        return {"idle_expires_at": min(sess.last_used + self.idle_s, sess.created + self.max_s) + offset,
                "expires_at": sess.created + self.max_s + offset}

    # ---- lifecycle -----------------------------------------------------------------------------------------
    def open(self, client_id: str, addr: str) -> tuple[str, PrivateSession, list[tuple[str, str]]]:
        """Opens a session for ``client_id`` from ``addr``. Closes that client's previous session (reason
        ``replaced``) and, at the hub-wide bound, the least recently used other session (reason ``evicted``).
        Returns (token, session, closed) where ``closed`` lists (client_id, reason) of every session removed."""
        token = secrets.token_urlsafe(32)
        with self._lock:
            now = self._clock()
            closed = self._prune_locked(now)
            for d, sess in list(self._by_digest.items()):
                if sess.client_id == client_id:
                    del self._by_digest[d]
                    closed.append((client_id, "replaced"))
            while len(self._by_digest) >= self.max_sessions:
                d, sess = min(self._by_digest.items(), key=lambda kv: kv[1].last_used)
                del self._by_digest[d]
                closed.append((sess.client_id, "evicted"))
            sess = PrivateSession(client_id, addr, now, now, self._wall())
            self._by_digest[_digest(token)] = sess
        return token, sess, closed

    def check(self, token: str | None, client_id: str, addr: str) -> PrivateSession:
        """Validates ``token`` for this client and address and slides its idle timeout. Raises SessionInvalid with
        reason ``required`` (no token), ``invalid`` (unknown or malformed), ``idle`` / ``expired`` (timed out; the
        session is removed) or ``mismatch`` (another client or address presented it; the session is removed)."""
        if not token:
            raise SessionInvalid("required")
        if not isinstance(token, str) or not TOKEN_RE.fullmatch(token):
            raise SessionInvalid("invalid")
        d = _digest(token)
        with self._lock:
            now = self._clock()
            sess = self._by_digest.get(d)
            if sess is None:
                raise SessionInvalid("invalid")
            reason = self._expiry_reason(sess, now)
            if reason is None and not (secrets.compare_digest(sess.client_id, client_id)
                                       and secrets.compare_digest(sess.addr, addr)):
                reason = "mismatch"
            if reason is not None:
                del self._by_digest[d]
                raise SessionInvalid(reason)
            sess.last_used = now
            return sess

    def alive(self, token: str | None, client_id: str, addr: str) -> bool:
        """True if the session is still valid for this client and address, WITHOUT sliding its idle timeout (used
        after a relay wait: bytes are released only to a session that is still open)."""
        if not isinstance(token, str) or not TOKEN_RE.fullmatch(token):
            return False
        with self._lock:
            sess = self._by_digest.get(_digest(token))
            return (sess is not None and self._expiry_reason(sess, self._clock()) is None
                    and secrets.compare_digest(sess.client_id, client_id) and secrets.compare_digest(sess.addr, addr))

    def close(self, token: str | None, client_id: str) -> bool:
        """Closes the session if it belongs to ``client_id``. Silent otherwise (no oracle)."""
        if not isinstance(token, str) or not TOKEN_RE.fullmatch(token):
            return False
        d = _digest(token)
        with self._lock:
            sess = self._by_digest.get(d)
            if sess is None or not secrets.compare_digest(sess.client_id, client_id):
                return False
            del self._by_digest[d]
            return True

    def drop_client(self, client_id: str) -> int:
        with self._lock:
            gone = [d for d, s in self._by_digest.items() if s.client_id == client_id]
            for d in gone:
                del self._by_digest[d]
            return len(gone)

    def drop_all(self) -> list[str]:
        """Drops every session; returns the affected client ids (for auditing)."""
        with self._lock:
            clients = [s.client_id for s in self._by_digest.values()]
            self._by_digest.clear()
            return clients

    def prune(self) -> list[tuple[str, str]]:
        with self._lock:
            return self._prune_locked(self._clock())

    def __len__(self) -> int:
        with self._lock:
            self._prune_locked(self._clock())
            return len(self._by_digest)

    def __repr__(self) -> str:
        return "<PrivateSessions>"


class SyntheticIds:
    """Hub-side defence in depth for scope `synthetic`: the private ids the connector listed (each flagged
    synthetic) recently. Thumb, preview and original requests for any other id are refused without reaching the Mac.
    Memory only, bounded, expiring; cleared whenever every session is dropped."""

    def __init__(self, ttl_s: float, max_ids: int = 10_000, clock: Callable[[], float] = time.monotonic):
        self.ttl_s, self.max_ids, self._clock = float(ttl_s), int(max_ids), clock
        self._ids: dict[str, float] = {}   # private id -> expiry (monotonic); insertion order = age
        self._lock = threading.Lock()

    def add(self, ids) -> None:
        with self._lock:
            exp = self._clock() + self.ttl_s
            for pid in ids:
                self._ids.pop(pid, None)
                self._ids[pid] = exp
            while len(self._ids) > self.max_ids:
                del self._ids[next(iter(self._ids))]

    def allowed(self, pid: str) -> bool:
        with self._lock:
            exp = self._ids.get(pid)
            if exp is None:
                return False
            if exp <= self._clock():
                del self._ids[pid]
                return False
            return True

    def clear(self) -> None:
        with self._lock:
            self._ids.clear()

    def __len__(self) -> int:
        with self._lock:
            return len(self._ids)

    def __repr__(self) -> str:
        return "<SyntheticIds>"


def private_signed_message(client_id: str, nonce: str) -> bytes:
    return PRIVATE_SESSION_CONTEXT.format(client_id=client_id, nonce=nonce).encode("utf-8")
