# SPDX-FileCopyrightText: 2026 CloudBridge contributors
# SPDX-License-Identifier: AGPL-3.0-only

"""Tokens, pairing codes, constant-time checks, rate limiting, ID validation and audit logging."""

from __future__ import annotations

import base64
import hashlib
import hmac
import json
import logging
import re
import secrets
import sys
import threading
import time

CROCKFORD = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
# All validation uses re.fullmatch: `$` would also accept a trailing newline.
_ID_RE = re.compile(r"[A-Za-z0-9_-]{1,64}")
_HEX64_RE = re.compile(r"[0-9a-f]{64}")
_UINT_RE = re.compile(r"[0-9]{1,18}")
_MIME_RE = re.compile(r"[A-Za-z0-9!#$&^_.+-]{1,64}/[A-Za-z0-9!#$&^_.+-]{1,64}")


def parse_uint(value: str | None) -> int | None:
    """Strict non-negative integer (header values). None if absent; ValueError if malformed."""
    if value is None:
        return None
    if not _UINT_RE.fullmatch(value):
        raise ValueError("not an unsigned integer")
    return int(value)


def valid_mime(value: str | None) -> bool:
    return bool(value) and bool(_MIME_RE.fullmatch(value))


def media_mime(value: str | None) -> str:
    """MIME type safe to serve for original media: image/* or video/* as given, anything else octet-stream."""
    v = (value or "").split(";")[0].strip().lower()
    if valid_mime(v) and (v.startswith("image/") or v.startswith("video/")):
        return v
    return "application/octet-stream"


def new_token() -> str:
    """32 random bytes, base64url without padding. Shown once, never stored."""
    return base64.urlsafe_b64encode(secrets.token_bytes(32)).rstrip(b"=").decode("ascii")


def hash_secret(value: str) -> str:
    return hashlib.sha256(value.encode("utf-8")).hexdigest()


def new_pair_code() -> str:
    return "".join(secrets.choice(CROCKFORD) for _ in range(10))


def normalize_pair_code(code: str) -> str:
    c = code.strip().upper().replace("-", "").replace(" ", "")
    # Crockford decoding aliases.
    return c.replace("O", "0").replace("I", "1").replace("L", "1")


def ct_equal(a: str, b: str) -> bool:
    return hmac.compare_digest(a.encode("utf-8"), b.encode("utf-8"))


def new_id() -> str:
    return secrets.token_hex(16)


def valid_id(value: str) -> bool:
    return isinstance(value, str) and bool(_ID_RE.fullmatch(value))


def valid_sha256(value: str | None) -> bool:
    return isinstance(value, str) and bool(_HEX64_RE.fullmatch(value))


class TokenBucket:
    """Thread-safe in-memory token buckets keyed by string. capacity tokens, refilled over `per` seconds."""

    def __init__(self, capacity: int, per: float = 60.0, max_keys: int = 100_000):
        self.capacity = float(capacity)
        self.rate = capacity / per
        self.max_keys = max_keys
        self._b: dict[str, tuple[float, float]] = {}
        self._lock = threading.Lock()

    def take(self, key: str) -> float:
        """Consume one token. Returns 0 when allowed, else seconds until a token is available."""
        now = time.monotonic()
        with self._lock:
            tokens, last = self._b.get(key, (self.capacity, now))
            tokens = min(self.capacity, tokens + (now - last) * self.rate)
            if tokens >= 1.0:
                self._b[key] = (tokens - 1.0, now)
                if len(self._b) > self.max_keys:
                    self._prune(now)
                return 0.0
            self._b[key] = (tokens, now)
            return (1.0 - tokens) / self.rate if self.rate > 0 else 60.0

    def _prune(self, now: float) -> None:
        full_after = self.capacity / self.rate if self.rate > 0 else 0
        for k in [k for k, (_, last) in self._b.items() if now - last > full_after]:
            del self._b[k]

    def reset(self) -> None:
        with self._lock:
            self._b.clear()


_audit_logger = logging.getLogger("cloudbridge.audit")
if not _audit_logger.handlers:
    _h = logging.StreamHandler(sys.stdout)
    _h.setFormatter(logging.Formatter("%(message)s"))
    _audit_logger.addHandler(_h)
    _audit_logger.setLevel(logging.INFO)
    _audit_logger.propagate = False

# Only these keys may ever be written to the audit log. Filenames, locations, EXIF and tokens are never allowed.
_AUDIT_KEYS = {"event", "client_id", "status", "role", "method", "route", "job_id", "upload_id", "kind", "ip", "ms",
               "reason", "count",
               # Module task queue (schema v5): the random task id, never its payload, result or asset ids.
               "task_id",
               # Visibility (docs/api-reference.md section 5b): integer counts, seq numbers and policy names only. Asset ids and
               # tombstone ids are never audited.
               "added", "removed", "stale", "dropped", "tombstones", "seq", "policy_from", "policy_to"}
# Private gallery routes (docs/api-reference.md section 5a) log route template, client, status, duration and a fixed reason code
# (session events, rejections) only: never a private id, offset, limit, range, job id, kind or connector-supplied text.
_PRIVATE_AUDIT_KEYS = {"event", "client_id", "status", "method", "route", "ip", "ms", "reason"}
_PRIVATE_PREFIXES = ("/api/v1/private/", "/api/v1/connector/private/")


def is_private_path(path: str) -> bool:
    return path in ("/api/v1/private", "/api/v1/connector/private") or path.startswith(_PRIVATE_PREFIXES)


def audit(event: str, client_id: str | None = None, status: int | str | None = None, *, private: bool = False,
          **extra) -> None:
    rec = {"ts": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()), "event": event, "client_id": client_id,
           "status": status}
    allowed = _PRIVATE_AUDIT_KEYS if private else _AUDIT_KEYS
    for k, v in extra.items():
        if k in allowed:
            rec[k] = v
    _audit_logger.info(json.dumps(rec, separators=(",", ":")))
