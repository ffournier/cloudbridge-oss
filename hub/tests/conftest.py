# SPDX-FileCopyrightText: 2026 CloudBridge contributors
# SPDX-License-Identifier: AGPL-3.0-only

"""Shared fixtures. All data is synthetic; every test gets its own temporary data dir."""

from __future__ import annotations

import base64
import hashlib
import os
import random
from datetime import datetime, timedelta, timezone

import pytest
from fastapi.testclient import TestClient

from cloudbridge_hub.app import create_app
from cloudbridge_hub.config import Settings
from cloudbridge_hub.db import now_ts
from cloudbridge_hub.security import hash_secret

JPEG = b"\xff\xd8\xff\xe0" + b"synthetic-thumb" * 10


def make_settings(tmp_path, **over) -> Settings:
    s = Settings()
    s.data_dir = tmp_path / "data"
    s.min_free_disk_bytes = 0
    s.rate_ip_per_min = 1_000_000
    s.rate_general_per_min = 1_000_000
    s.rate_thumb_per_min = 1_000_000
    s.rate_pair_per_min = 1000
    s.rate_pair_global_per_2min = 1000
    s.rate_authfail_per_min = 1000
    s.rate_authfail_ip_per_min = 1000
    for k, v in over.items():
        setattr(s, k, v)
    return s


class Hub:
    def __init__(self, tmp_path, modules=None, verified: bool = True, **over):
        self.settings = make_settings(tmp_path, **over)
        self.app = create_app(self.settings, modules=modules)
        self.db = self.app.state.db
        self.client = TestClient(self.app)
        self._n = 0
        if verified:
            # Tests that are not about visibility start from a freshly verified state (as after a final sweep), so
            # the 423 expiry gate (docs/api-reference.md section 5b) does not mask what they test. tests/test_visibility.py
            # uses verified=False and real sweeps.
            self.db.kv_set("visibility_verified_at", repr(now_ts()))

    def code(self, role: str, name: str = "test", ttl: float = 120, code: str | None = None) -> str:
        self._n += 1
        code = code or f"TEST{self._n:06d}"  # Crockford alphabet only (no I, L, O, U)
        self.db.run("INSERT INTO pair_codes(code_hash,role,name,expires_at) VALUES(?,?,?,?)",
                    (hash_secret(code), role, name, now_ts() + ttl))
        return code

    def pair(self, role: str) -> tuple[str, dict]:
        code = self.code(role)
        r = self.client.post("/api/v1/pair", json={"code": code, "client_name": "t",
                                                   "platform": "android" if role == "device" else "macos",
                                                   "app_version": "1"})
        assert r.status_code == 201, r.text
        body = r.json()
        return body["client_id"], {"Authorization": f"Bearer {body['token']}"}

    def heartbeat(self, conn_h):
        r = self.client.post("/api/v1/connector/heartbeat", headers=conn_h,
                             json={"version": "t", "photos_authorized": True, "library_available": True})
        assert r.status_code == 200, r.text
        return r.json()


@pytest.fixture(autouse=True)
def _reset_hook_audit_rate_limit():
    """purge_hook_error audit lines are rate-limited per process; each test starts with a clean limiter."""
    from cloudbridge_hub import visibility
    visibility._hook_audit_state.clear()
    yield


@pytest.fixture
def hub(tmp_path):
    h = Hub(tmp_path)
    yield h
    h.client.close()
    h.db.close()


@pytest.fixture
def paired(hub):
    _, dev = hub.pair("device")
    _, conn = hub.pair("connector")
    return hub, dev, conn


def asset_id(i: int) -> str:
    """The connector's id shape (required by /connector/index since 0.2.0): lowercase base32 of SHA-256, 26 chars."""
    return base64.b32encode(hashlib.sha256(f"asset-{i}".encode()).digest()).decode().lower()[:26]


def synth_assets(n: int, start: int = 0, base: datetime | None = None, same_time_every: int = 0) -> list[dict]:
    base = base or datetime(2026, 11, 1, tzinfo=timezone.utc)
    rnd = random.Random(start)
    out = []
    for i in range(start, start + n):
        # Deliberately create timestamp ties to exercise the (created_at, id) tie-break.
        step = i // same_time_every if same_time_every else i
        ts = base - timedelta(hours=7 * step)
        out.append({
            "id": asset_id(i), "created_at": ts.strftime("%Y-%m-%dT%H:%M:%SZ"),
            "media_type": "video" if i % 10 == 0 else "image",
            "subtypes": ["screenshot"] if i % 7 == 0 else (["live"] if i % 5 == 0 else []),
            "width": 4032, "height": 3024, "duration_s": 12.5 if i % 10 == 0 else None,
            "favorite": i % 11 == 0, "filename": None, "uti": None, "file_size": None, "exif": None,
            "location": {"lat": 45.0 + rnd.random(), "lon": 9.0 + rnd.random()} if i % 3 == 0 else None,
            "has_thumb": True, "original_cached": True,  # must be ignored by the hub
        })
    return out


def sha(b: bytes) -> str:
    return hashlib.sha256(b).hexdigest()


def rand_bytes(n: int, seed: int = 0) -> bytes:
    return random.Random(seed).randbytes(n)
