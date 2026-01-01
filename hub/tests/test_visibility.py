# SPDX-FileCopyrightText: 2026 CloudBridge contributors
# SPDX-License-Identifier: AGPL-3.0-only

"""Visibility enforcement (docs/api-reference.md section 5b): tombstones, sweeps, deltas, expiry, policies, revocation feed,
schema v2 -> v3 migration, and the Private gallery kill switch. All data is synthetic."""

from __future__ import annotations

import asyncio
import base64
import hashlib
import io
import json
import os
import logging
import secrets
import shutil
import sqlite3
from datetime import datetime, timedelta, timezone

import pytest

from cloudbridge_hub import cli, visibility
from cloudbridge_hub.config import Settings
from cloudbridge_hub.db import SCHEMA_VERSION, now_ts
from conftest import Hub, sha
from test_uploads import upload_all

T0 = 1_900_000_000.0
RECENT = (datetime.now(timezone.utc) - timedelta(days=1)).strftime("%Y-%m-%dT%H:%M:%SZ")
YEAR, MONTH = int(RECENT[:4]), int(RECENT[5:7])
TAG = secrets.token_hex(6)
FILENAME_MARK = f"SECRETNAME{TAG}.HEIC"
MAKE_MARK = f"SECRETMAKE{TAG}"
THUMB_MARK = f"THUMBMARK{TAG}".encode()          # hidden assets' thumbnails
VISIBLE_THUMB_MARK = f"VISIBLETHUMB{TAG}".encode()  # visible assets' thumbnails
PREVIEW_MARK = f"PREVIEWMARK{TAG}".encode()
ORIGINAL_MARK = f"ORIGINALMARK{TAG}".encode()


def b32id(tag: str) -> str:
    """Same shape as the connector's ids: lowercase RFC 4648 base32 of SHA-256, first 26 chars."""
    return base64.b32encode(hashlib.sha256(tag.encode()).digest()).decode().lower()[:26]


class Clock:
    def __init__(self, t: float):
        self.t = t

    def __call__(self) -> float:
        return self.t


def mk(aid, filename=None, make=None):
    return {"id": aid, "created_at": RECENT, "media_type": "image", "subtypes": ["screenshot"], "width": 10,
            "height": 10, "duration_s": None, "favorite": True, "filename": filename, "uti": None,
            "file_size": None, "exif": {"make": make} if make else None, "location": None}


def jpeg(mark: bytes) -> bytes:
    return b"\xff\xd8\xff\xe0" + mark + b"\x00" * 32


_LAST_GEN = [0]
_SWEEP_GEN: dict[str, int] = {}


@pytest.fixture(autouse=True)
def _fresh_generations():
    """Each test gets its own database, so generations restart per test."""
    _LAST_GEN[0] = 0
    _SWEEP_GEN.clear()


def next_gen() -> int:
    """A realistic connector generation: the (mocked) clock in ms, strictly increasing within a test."""
    _LAST_GEN[0] = max(_LAST_GEN[0] + 1, int(visibility._now() * 1000))
    return _LAST_GEN[0]


def raw_sweep(hub, headers, body):
    """POST one sweep chunk. Unless the body names a generation, all chunks of one sweep_id share a fresh one."""
    body = dict(body)
    if "generation" not in body:
        body["generation"] = _SWEEP_GEN.setdefault(str(body.get("sweep_id")), next_gen())
    return hub.client.post("/api/v1/connector/visibility/sweep", headers=headers, json=body)


def sweep(hub, conn, ids, chunk=5000, sweep_id=None, generation=None, allow_shrink=False):
    sid = sweep_id or secrets.token_hex(16)
    g = next_gen() if generation is None else generation
    parts = [ids[i:i + chunk] for i in range(0, len(ids), chunk)] or [[]]
    r = None
    for n, part in enumerate(parts):
        last = n == len(parts) - 1
        r = raw_sweep(hub, conn, {"sweep_id": sid, "seq": n, "hidden_ids": part, "final": last, "generation": g,
                                  "allow_shrink": allow_shrink and last})
        assert r.status_code == 200, r.text
    return r.json()


def stepup_keypair():
    from cryptography.hazmat.primitives.asymmetric import ec
    from cryptography.hazmat.primitives.serialization import Encoding, PublicFormat
    key = ec.generate_private_key(ec.SECP256R1())
    spki = key.public_key().public_bytes(Encoding.DER, PublicFormat.SubjectPublicKeyInfo)
    return key, base64.b64encode(spki).decode()


def pair_stepup(hub):
    """Pair a device that registers a step-up key (as the Android app does with a Keystore key)."""
    key, spki = stepup_keypair()
    r = hub.client.post("/api/v1/pair", json={"code": hub.code("device"), "client_name": "t", "platform": "android",
                                              "app_version": "1", "stepup_public_key": spki})
    assert r.status_code == 201, r.text
    return {"Authorization": f"Bearer {r.json()['token']}"}, key


def sign_relax(key, policy, nonce):
    from cryptography.hazmat.primitives import hashes
    from cryptography.hazmat.primitives.asymmetric import ec
    sig = key.sign(f"cloudbridge-relax:v1:{policy}:{nonce}".encode(), ec.ECDSA(hashes.SHA256()))
    return base64.b64encode(sig).decode()


def relax(hub, headers, key, policy, consent=False):
    nonce = hub.client.post("/api/v1/visibility/challenge", headers=headers).json()["nonce"]
    return hub.client.put("/api/v1/visibility/policy", headers=headers, json={
        "policy": policy, "extended_consent": consent, "nonce": nonce, "signature": sign_relax(key, policy, nonce)})


def raw_delta(hub, headers, body):
    body = dict(body)
    body.setdefault("generation", next_gen())
    return hub.client.post("/api/v1/connector/visibility/delta", headers=headers, json=body)


def delta(hub, conn, add=(), remove=(), generation=None):
    body = {"hidden_add": list(add), "hidden_remove": list(remove)}
    if generation is not None:
        body["generation"] = generation
    r = raw_delta(hub, conn, body)
    assert r.status_code == 200, r.text
    return r.json()


def fulfil(hub, conn, job, data, ctype="image/jpeg", filename=None):
    return hub.client.put(f"/api/v1/connector/jobs/{job['job_id']}/content", headers={
        **conn, "Content-Type": ctype, "X-Content-SHA256": sha(data), "X-Filename": filename or "x.jpg"},
        content=data)


class World:
    def __init__(self, tmp_path, monkeypatch, **over):
        self.clock = Clock(T0)
        monkeypatch.setattr(visibility, "_now", self.clock)
        monkeypatch.setattr(visibility, "_mono", self.clock)  # same timeline unless a test splits them
        self.hub = Hub(tmp_path, verified=False, **over)
        hub = self.hub
        _, self.dev = hub.pair("device")
        _, self.conn = hub.pair("connector")
        hub.heartbeat(self.conn)
        self.V = [b32id(f"visible-{TAG}-{i}") for i in range(3)]
        self.H = [b32id(f"hidden-{TAG}-{i}") for i in range(3)]
        assets = [mk(v) for v in self.V] + [mk(h, filename=FILENAME_MARK, make=MAKE_MARK) for h in self.H]
        r = hub.client.post("/api/v1/connector/index", headers=self.conn, json={
            "assets": assets, "albums": [{"id": "alb1", "title": "A", "kind": "album", "cover_id": self.H[0]}],
            "album_members": {"alb1": [self.H[0], self.V[0]]}})
        assert r.status_code == 200, r.text
        for aid in self.V + self.H:
            mark = VISIBLE_THUMB_MARK if aid in self.V else THUMB_MARK
            r = hub.client.put(f"/api/v1/connector/assets/{aid}/thumb", headers={**self.conn,
                               "Content-Type": "image/jpeg"}, content=jpeg(mark))
            assert r.status_code == 200
        sweep(hub, self.conn, [])  # first verification: nothing hidden yet
        # Cache a preview of H0 and an original of H1; leave a pending preview job for H2.
        assert hub.client.get(f"/api/v1/assets/{self.H[0]}/preview", headers=self.dev).status_code == 202
        assert hub.client.get(f"/api/v1/assets/{self.H[1]}/original", headers=self.dev).status_code == 202
        jobs = hub.client.get("/api/v1/connector/jobs?wait=0", headers=self.conn).json()["jobs"]
        for j in jobs:
            if j["kind"] == "fetch_preview":
                assert fulfil(hub, self.conn, j, jpeg(PREVIEW_MARK), filename=FILENAME_MARK).status_code == 200
            else:
                assert fulfil(hub, self.conn, j, jpeg(ORIGINAL_MARK), filename=FILENAME_MARK).status_code == 200
        assert hub.client.get(f"/api/v1/assets/{self.H[0]}/preview", headers=self.dev).status_code == 200
        assert hub.client.get(f"/api/v1/assets/{self.H[2]}/preview", headers=self.dev).status_code == 202

    def close(self):
        self.hub.client.close()
        self.hub.db.close()

    def get(self, path, **kw):
        return self.hub.client.get(path, headers=self.dev, **kw)

    def n(self, sql, params=()):
        return self.hub.db.one(sql, params)[0]


@pytest.fixture
def world(tmp_path, monkeypatch):
    w = World(tmp_path, monkeypatch)
    yield w
    w.close()


def asset_files(hub, aid):
    d = hub.settings.data_dir
    return [p for p in (d / "thumbs" / aid[:2] / f"{aid}.jpg", d / "cache" / "preview" / f"{aid}.bin",
                        d / "cache" / "original" / f"{aid}.bin") if p.exists()]


# ---------------------------------------------------------------------------------------------------------------
# sweeps and deltas
# ---------------------------------------------------------------------------------------------------------------
def test_full_sweep_tombstones_and_purges(world):
    hub, H, V = world.hub, world.H, world.V
    assert asset_files(hub, H[0]) and asset_files(hub, H[1])
    world.clock.t += 10
    res = sweep(hub, world.conn, H)
    assert res["tombstones"] == 3 and res["complete"] is True and res["added"] == 3 and res["removed"] == 0
    assert res["verified_at"].startswith(datetime.fromtimestamp(world.clock.t, tz=timezone.utc).strftime("%Y-%m-%dT%H"))
    q = ",".join("?" * 3)
    assert world.n(f"SELECT COUNT(*) FROM assets WHERE id IN ({q})", H) == 0
    assert world.n(f"SELECT COUNT(*) FROM album_members WHERE asset_id IN ({q})", H) == 0
    assert hub.db.one("SELECT cover_id FROM albums WHERE id='alb1'")["cover_id"] is None  # not kept at rest
    assert world.n(f"SELECT COUNT(*) FROM jobs WHERE asset_id IN ({q})", H) == 0
    assert world.n(f"SELECT COUNT(*) FROM cache_entries WHERE asset_id IN ({q})", H) == 0
    assert world.n("SELECT COUNT(*) FROM job_watchers WHERE job_id NOT IN (SELECT id FROM jobs)") == 0
    assert world.n(f"SELECT COUNT(*) FROM hidden_tombstones WHERE id IN ({q})", H) == 3
    assert world.n("SELECT COUNT(*) FROM revocations WHERE reason='hidden'") == 3
    for h in H:
        assert asset_files(hub, h) == []
    # Visible assets untouched.
    assert world.n("SELECT COUNT(*) FROM assets") == 3
    assert all(asset_files(hub, v) for v in V)
    # The pending H2 job is gone, so the connector is never asked for it.
    assert hub.client.get("/api/v1/connector/jobs?wait=0", headers=world.conn).json() == {"jobs": []}
    assert world.n("SELECT COUNT(*) FROM visibility_sweeps") == 0
    assert world.n("SELECT COUNT(*) FROM visibility_sweep_ids") == 0


def test_chunked_sweep(world):
    hub, conn, H = world.hub, world.conn, world.H
    extra = [b32id(f"far-{TAG}-{i}") for i in range(7000)]  # hidden ids the hub never indexed
    ids = H + extra
    sid = secrets.token_hex(16)
    world.clock.t += 5

    def post(seq, part, final):
        return raw_sweep(hub, conn, {"sweep_id": sid, "seq": seq, "hidden_ids": part, "final": final})

    vis = hub.app.state.visibility
    before = vis.verified_at()
    r = post(0, ids[:5000], False)
    assert r.status_code == 200 and r.json()["complete"] is False and r.json()["added"] == 5000
    # Each chunk's ids are tombstoned and purged at once (adds are always safe); verification waits for the final.
    assert world.n("SELECT COUNT(*) FROM hidden_tombstones") == 5000
    assert world.n("SELECT COUNT(*) FROM assets WHERE id=?", (H[0],)) == 0 and asset_files(hub, H[0]) == []
    assert world.get(f"/api/v1/assets/{H[0]}").status_code == 404
    assert vis.verified_at() == before
    r = post(0, ids[:5000], False)  # a retried chunk is a no-op
    assert r.status_code == 200 and r.json()["added"] == 0
    r = post(2, ids[5000:], True)
    assert r.status_code == 409 and r.json()["error"]["code"] == "sweep_out_of_order"
    world.clock.t += 60
    r = post(1, ids[5000:], True)
    assert r.status_code == 200 and r.json()["complete"] is True
    assert r.json()["tombstones"] == len(ids) == 7003
    # verified_at is the sweep's first chunk time (conservative), not the final chunk time.
    assert hub.app.state.visibility.verified_at() == T0 + 5
    assert world.n("SELECT COUNT(*) FROM assets WHERE id=?", (H[0],)) == 0
    # A retry of the final chunk (lost response) is idempotent.
    r = post(1, ids[5000:], True)
    assert r.status_code == 200 and r.json()["tombstones"] == 7003
    # A chunk of an unknown sweep that is not seq 0 is refused.
    r = raw_sweep(hub, conn, {"sweep_id": secrets.token_hex(16), "seq": 3, "hidden_ids": [], "final": True})
    assert r.status_code == 409 and r.json()["error"]["code"] == "sweep_unknown"
    # All chunks of one sweep must carry the generation of its first chunk.
    sid2 = secrets.token_hex(16)
    g = next_gen()
    assert raw_sweep(hub, conn, {"sweep_id": sid2, "seq": 0, "hidden_ids": [], "final": False,
                                 "generation": g}).status_code == 200
    r = raw_sweep(hub, conn, {"sweep_id": sid2, "seq": 1, "hidden_ids": [], "final": True, "generation": g + 1})
    assert r.status_code == 422


def test_incomplete_sweep_expires(world):
    hub, conn, H = world.hub, world.conn, world.H
    vis = hub.app.state.visibility
    before = vis.verified_at()
    sid = secrets.token_hex(16)
    r = raw_sweep(hub, conn, {"sweep_id": sid, "seq": 0, "hidden_ids": H, "final": False})
    assert r.status_code == 200
    assert world.n("SELECT COUNT(*) FROM visibility_sweep_ids") == 3
    world.clock.t += 301
    r = raw_sweep(hub, conn, {"sweep_id": sid, "seq": 1, "hidden_ids": [], "final": True})
    assert r.status_code == 409 and r.json()["error"]["code"] == "sweep_unknown"
    assert vis.verified_at() == before
    assert world.n("SELECT COUNT(*) FROM hidden_tombstones") == 3  # chunk adds stay: hiding is always safe
    assert world.n("SELECT COUNT(*) FROM visibility_sweeps") == 0
    assert world.n("SELECT COUNT(*) FROM visibility_sweep_ids") == 0
    # Housekeeping also discards stale sweeps without any request.
    r = raw_sweep(hub, conn, {"sweep_id": secrets.token_hex(16), "seq": 0, "hidden_ids": H, "final": False})
    assert r.status_code == 200
    world.clock.t += 301
    hub.app.state.visibility_housekeeping()
    assert world.n("SELECT COUNT(*) FROM visibility_sweep_ids") == 0


def test_new_sweep_discards_other_incomplete_sweep(world):
    hub, conn, H = world.hub, world.conn, world.H
    r = raw_sweep(hub, conn, {"sweep_id": secrets.token_hex(16), "seq": 0, "hidden_ids": H, "final": False})
    assert r.status_code == 200
    sweep(hub, conn, [H[0]], allow_shrink=True)  # un-hides 2 of 3: above the 20% guard
    assert world.n("SELECT COUNT(*) FROM visibility_sweeps") == 0
    assert world.n("SELECT COUNT(*) FROM hidden_tombstones") == 1


def test_delta_add_and_remove(world):
    hub, conn, H, V = world.hub, world.conn, world.H, world.V
    vis = hub.app.state.visibility
    before = vis.verified_at()
    world.clock.t += 100
    res = delta(hub, conn, add=[H[0]])
    assert res["added"] == 1 and res["tombstones"] == 1
    assert vis.verified_at() == before  # deltas never refresh verified_at
    assert world.n("SELECT COUNT(*) FROM assets WHERE id=?", (H[0],)) == 0
    assert asset_files(hub, H[0]) == []
    assert world.get(f"/api/v1/assets/{H[0]}").status_code == 404
    res = delta(hub, conn, add=[H[0]])  # idempotent
    assert res["added"] == 0 and world.n("SELECT COUNT(*) FROM revocations WHERE reason='hidden'") == 1
    res = delta(hub, conn, remove=[H[0]])
    assert res["removed"] == 1 and res["tombstones"] == 0
    # It comes back through a normal upsert.
    r = hub.client.post("/api/v1/connector/index", headers=conn, json={"assets": [mk(H[0])]})
    assert r.json()["upserted"] == 1 and r.json()["dropped_hidden"] == 0
    assert world.get(f"/api/v1/assets/{H[0]}").status_code == 200
    r = raw_delta(hub, conn, {"hidden_add": [V[0]], "hidden_remove": [V[0]]})
    assert r.status_code == 422
    r = hub.client.post("/api/v1/connector/visibility/delta", headers=conn, json={"hidden_add": [V[0]]})
    assert r.status_code == 422  # generation is required


def test_sweep_keeps_tombstones_added_by_delta_during_the_sweep(world):
    hub, conn, H = world.hub, world.conn, world.H
    sid = secrets.token_hex(16)
    r = raw_sweep(hub, conn, {"sweep_id": sid, "seq": 0, "hidden_ids": [H[1]], "final": False})
    assert r.status_code == 200
    delta(hub, conn, add=[H[0]])  # hidden after the sweep's snapshot was taken
    r = raw_sweep(hub, conn, {"sweep_id": sid, "seq": 1, "hidden_ids": [], "final": True})
    assert r.status_code == 200 and r.json()["stale"] == 1
    assert {x["id"] for x in hub.db.all("SELECT id FROM hidden_tombstones")} == {H[0], H[1]}


def test_restore_after_final_sweep_untombstones(world):
    hub, conn, H = world.hub, world.conn, world.H
    sweep(hub, conn, H)
    res = sweep(hub, conn, [H[0]], allow_shrink=True)  # H1 and H2 are no longer hidden (2 of 3: guard needs it)
    assert res["removed"] == 2 and res["tombstones"] == 1
    r = hub.client.post("/api/v1/connector/index", headers=conn, json={"assets": [mk(h) for h in H]})
    assert r.json()["upserted"] == 2 and r.json()["dropped_hidden"] == 1
    ids = {x["id"] for x in world.get("/api/v1/assets").json()["items"]}
    assert H[1] in ids and H[2] in ids and H[0] not in ids


@pytest.mark.parametrize("body", [
    {"sweep_id": "XYZ", "seq": 0, "hidden_ids": [], "final": True},
    {"sweep_id": "A" * 32, "seq": 0, "hidden_ids": [], "final": True},
    {"sweep_id": "a" * 32, "seq": -1, "hidden_ids": [], "final": True},
    {"sweep_id": "a" * 32, "seq": 0, "hidden_ids": ["UPPERCASEUPPERCASEUPPERCAS"], "final": True},
    {"sweep_id": "a" * 32, "seq": 0, "hidden_ids": ["abc"], "final": True},
    {"sweep_id": "a" * 32, "seq": 0, "hidden_ids": ["a" * 25 + "\n"], "final": True},
    {"sweep_id": "a" * 32, "seq": 0, "hidden_ids": ["a" * 26 + "1"], "final": True},
    {"sweep_id": "a" * 32, "seq": 0, "hidden_ids": [123], "final": True},
    {"sweep_id": "a" * 32, "seq": 0, "hidden_ids": ["a" * 26] * 5001, "final": True},
    {"sweep_id": "a" * 32, "seq": 0, "hidden_ids": [], "final": True, "generation": -1},
    {"sweep_id": "a" * 32, "seq": 0, "hidden_ids": [], "final": True, "generation": "soon"},
    {"sweep_id": "a" * 32, "seq": 0, "hidden_ids": [], "final": True, "generation": None},
])
def test_sweep_validation(world, body):
    r = raw_sweep(world.hub, world.conn, body)
    assert r.status_code in (400, 422), r.text
    for i in body["hidden_ids"][:1]:
        if isinstance(i, str) and len(i) > 3:
            assert i.strip() not in r.text  # never echoed
    assert world.n("SELECT COUNT(*) FROM visibility_sweeps") == 0


def test_visibility_endpoints_role_scoping(world):
    hub = world.hub
    body = {"sweep_id": "a" * 32, "seq": 0, "hidden_ids": [], "final": True}
    assert hub.client.post("/api/v1/connector/visibility/sweep", headers=world.dev, json=body).status_code == 403
    assert hub.client.post("/api/v1/connector/visibility/delta", headers=world.dev, json={}).status_code == 403
    assert hub.client.post("/api/v1/connector/visibility/sweep", json=body).status_code == 401
    assert hub.client.get("/api/v1/visibility", headers=world.conn).status_code == 403
    assert hub.client.put("/api/v1/visibility/policy", headers=world.conn,
                          json={"policy": "strict"}).status_code == 403
    assert hub.client.get("/api/v1/assets/revoked", headers=world.conn).status_code == 403


# ---------------------------------------------------------------------------------------------------------------
# tombstone enforcement
# ---------------------------------------------------------------------------------------------------------------
def test_reupsert_of_tombstoned_id_is_dropped(world):
    hub, conn, H, V = world.hub, world.conn, world.H, world.V
    sweep(hub, conn, [H[0]])
    r = hub.client.post("/api/v1/connector/index", headers=conn, json={
        "assets": [mk(H[0]), mk(V[1])],
        "albums": [{"id": "alb1", "title": "A", "kind": "album", "cover_id": H[0]}],
        "album_members": {"alb1": [H[0], V[0]]}})
    assert r.status_code == 200
    assert r.json()["upserted"] == 1 and r.json()["dropped_hidden"] == 1
    assert world.n("SELECT COUNT(*) FROM assets WHERE id=?", (H[0],)) == 0
    assert world.n("SELECT COUNT(*) FROM album_members WHERE asset_id=?", (H[0],)) == 0
    assert hub.db.one("SELECT cover_id FROM albums WHERE id='alb1'")["cover_id"] is None
    # A connector thumbnail for a tombstoned id is refused and leaves no file.
    r = hub.client.put(f"/api/v1/connector/assets/{H[0]}/thumb", headers={**conn, "Content-Type": "image/jpeg"},
                       content=jpeg(THUMB_MARK))
    assert r.status_code == 404 and H[0] not in r.text
    assert asset_files(hub, H[0]) == []


def test_thumbs_missing_never_returns_tombstoned(world):
    hub, conn, H = world.hub, world.conn, world.H
    sweep(hub, conn, [H[0]])
    # Defense in depth: even a stale row (as if left by an older hub) is not offered to the connector.
    hub.db.run("INSERT INTO assets(id,created_at,media_type,updated_at) VALUES(?,?,?,?)",
               (H[0], RECENT, "image", RECENT))
    new = b32id(f"nothumb-{TAG}")
    hub.client.post("/api/v1/connector/index", headers=conn, json={"assets": [mk(new)]})
    ids = hub.client.get("/api/v1/connector/thumbs/missing", headers=conn).json()["ids"]
    assert new in ids and H[0] not in ids


def test_content_for_job_of_asset_hidden_meanwhile(world):
    hub, conn, dev, V = world.hub, world.conn, world.dev, world.V
    target = b32id(f"late-{TAG}")
    hub.client.post("/api/v1/connector/index", headers=conn, json={"assets": [mk(target)]})
    assert world.get(f"/api/v1/assets/{target}/preview").status_code == 202
    job = [j for j in hub.client.get("/api/v1/connector/jobs?wait=0", headers=conn).json()["jobs"]
           if j["asset_id"] == target][0]
    delta(hub, conn, add=[target])
    r = fulfil(hub, conn, job, jpeg(PREVIEW_MARK))
    assert r.status_code == 404 and target not in r.text
    assert asset_files(hub, target) == []
    assert world.n("SELECT COUNT(*) FROM cache_entries WHERE asset_id=?", (target,)) == 0


def _stale_rows(hub, aid):
    """Re-create rows/files for a tombstoned id directly in the store, as a race could leave them. The v3 triggers
    refuse such writes while the tombstone exists, so the tombstone is lifted for the inserts and then restored:
    this simulates rows written in the instant before the tombstone landed."""
    tomb = hub.db.one("SELECT * FROM hidden_tombstones WHERE id=?", (aid,))
    hub.db.run("DELETE FROM hidden_tombstones WHERE id=?", (aid,))
    try:
        _stale_rows_insert(hub, aid)
    finally:
        hub.db.run("INSERT INTO hidden_tombstones(id,revoke_seq,created_at,generation,absent_sweeps) "
                   "VALUES(?,?,?,?,?)", tuple(tomb))


def _stale_rows_insert(hub, aid):
    hub.db.run("INSERT OR REPLACE INTO assets(id,created_at,media_type,subtypes,subtype_mask,favorite,has_thumb,"
               "thumb_etag,thumb_size,updated_at) VALUES(?,?,?,?,?,?,?,?,?,?)",
               (aid, RECENT, "image", '["screenshot"]', 2, 1, 1, "e" * 32, 10, RECENT))
    hub.db.run("INSERT OR IGNORE INTO album_members(album_id,asset_id) VALUES('alb1',?)", (aid,))
    hub.db.run("UPDATE albums SET cover_id=? WHERE id='alb1'", (aid,))
    st = hub.app.state.storage
    p = st.thumb_path(aid)
    p.parent.mkdir(parents=True, exist_ok=True)
    p.write_bytes(jpeg(THUMB_MARK))
    st.cache_path("preview", aid).write_bytes(jpeg(PREVIEW_MARK))
    hub.db.run("INSERT OR REPLACE INTO cache_entries(kind,asset_id,size,sha256,content_type,filename,last_access) "
               "VALUES('preview',?,?,?,?,?,?)", (aid, 40, "0" * 64, "image/jpeg", None, now_ts()))


def _chk_list(w, aid):
    for q in ("", "?filter=favorites", "?filter=screenshots", "?filter=recent", "?album_id=alb1",
              f"?year={YEAR}&month={MONTH}", f"?year={YEAR}", "?limit=1"):
        r = w.get("/api/v1/assets" + q)
        assert r.status_code == 200, q
        items = r.json()["items"]
        assert items, f"query {q!r} should still return visible assets"
        assert aid not in {x["id"] for x in items}, q
        if r.json()["next_cursor"]:
            r2 = w.get("/api/v1/assets?limit=500&cursor=" + r.json()["next_cursor"])
            assert aid not in {x["id"] for x in r2.json()["items"]}


def _chk_by_month(w, aid):
    months = w.get("/api/v1/assets/summary/by-month").json()["months"]
    assert sum(m["count"] for m in months) == len(w.V)
    assert aid not in {m["cover_id"] for m in months}


def _chk_albums(w, aid):
    al = {a["id"]: a for a in w.get("/api/v1/albums").json()["albums"]}["alb1"]
    assert al["count"] == 1 and al["cover_id"] is None


def _chk_404(path_tpl):
    def chk(w, aid):
        r = w.get(path_tpl.format(aid))
        assert r.status_code == 404 and r.json()["error"]["code"] == "not_found"
        assert aid not in r.text
        assert w.n("SELECT COUNT(*) FROM jobs WHERE asset_id=?", (aid,)) == 0
    return chk


# Every device GET route, classified. A new route must be added to one of these two maps (see the meta test below).
VISUAL_ROUTES = {
    "/api/v1/assets": _chk_list,
    "/api/v1/assets/summary/by-month": _chk_by_month,
    "/api/v1/albums": _chk_albums,
    "/api/v1/assets/{asset_id}": _chk_404("/api/v1/assets/{}"),
    "/api/v1/assets/{asset_id}/thumb": _chk_404("/api/v1/assets/{}/thumb"),
    "/api/v1/assets/{asset_id}/preview": _chk_404("/api/v1/assets/{}/preview"),
    "/api/v1/assets/{asset_id}/original": _chk_404("/api/v1/assets/{}/original"),
}
NON_VISUAL_DEVICE_ROUTES = {
    "/api/v1/me": "identity", "/api/v1/status": "status (any role)", "/api/v1/visibility": "visibility state",
    "/api/v1/assets/revoked": "revocation feed: ids only, must work while expired",
    "/api/v1/jobs/{job_id}": "job state only, scoped to its watchers",
    "/api/v1/tasks/{task_id}": "task state only, scoped to its creator; 404 once it references a tombstoned asset",
    "/api/v1/uploads": "own uploads", "/api/v1/uploads/{upload_id}": "own upload",
}


def test_every_device_route_is_classified(world):
    paths = set()
    for r in world.hub.app.routes:
        p = getattr(r, "path", "")
        if "GET" in (getattr(r, "methods", None) or ()) and p.startswith("/api/v1/") \
                and not p.startswith(("/api/v1/connector/", "/api/v1/m/")) and p not in ("/api/v1/ca",):
            paths.add(p)
    assert paths == set(VISUAL_ROUTES) | set(NON_VISUAL_DEVICE_ROUTES)


@pytest.mark.parametrize("mode", ["purged", "stale_row"])
@pytest.mark.parametrize("route", sorted(VISUAL_ROUTES))
def test_device_routes_exclude_tombstoned(world, route, mode):
    hub, conn, H = world.hub, world.conn, world.H
    sweep(hub, conn, [H[0], H[1], H[2]])
    if mode == "stale_row":
        _stale_rows(hub, H[0])
    VISUAL_ROUTES[route](world, H[0])


def test_startup_purges_stale_rows(tmp_path, monkeypatch):
    w = World(tmp_path, monkeypatch)
    sweep(w.hub, w.conn, [w.H[0]])
    _stale_rows(w.hub, w.H[0])
    w.close()
    hub2 = Hub(tmp_path, verified=False)
    assert hub2.db.one("SELECT COUNT(*) FROM assets WHERE id=?", (w.H[0],))[0] == 0
    assert hub2.db.one("SELECT COUNT(*) FROM cache_entries WHERE asset_id=?", (w.H[0],))[0] == 0
    assert asset_files(hub2, w.H[0]) == []
    hub2.client.close()
    hub2.db.close()


# ---------------------------------------------------------------------------------------------------------------
# tombstoned ids are never served, by any path, even when rows/jobs/files still exist (race or stale state)
# ---------------------------------------------------------------------------------------------------------------
def _race_world(w):
    """X: visible asset with thumb, cached-nothing, pending preview+original jobs, newest in its month, album cover.
    Y: asset without a thumbnail. Then both are tombstoned directly in the table, without the purge, as if a
    request raced the sweep or an older hub left state behind."""
    hub, conn = w.hub, w.conn
    newest = datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    X, Y = b32id(f"race-x-{TAG}"), b32id(f"race-y-{TAG}")
    ax = {**mk(X), "created_at": newest}
    r = hub.client.post("/api/v1/connector/index", headers=conn, json={
        "assets": [ax, mk(Y)], "albums": [{"id": "alb1", "title": "A", "kind": "album", "cover_id": X}],
        "album_members": {"alb1": [X, w.V[0]]}})
    assert r.status_code == 200
    assert hub.client.put(f"/api/v1/connector/assets/{X}/thumb", headers={**conn, "Content-Type": "image/jpeg"},
                          content=jpeg(VISIBLE_THUMB_MARK)).status_code == 200
    # Previously issued URLs that worked before the hide.
    assert w.get(f"/api/v1/assets/{X}").status_code == 200
    assert w.get(f"/api/v1/assets/{X}/thumb").status_code == 200
    assert w.get(f"/api/v1/assets/{X}/preview").status_code == 202
    assert w.get(f"/api/v1/assets/{X}/original").status_code == 202
    assert X in {m["cover_id"] for m in w.get("/api/v1/assets/summary/by-month").json()["months"]}
    jobs = {r["kind"]: r["id"] for r in hub.db.all("SELECT id, kind FROM jobs WHERE asset_id=?", (X,))}
    assert set(jobs) == {"fetch_preview", "fetch_original"}
    for aid in (X, Y):
        hub.db.run("INSERT INTO hidden_tombstones(id,revoke_seq,created_at,generation) VALUES(?,?,?,?)",
                   (aid, 999, RECENT, 0))
    return X, Y, jobs


RACE_MARK = f"RACEPAYLOAD{TAG}".encode()


def _never_content(kind):
    def chk(w, X, Y, jobs):
        before = w.n("SELECT COUNT(*) FROM cache_entries")
        r = fulfil(w.hub, w.conn, {"job_id": jobs["fetch_" + kind]}, jpeg(RACE_MARK))
        assert r.status_code == 404 and X not in r.text
        assert w.n("SELECT COUNT(*) FROM cache_entries WHERE asset_id=?", (X,)) == 0
        assert w.n("SELECT COUNT(*) FROM cache_entries") == before
        assert not (w.hub.settings.data_dir / "cache" / kind / f"{X}.bin").exists()
        assert w.n("SELECT COUNT(*) FROM jobs WHERE id=?", (jobs["fetch_" + kind],)) == 0
        assert not any(RACE_MARK in p.read_bytes() for p in w.hub.settings.data_dir.rglob("*") if p.is_file())
    return chk


def _never_thumb_put(w, X, Y, jobs):
    r = w.hub.client.put(f"/api/v1/connector/assets/{Y}/thumb", headers={**w.conn, "Content-Type": "image/jpeg"},
                         content=jpeg(THUMB_MARK))
    assert r.status_code == 404 and Y not in r.text
    assert asset_files(w.hub, Y) == []
    assert w.n("SELECT has_thumb FROM assets WHERE id=?", (Y,)) == 0


def _never_thumbs_missing(w, X, Y, jobs):
    ids = w.hub.client.get("/api/v1/connector/thumbs/missing", headers=w.conn).json()["ids"]
    assert Y not in ids and X not in ids


def _never_longpoll(w, X, Y, jobs):
    got = w.hub.client.get("/api/v1/connector/jobs?wait=0", headers=w.conn).json()["jobs"]
    assert X not in {j["asset_id"] for j in got}


def _never_device(path_tpl, code=404):
    def chk(w, X, Y, jobs):
        r = w.get(path_tpl.format(X))
        assert r.status_code == code and X not in r.text
    return chk


def _never_by_month(w, X, Y, jobs):
    months = w.get("/api/v1/assets/summary/by-month").json()["months"]
    assert X not in {m["cover_id"] for m in months}
    assert sum(m["count"] for m in months) == len(w.V) + len(w.H)


def _never_album(w, X, Y, jobs):
    al = {a["id"]: a for a in w.get("/api/v1/albums").json()["albums"]}["alb1"]
    assert al["cover_id"] is None and al["count"] == 1


def _never_list(w, X, Y, jobs):
    for q in ("", "?album_id=alb1", "?filter=recent"):
        assert {X, Y}.isdisjoint(x["id"] for x in w.get("/api/v1/assets" + q).json()["items"])


def _never_job_creation(w, X, Y, jobs):
    for kind in ("preview", "original"):
        assert w.get(f"/api/v1/assets/{Y}/{kind}").status_code == 404
    assert w.n("SELECT COUNT(*) FROM jobs WHERE asset_id=?", (Y,)) == 0


NEVER_SERVED = {
    "device_detail": _never_device("/api/v1/assets/{}"),
    "device_thumb": _never_device("/api/v1/assets/{}/thumb"),
    "device_preview": _never_device("/api/v1/assets/{}/preview"),
    "device_original": _never_device("/api/v1/assets/{}/original"),
    "device_list": _never_list,
    "by_month_cover": _never_by_month,
    "album_cover": _never_album,
    "job_creation": _never_job_creation,
    "connector_thumbs_missing": _never_thumbs_missing,
    "connector_job_longpoll": _never_longpoll,
    "connector_thumb_put": _never_thumb_put,
    "connector_preview_content_put": _never_content("preview"),
    "connector_original_content_put": _never_content("original"),
}


@pytest.mark.parametrize("path", sorted(NEVER_SERVED))
def test_tombstoned_never_served(world, path):
    X, Y, jobs = _race_world(world)
    NEVER_SERVED[path](world, X, Y, jobs)


# ---------------------------------------------------------------------------------------------------------------
# deny by default after restart or restore
# ---------------------------------------------------------------------------------------------------------------
def test_restart_denies_until_fresh_final_sweep(tmp_path, monkeypatch):
    w = World(tmp_path, monkeypatch)
    hub, conn, dev, H = w.hub, w.conn, w.dev, w.H
    sweep(hub, conn, [H[0]])
    assert w.get("/api/v1/assets").status_code == 200
    assert hub.heartbeat(conn)["sweep_required"] is False
    t_verified = w.clock.t
    w.clock.t = t_verified + 449            # strict 900 s: half the window not yet elapsed
    assert hub.heartbeat(conn)["sweep_required"] is False
    w.clock.t = t_verified + 451
    assert hub.heartbeat(conn)["sweep_required"] is True
    w.clock.t = t_verified + 10
    w.close()
    hub2 = Hub(tmp_path, verified=False)   # restart: new process image on the same database
    try:
        assert hub2.app.state.visibility.verified_at() is None
        for p in _visual_paths(w):
            assert hub2.client.get(p, headers=dev).status_code == 423, p
        assert hub2.heartbeat(conn)["sweep_required"] is True
        # Tombstones survive the restart and are still enforced while expired.
        r = hub2.client.post("/api/v1/connector/index", headers=conn, json={"assets": [mk(H[0])]})
        assert r.json()["dropped_hidden"] == 1
        assert H[0] not in hub2.client.get("/api/v1/connector/thumbs/missing", headers=conn).json()["ids"]
        # A non-final chunk does not restore; a fresh final sweep does.
        r = raw_sweep(hub2, conn, {"sweep_id": secrets.token_hex(16), "seq": 0, "hidden_ids": [], "final": False})
        assert r.status_code == 200 and r.json()["expired"] is True
        sweep(hub2, conn, [H[0]])
        assert hub2.client.get("/api/v1/assets", headers=dev).status_code == 200
        assert hub2.client.get(f"/api/v1/assets/{H[0]}", headers=dev).status_code == 404
        assert hub2.heartbeat(conn)["sweep_required"] is False
    finally:
        hub2.client.close()
        hub2.db.close()


def test_restored_db_denies_until_sweep_and_keeps_tombstones(tmp_path, monkeypatch):
    w = World(tmp_path, monkeypatch)
    hub, conn, dev, H = w.hub, w.conn, w.dev, w.H
    g_old = next_gen()
    sweep(hub, conn, [H[0]], generation=g_old)
    data = hub.settings.data_dir
    monkeypatch.setenv("CB_DATA_DIR", str(data))
    assert cli.main(["backup-db", "older.db"]) == 0         # this copy has verified_at set and H0 tombstoned
    sweep(hub, conn, [H[0], H[1]])
    w.close()
    for suffix in ("-wal", "-shm"):
        (data / f"hub.db{suffix}").unlink(missing_ok=True)
    shutil.copy(data / "backups" / "older.db", data / "hub.db")
    hub2 = Hub(tmp_path, verified=False)
    try:
        # The restored verified_at is not trusted.
        assert hub2.app.state.visibility.verified_at() is None
        for p in _visual_paths(w):
            assert hub2.client.get(p, headers=dev).status_code == 423, p
        assert hub2.heartbeat(conn)["sweep_required"] is True
        # The restored tombstone set is enforced; its last sweep generation still rejects outdated sweeps.
        assert hub2.app.state.visibility.is_tombstoned(H[0])
        r = hub2.client.post("/api/v1/connector/index", headers=conn, json={"assets": [mk(H[0])]})
        assert r.json()["dropped_hidden"] == 1
        r = raw_sweep(hub2, conn, {"sweep_id": secrets.token_hex(16), "seq": 0, "hidden_ids": [], "final": True,
                                   "generation": g_old})
        assert r.status_code == 409 and r.json()["error"]["code"] == "stale_sweep"
        assert hub2.app.state.visibility.verified_at() is None and hub2.app.state.visibility.is_tombstoned(H[0])
        # A fresh final sweep restores access and re-applies what the restore lost (H1).
        sweep(hub2, conn, [H[0], H[1]])
        assert hub2.client.get("/api/v1/assets", headers=dev).status_code == 200
        for h in (H[0], H[1]):
            assert hub2.client.get(f"/api/v1/assets/{h}", headers=dev).status_code == 404
            assert hub2.client.get(f"/api/v1/assets/{h}/thumb", headers=dev).status_code == 404
    finally:
        hub2.client.close()
        hub2.db.close()


# ---------------------------------------------------------------------------------------------------------------
# generations: outdated messages can't restore a hidden asset
# ---------------------------------------------------------------------------------------------------------------
def test_generations_outdated_messages_cannot_unhide(world):
    hub, conn, H = world.hub, world.conn, world.H
    vis = hub.app.state.visibility
    base = next_gen() + 1000
    g = lambda n: base + n  # noqa: E731
    for _ in range(1100):
        next_gen()  # keep later helper generations above this test's explicit ones

    # Lead scenario: a sweep at g=1 is applied, H0 is hidden at g=2; a late sweep at g=1 omitting H0 is rejected.
    sweep(hub, conn, [], generation=g(1))
    delta(hub, conn, add=[H[0]], generation=g(2))
    verified = vis.verified_at()
    world.clock.t += 30
    r = raw_sweep(hub, conn, {"sweep_id": secrets.token_hex(16), "seq": 0, "hidden_ids": [], "final": True,
                              "generation": g(1)})
    assert r.status_code == 409 and r.json()["error"]["code"] == "stale_sweep"
    assert vis.is_tombstoned(H[0]) and vis.verified_at() == verified
    assert world.n("SELECT COUNT(*) FROM visibility_sweeps") == 0
    # Same rule when the stale generation only shows on the final chunk of a multi-chunk sweep: a newer sweep was
    # applied in between, so this one is rejected at its final chunk and changes nothing.
    sid = secrets.token_hex(16)
    assert raw_sweep(hub, conn, {"sweep_id": sid, "seq": 0, "hidden_ids": [], "final": False,
                                 "generation": g(3)}).status_code == 200
    # (starting another sweep would discard this one, so apply the newer one through the store directly)
    vis.db.kv_set("visibility_sweep_generation", g(4))
    r = raw_sweep(hub, conn, {"sweep_id": sid, "seq": 1, "hidden_ids": [], "final": True, "generation": g(3)})
    assert r.status_code == 409 and r.json()["error"]["code"] == "stale_sweep"
    assert vis.is_tombstoned(H[0]) and vis.verified_at() == verified
    vis.db.kv_set("visibility_sweep_generation", g(1))

    # A sweep newer than the last sweep but older than the tombstone is applied, yet cannot un-hide H0.
    res = sweep(hub, conn, [], generation=g(1) + 1)
    assert res["stale"] == 1 and res["removed"] == 0 and vis.is_tombstoned(H[0])
    # Delta: unhide at g=1 after hide at g=2 -> ignored; unhide at g=2 (equal) -> ignored; unhide at g=3 -> applied.
    res = delta(hub, conn, remove=[H[0]], generation=g(1))
    assert res["removed"] == 0 and res["stale"] == 1 and vis.is_tombstoned(H[0])
    res = delta(hub, conn, remove=[H[0]], generation=g(2))
    assert res["removed"] == 0 and res["stale"] == 1 and vis.is_tombstoned(H[0])
    res = delta(hub, conn, remove=[H[0]], generation=g(5))
    assert res["removed"] == 1 and res["stale"] == 0 and not vis.is_tombstoned(H[0])

    # Adds always apply and keep max(generation): re-hiding with an older generation never lowers it.
    delta(hub, conn, add=[H[1]], generation=g(10))
    delta(hub, conn, add=[H[1]], generation=g(6))
    assert world.n("SELECT generation FROM hidden_tombstones WHERE id=?", (H[1],)) == g(10)
    assert delta(hub, conn, remove=[H[1]], generation=g(9))["stale"] == 1
    # A final sweep that is newer than the last sweep but older than the tombstone keeps it, and a sweep that
    # re-lists a tombstone raises its generation.
    res = sweep(hub, conn, [H[2]], generation=g(7))
    assert vis.is_tombstoned(H[1]) and res["stale"] == 1
    assert world.n("SELECT generation FROM hidden_tombstones WHERE id=?", (H[2],)) == g(7)
    res = sweep(hub, conn, [H[2]], generation=g(11), allow_shrink=True)
    assert not vis.is_tombstoned(H[1]) and res["removed"] == 1


# ---------------------------------------------------------------------------------------------------------------
# expiry and policies
# ---------------------------------------------------------------------------------------------------------------
def _visual_paths(w):
    v = w.V[0]
    return ["/api/v1/assets", "/api/v1/assets/summary/by-month", "/api/v1/albums", f"/api/v1/assets/{v}",
            f"/api/v1/assets/{v}/thumb", f"/api/v1/assets/{v}/preview", f"/api/v1/assets/{v}/original"]


def test_never_verified_is_expired(tmp_path):
    hub = Hub(tmp_path, verified=False)
    _, dev = hub.pair("device")
    for p in ("/api/v1/assets", "/api/v1/albums", "/api/v1/assets/summary/by-month", "/api/v1/assets/abc"):
        r = hub.client.get(p, headers=dev)
        assert r.status_code == 423 and r.json()["error"]["code"] == "visibility_expired"
        assert r.json()["visibility"]["verified_at"] is None
    st = hub.client.get("/api/v1/status", headers=dev).json()["visibility"]
    assert st == {"policy": "strict", "window_s": 900, "verified_at": None, "expired": True}
    # Auth still comes first.
    assert hub.client.get("/api/v1/assets").status_code == 401
    hub.client.close()
    hub.db.close()


@pytest.mark.parametrize("policy,window", [("strict", 900), ("balanced", 86400), ("extended", 604800)])
def test_expiry_per_policy(world, policy, window):
    hub, dev, conn = world.hub, world.dev, world.conn
    if policy == "strict":
        r = hub.client.put("/api/v1/visibility/policy", headers=dev, json={"policy": "strict"})
    else:
        sdev, key = pair_stepup(hub)
        r = relax(hub, sdev, key, policy, consent=policy == "extended")
    assert r.status_code == 200 and r.json()["policy"] == policy and r.json()["window_s"] == window
    world.clock.t = T0 + 1000
    sweep(hub, conn, [])
    t_verified = world.clock.t
    world.clock.t = t_verified + window  # exactly at the edge: still valid
    for p in _visual_paths(world):
        assert world.get(p).status_code in (200, 202), p
    world.clock.t = t_verified + window + 1
    for p in _visual_paths(world):
        r = world.get(p)
        assert r.status_code == 423, p
        assert r.json()["error"]["code"] == "visibility_expired"
        assert r.json()["visibility"]["expired"] is True and r.json()["visibility"]["policy"] == policy
    # Still working while expired: uploads, upload status, /status, /visibility, revoked feed, pairing.
    data = b"synthetic-upload-" + secrets.token_bytes(64)
    uid = upload_all(hub, dev, data)
    r = hub.client.post(f"/api/v1/uploads/{uid}/complete", headers=dev)
    assert r.status_code == 200 and r.json()["state"] == "import_queued"
    assert hub.client.get(f"/api/v1/uploads/{uid}", headers=dev).status_code == 200
    st = hub.client.get("/api/v1/status", headers=dev)
    assert st.status_code == 200 and st.json()["visibility"]["expired"] is True
    v = hub.client.get("/api/v1/visibility", headers=dev).json()
    assert v["expired"] is True and v["window_s"] == window and v["disclosure"].startswith("Photos you hide")
    assert hub.client.get("/api/v1/assets/revoked?since=1", headers=dev).status_code == 200
    hub.pair("device")
    assert hub.client.get("/api/v1/me", headers=dev).status_code == 200
    # Neither a non-final chunk nor a delta restores access; a final sweep does.
    r = raw_sweep(hub, conn, {"sweep_id": secrets.token_hex(16), "seq": 0, "hidden_ids": [], "final": False})
    assert r.status_code == 200 and r.json()["expired"] is True
    delta(hub, conn, add=[world.H[0]])
    assert world.get("/api/v1/assets").status_code == 423
    sweep(hub, conn, [world.H[0]])
    for p in _visual_paths(world):
        assert world.get(p).status_code in (200, 202), p


def test_visibility_reports_own_stepup_key_digest(world):
    hub = world.hub
    dev, key = pair_stepup(hub)
    from cryptography.hazmat.primitives import serialization
    spki = key.public_key().public_bytes(serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo)
    v = hub.client.get("/api/v1/visibility", headers=dev).json()
    assert v["stepup_key_sha256"] == hashlib.sha256(spki).hexdigest()
    _, plain = hub.pair("device")                               # paired without a step-up key
    assert hub.client.get("/api/v1/visibility", headers=plain).json()["stepup_key_sha256"] is None
    dev2, key2 = pair_stepup(hub)                               # each device sees only its own digest
    spki2 = key2.public_key().public_bytes(serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo)
    assert hub.client.get("/api/v1/visibility", headers=dev2).json()["stepup_key_sha256"] == hashlib.sha256(spki2).hexdigest()
    assert hub.client.get("/api/v1/visibility", headers=dev).json()["stepup_key_sha256"] == hashlib.sha256(spki).hexdigest()
    with hub.db.tx() as c:                                      # corrupted stored value: 200 with null, never 500
        c.execute("UPDATE clients SET stepup_public_key='!!not-base64!!' WHERE role='device'")
    r = hub.client.get("/api/v1/visibility", headers=dev)
    assert r.status_code == 200 and r.json()["stepup_key_sha256"] is None


def test_policy_rules_and_audit(world, tmp_path):
    hub = world.hub
    dev, key = pair_stepup(hub)
    buf = io.StringIO()
    handler = logging.StreamHandler(buf)
    lg = logging.getLogger("cloudbridge.audit")
    lg.addHandler(handler)
    try:
        put = lambda body: hub.client.put("/api/v1/visibility/policy", headers=dev, json=body)  # noqa: E731
        assert hub.client.get("/api/v1/visibility", headers=dev).json()["policy"] == "strict"
        assert relax(hub, dev, key, "balanced").status_code == 200                # relax with step-up
        r = relax(hub, dev, key, "extended")                                      # relax without consent
        assert r.status_code == 422 and r.json()["error"]["code"] == "consent_required"
        assert hub.client.get("/api/v1/visibility", headers=dev).json()["policy"] == "balanced"
        assert relax(hub, dev, key, "extended", consent=True).json()["policy"] == "extended"
        assert put({"policy": "strict"}).json()["window_s"] == 900                # tightening: no step-up
        assert put({"policy": "lax"}).status_code == 422
        assert put({"policy": "STRICT"}).status_code == 422
    finally:
        lg.removeHandler(handler)
    recs = [json.loads(x) for x in buf.getvalue().splitlines() if '"visibility_policy"' in x]
    assert [(x["policy_from"], x["policy_to"]) for x in recs] == [
        ("strict", "balanced"), ("balanced", "extended"), ("extended", "strict")]
    for x in recs:
        assert set(x) == {"ts", "event", "client_id", "status", "policy_from", "policy_to", "reason"}
        assert x["reason"] in (None, "relaxed_verification_cleared")
    assert "-----BEGIN" not in buf.getvalue() and "signature" not in buf.getvalue()


def test_policy_env_default_and_persistence(tmp_path):
    hub = Hub(tmp_path, verified=False, visibility_policy="balanced")
    _, dev = hub.pair("device")
    assert hub.client.get("/api/v1/visibility", headers=dev).json()["window_s"] == 86400
    assert hub.client.put("/api/v1/visibility/policy", headers=dev, json={"policy": "strict"}).status_code == 200
    hub.client.close()
    hub.db.close()
    # Once set, the stored policy wins over the environment default.
    hub2 = Hub(tmp_path, verified=False, visibility_policy="extended")
    assert hub2.client.get("/api/v1/visibility", headers=dev).json()["policy"] == "strict"
    hub2.client.close()
    hub2.db.close()
    # An unknown env value fails closed to strict.
    hub3 = Hub(tmp_path / "other", verified=False, visibility_policy="bogus")
    _, dev3 = hub3.pair("device")
    assert hub3.client.get("/api/v1/visibility", headers=dev3).json()["policy"] == "strict"
    hub3.client.close()
    hub3.db.close()
    assert Settings().visibility_policy == "strict" and Settings().private_gallery_enabled is False


def test_status_has_visibility_and_version(world):
    st = world.get("/api/v1/status").json()
    assert st["hub_version"] == "0.4.0"
    assert set(st["visibility"]) == {"policy", "window_s", "verified_at", "expired"}
    assert st["visibility"]["expired"] is False
    v = world.get("/api/v1/visibility").json()
    assert set(v) == {"policy", "window_s", "verified_at", "expired", "revoke_seq", "disclosure", "stepup_key_sha256"}


# ---------------------------------------------------------------------------------------------------------------
# revocation feed
# ---------------------------------------------------------------------------------------------------------------
def test_revoked_feed_paging_and_reset(world, monkeypatch):
    hub, conn, H, V = world.hub, world.conn, world.H, world.V
    feed = lambda q: world.get("/api/v1/assets/revoked" + q).json()  # noqa: E731
    r = feed("?since=0")
    assert r == {"ids": [], "next_seq": 1, "reset": True, "more": False}  # a client that never synced purges once
    assert feed("?since=1") == {"ids": [], "next_seq": 1, "reset": False, "more": False}
    sweep(hub, conn, H)                                                               # seq 2, 3, 4
    r = hub.client.post("/api/v1/connector/index", headers=conn,
                        json={"deleted_ids": [V[1], V[2], b32id("never-indexed")]})       # seq 5, 6
    assert r.status_code == 200
    assert world.get("/api/v1/visibility").json()["revoke_seq"] == 6
    got, since = [], 1
    pages = 0
    while True:
        r = feed(f"?since={since}&limit=2")
        assert r["reset"] is False
        got += r["ids"]
        since = r["next_seq"]
        pages += 1
        if not r["more"]:
            break
    assert pages == 3 and since == 6
    assert sorted(got[:3]) == sorted(H) and got[3:] == [V[1], V[2]]
    assert feed("?since=6") == {"ids": [], "next_seq": 6, "reset": False, "more": False}
    assert feed("?since=99")["reset"] is True                              # client ahead of the hub (data loss)
    assert world.get("/api/v1/assets/revoked?limit=0").status_code == 400
    assert world.get("/api/v1/assets/revoked?since=-1").status_code == 400
    # Retention: 90 days. After that the rows are pruned and older positions must reset.
    world.clock.t = max(T0, now_ts()) + 91 * 86400
    hub.app.state.visibility_housekeeping()
    assert world.n("SELECT COUNT(*) FROM revocations") == 0
    assert feed("?since=3")["reset"] is True and feed("?since=3")["next_seq"] == 6
    assert feed("?since=6")["reset"] is False
    # Admin reset after a DB restore: every device purges once; new revocations stay above the new floor.
    monkeypatch.setenv("CB_DATA_DIR", str(hub.settings.data_dir))
    assert cli.main(["reset-revocations"]) == 0
    assert feed("?since=6")["reset"] is True
    nxt = feed("?since=6")["next_seq"]
    assert nxt == 6 + visibility.FEED_RESET_OFFSET and feed(f"?since={nxt}")["reset"] is False
    delta(hub, world.conn, add=[b32id("after-reset")])
    assert feed(f"?since={nxt}")["ids"] == [b32id("after-reset")]


def test_revoked_feed_row_cap(tmp_path, monkeypatch):
    w = World(tmp_path, monkeypatch, revocation_max_rows=2)
    try:
        sweep(w.hub, w.conn, w.H)  # seq 2, 3, 4
        w.hub.app.state.visibility_housekeeping()
        assert w.n("SELECT COUNT(*) FROM revocations") == 2
        assert w.get("/api/v1/assets/revoked?since=1").json()["reset"] is True
        r = w.get("/api/v1/assets/revoked?since=2").json()
        assert r["reset"] is False and len(r["ids"]) == 2
    finally:
        w.close()


# ---------------------------------------------------------------------------------------------------------------
# schema migration v2 -> v3
# ---------------------------------------------------------------------------------------------------------------
V2_SCHEMA = """
CREATE TABLE clients (id TEXT PRIMARY KEY, role TEXT NOT NULL CHECK (role IN ('device','connector')),
    name TEXT NOT NULL, device_name TEXT, platform TEXT, app_version TEXT, token_hash TEXT NOT NULL UNIQUE,
    created_at TEXT NOT NULL, revoked_at TEXT, last_seen TEXT);
CREATE TABLE pair_codes (code_hash TEXT PRIMARY KEY, role TEXT NOT NULL, name TEXT NOT NULL, expires_at REAL NOT NULL,
    used_at TEXT);
CREATE TABLE assets (id TEXT PRIMARY KEY, created_at TEXT NOT NULL, media_type TEXT NOT NULL,
    subtypes TEXT NOT NULL DEFAULT '[]', subtype_mask INTEGER NOT NULL DEFAULT 0, width INTEGER, height INTEGER,
    duration_s REAL, favorite INTEGER NOT NULL DEFAULT 0, filename TEXT, uti TEXT, file_size INTEGER, exif TEXT,
    lat REAL, lon REAL, has_thumb INTEGER NOT NULL DEFAULT 0, thumb_etag TEXT, thumb_size INTEGER NOT NULL DEFAULT 0,
    original_cached INTEGER NOT NULL DEFAULT 0, updated_at TEXT NOT NULL) WITHOUT ROWID;
CREATE INDEX assets_order ON assets (created_at DESC, id DESC);
CREATE INDEX assets_missing_thumb ON assets (id) WHERE has_thumb = 0;
CREATE TABLE albums (id TEXT PRIMARY KEY, title TEXT, kind TEXT NOT NULL DEFAULT 'album', parent_id TEXT,
    cover_id TEXT);
CREATE TABLE album_members (album_id TEXT NOT NULL, asset_id TEXT NOT NULL, PRIMARY KEY (album_id, asset_id))
    WITHOUT ROWID;
CREATE INDEX album_members_asset ON album_members (asset_id);
CREATE TABLE cache_entries (kind TEXT NOT NULL CHECK (kind IN ('preview','original')), asset_id TEXT NOT NULL,
    size INTEGER NOT NULL, sha256 TEXT NOT NULL, content_type TEXT NOT NULL, filename TEXT, last_access REAL NOT NULL,
    PRIMARY KEY (kind, asset_id));
CREATE INDEX cache_lru ON cache_entries (kind, last_access);
CREATE TABLE jobs (id TEXT PRIMARY KEY, kind TEXT NOT NULL CHECK (kind IN ('fetch_preview','fetch_original',
    'import_upload')), asset_id TEXT, upload_id TEXT, state TEXT NOT NULL CHECK (state IN ('pending','running','done',
    'failed')), error TEXT, photos_asset_id TEXT, lease_expires_at REAL, created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL);
CREATE INDEX jobs_state ON jobs (state, created_at);
CREATE INDEX jobs_asset ON jobs (kind, asset_id, state);
CREATE TABLE uploads (id TEXT PRIMARY KEY, client_id TEXT NOT NULL, sha256 TEXT NOT NULL, size INTEGER NOT NULL,
    filename TEXT, mime TEXT, captured_at TEXT, media_type TEXT, device_media_id TEXT, state TEXT NOT NULL,
    received_bytes INTEGER NOT NULL DEFAULT 0, error TEXT, photos_asset_id TEXT, file_deleted INTEGER NOT NULL DEFAULT 0,
    created_at TEXT NOT NULL, updated_at TEXT NOT NULL, UNIQUE (client_id, sha256));
CREATE INDEX uploads_client_updated ON uploads (client_id, updated_at);
CREATE INDEX uploads_state_updated ON uploads (state, updated_at);
CREATE TABLE job_watchers (job_id TEXT NOT NULL, client_id TEXT NOT NULL, PRIMARY KEY (job_id, client_id))
    WITHOUT ROWID;
CREATE TABLE kv (key TEXT PRIMARY KEY, value TEXT);
"""
V3_TABLES = {"hidden_tombstones", "revocations", "visibility_sweeps", "visibility_sweep_ids", "hidden_albums",
             "purge_queue"}


def _make_v2(path, token):
    c = sqlite3.connect(str(path))
    c.executescript(V2_SCHEMA)
    c.execute("INSERT INTO clients(id,role,name,token_hash,created_at) VALUES('c1','device','d',?,?)",
              (hashlib.sha256(token.encode()).hexdigest(), RECENT))
    for i in range(2):
        c.execute("INSERT INTO assets(id,created_at,media_type,updated_at) VALUES(?,?,?,?)",
                  (b32id(f"v2-{i}"), RECENT, "image", RECENT))
    c.execute("INSERT INTO kv(key,value) VALUES('cursor_token','tok-v2')")
    c.execute("PRAGMA user_version=2")
    c.commit()
    c.close()


def _tables(path):
    c = sqlite3.connect(str(path))
    try:
        return ({r[0] for r in c.execute("SELECT name FROM sqlite_master WHERE type='table'")},
                c.execute("PRAGMA user_version").fetchone()[0])
    finally:
        c.close()


def test_migration_v2_to_v3_on_a_copy(tmp_path, monkeypatch):
    token = "synthetic-token-" + secrets.token_hex(8)
    original = tmp_path / "v2-original.db"
    _make_v2(original, token)
    data = tmp_path / "data"
    data.mkdir()
    shutil.copy(original, data / "hub.db")
    # The runbook's pre-upgrade backup (backup-db) must not migrate the database it copies.
    monkeypatch.setenv("CB_DATA_DIR", str(data))
    assert cli.main(["backup-db", "pre-0.2.0.db"]) == 0
    assert _tables(data / "backups" / "pre-0.2.0.db")[1] == 2
    assert _tables(data / "hub.db")[1] == 2

    buf = io.StringIO()
    handler = logging.StreamHandler(buf)
    logging.getLogger("cloudbridge.audit").addHandler(handler)
    try:
        hub = Hub(tmp_path, verified=False)
    finally:
        logging.getLogger("cloudbridge.audit").removeHandler(handler)
    assert hub.db.migrated == (2, SCHEMA_VERSION) == (2, 5)
    assert '"schema_migrated"' in buf.getvalue() and "v2->v5" in buf.getvalue()
    tables, version = _tables(data / "hub.db")
    assert version == 5 and V3_TABLES <= tables
    # Data preserved; the old token still authenticates.
    dev = {"Authorization": f"Bearer {token}"}
    assert hub.client.get("/api/v1/me", headers=dev).json()["client_id"] == "c1"
    assert hub.db.one("SELECT COUNT(*) FROM assets")[0] == 2
    assert hub.db.kv_get("cursor_token") == "tok-v2"
    # Fail closed: a migrated hub is unverified until its first final sweep.
    assert hub.client.get("/api/v1/assets", headers=dev).status_code == 423
    _, conn = hub.pair("connector")
    hub.heartbeat(conn)  # a final sweep needs a connector that reports Photos authorized and the library available
    sweep(hub, conn, [b32id("v2-0")])
    assert [x["id"] for x in hub.client.get("/api/v1/assets", headers=dev).json()["items"]] == [b32id("v2-1")]
    # Revocation feed: pre-existing devices purge their caches once.
    r = hub.client.get("/api/v1/assets/revoked?since=0", headers=dev).json()
    assert r["reset"] is True
    hub.client.close()
    hub.db.close()
    # The untouched original copy is still v2; re-opening the migrated DB is a no-op.
    tables, version = _tables(original)
    assert version == 2 and not (V3_TABLES & tables)
    hub2 = Hub(tmp_path, verified=False)
    assert hub2.db.migrated is None
    hub2.client.close()
    hub2.db.close()
    # Rollback compatibility: hub 0.1.x runs its v2 CREATE ... IF NOT EXISTS script on the v3 file and sets
    # user_version back to 2; that must succeed and keep the v3 tables.
    c = sqlite3.connect(str(data / "hub.db"))
    c.executescript(V2_SCHEMA.replace("CREATE TABLE ", "CREATE TABLE IF NOT EXISTS ")
                    .replace("CREATE INDEX ", "CREATE INDEX IF NOT EXISTS "))
    c.execute("PRAGMA user_version=2")
    c.commit()
    c.close()
    hub3 = Hub(tmp_path, verified=False)
    assert hub3.db.migrated == (2, 5) and hub3.app.state.visibility.count() == 1
    hub3.client.close()
    hub3.db.close()


# ---------------------------------------------------------------------------------------------------------------
# Private gallery kill switch (default off)
# ---------------------------------------------------------------------------------------------------------------
def test_private_routes_404_when_disabled(paired):
    hub, dev, conn = paired
    hub.heartbeat(conn)
    pid, jid = "qx7hiddenalbumqx7hiddenalb", secrets.token_hex(16)
    assert hub.app.state.private_gallery_enabled is False
    for headers in (dev, conn, {}):
        for path in ("/api/v1/private/assets", f"/api/v1/private/assets/{pid}/thumb",
                     f"/api/v1/private/assets/{pid}/preview"):
            r = hub.client.get(path, headers=headers)
            assert r.status_code == 404 and r.json()["error"]["code"] == "not_found"
        assert hub.client.put(f"/api/v1/connector/private/{jid}/content",
                              headers={**headers, "Content-Type": "image/jpeg"}, content=b"\xff\xd8\xff").status_code == 404
        assert hub.client.post(f"/api/v1/connector/private/{jid}/fail", headers=headers,
                               json={"error": "x"}).status_code == 404
    # Even a job placed straight into the relay is never handed out, nor counted.
    async def _submit():
        hub.app.state.private_relay.submit("private.thumb", pid)

    asyncio.run(_submit())
    assert len(hub.app.state.private_relay) == 1
    assert hub.client.get("/api/v1/connector/jobs?wait=0", headers=conn).json() == {"jobs": []}
    assert hub.heartbeat(conn)["jobs_pending"] == 0


# ---------------------------------------------------------------------------------------------------------------
# privacy: no trace of a purged hidden asset in the data dir (beyond the tombstone itself) or in any log
# ---------------------------------------------------------------------------------------------------------------
def test_purge_leaves_no_trace(tmp_path, monkeypatch, caplog, capfd):
    caplog.set_level(logging.DEBUG)
    audit_buf = io.StringIO()
    handler = logging.StreamHandler(audit_buf)
    lg = logging.getLogger("cloudbridge.audit")
    lg.addHandler(handler)
    try:
        w = World(tmp_path, monkeypatch)
        hub, conn, H = w.hub, w.conn, w.H
        sweep(hub, conn, H[:2])
        delta(hub, conn, add=[H[2]])
        # Error paths with ids in bodies and URLs are logged too.
        hub.client.post("/api/v1/connector/index", headers=conn, json={"assets": [mk(H[0])]})
        w.get(f"/api/v1/assets/{H[0]}")
        w.get(f"/api/v1/assets/{H[1]}/thumb")
        raw_sweep(hub, conn, {"sweep_id": "a" * 32, "seq": 0, "hidden_ids": [H[0].upper()], "final": True})
        hub.app.state.visibility_housekeeping()
    finally:
        lg.removeHandler(handler)
    ids = [h.encode() for h in H] + [h.upper().encode() for h in H]
    marks = [FILENAME_MARK.encode(), MAKE_MARK.encode(), THUMB_MARK, PREVIEW_MARK, ORIGINAL_MARK]

    # 1. Rows: the ids survive only as tombstones and revocations.
    holders = set()
    for (table,) in hub.db.all("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%'"):
        cols = [r[1] for r in hub.db.all(f"PRAGMA table_info({table})")]
        for col in cols:
            q = ",".join("?" * len(H))
            if hub.db.one(f"SELECT COUNT(*) FROM {table} WHERE CAST({col} AS TEXT) IN ({q})", H)[0]:
                holders.add(f"{table}.{col}")
    assert holders == {"hidden_tombstones.id", "revocations.asset_id"}

    # 2. Files: no file named after a hidden id; no id or payload in any file outside the database; no payload,
    # filename or EXIF value in the database file, WAL or SHM (secure_delete + WAL checkpoint after a purge).
    files = [p for p in hub.settings.data_dir.rglob("*") if p.is_file()]
    assert any(p.name == "hub.db" for p in files)
    for p in files:
        for h in H:
            assert h not in p.name
        blob = p.read_bytes()
        for m in marks:
            assert m not in blob, f"purged payload found in {p.name}"
        if not p.name.startswith("hub.db"):
            for i in ids:
                assert i not in blob, f"hidden id found in {p.name}"
    # Visible assets kept their files (the scan above is not vacuous).
    assert sum(VISIBLE_THUMB_MARK in p.read_bytes() for p in files if p.suffix == ".jpg") == len(w.V)

    # 3. Logs: audit lines, every hub logger, process stdout/stderr. (httpx/httpcore are the *test client* logging
    # its own request URLs; the hub never uses httpx.)
    out, errout = capfd.readouterr()
    hub_records = [r for r in caplog.records if not r.name.startswith(("httpx", "httpcore"))]
    log_text = audit_buf.getvalue() + "\n".join(f"{r.name} {r.getMessage()} {r.exc_text or ''}"
                                                for r in hub_records) + out + errout
    assert '"visibility_sweep"' in audit_buf.getvalue() and '"index_hidden_dropped"' in audit_buf.getvalue()
    for needle in [i.decode() for i in ids] + [m.decode() for m in marks]:
        assert needle not in log_text
    w.close()


# ===============================================================================================================
# Independent review fixes (H1, H2, M1-M8, LOW)
# ===============================================================================================================
def _audit_capture():
    buf = io.StringIO()
    h = logging.StreamHandler(buf)
    logging.getLogger("cloudbridge.audit").addHandler(h)
    return buf, h


def _audit_release(h):
    logging.getLogger("cloudbridge.audit").removeHandler(h)


# ---- H1: step-up for relaxation, relaxation clears verification, reset-policy -----------------------------------
def test_h1_pairing_stepup_key_validation(tmp_path):
    from cryptography.hazmat.primitives.asymmetric import ec, rsa
    from cryptography.hazmat.primitives.serialization import Encoding, PublicFormat

    def spki(k):
        return base64.b64encode(k.public_key().public_bytes(Encoding.DER, PublicFormat.SubjectPublicKeyInfo)).decode()

    hub = Hub(tmp_path)
    code = hub.code("device")
    body = {"code": code, "client_name": "t", "platform": "android", "app_version": "1"}
    bad_keys = ["not base64!!", base64.b64encode(b"garbage").decode(),
                spki(ec.generate_private_key(ec.SECP384R1())),
                spki(rsa.generate_private_key(public_exponent=65537, key_size=2048))]
    for bad in bad_keys:
        r = hub.client.post("/api/v1/pair", json={**body, "stepup_public_key": bad})
        assert r.status_code == 400 and r.json()["error"]["code"] == "invalid"
    _, good = stepup_keypair()
    r = hub.client.post("/api/v1/pair", json={**body, "stepup_public_key": good})  # same code: never burned above
    assert r.status_code == 201
    row = hub.db.one("SELECT stepup_public_key, paired_revoke_seq FROM clients WHERE id=?", (r.json()["client_id"],))
    assert base64.b64decode(row["stepup_public_key"]) == base64.b64decode(good) and row["paired_revoke_seq"] == 1
    # A connector's key is never stored; and no route can set or change a key after pairing.
    r = hub.client.post("/api/v1/pair", json={"code": hub.code("connector"), "platform": "macos",
                                              "stepup_public_key": good})
    assert hub.db.one("SELECT stepup_public_key FROM clients WHERE id=?",
                      (r.json()["client_id"],))["stepup_public_key"] is None
    assert [getattr(x, "path", "") for x in hub.app.routes if "stepup" in getattr(x, "path", "")] == []
    hub.client.close()
    hub.db.close()


def test_h1_relaxation_requires_valid_stepup(world, tmp_path):
    hub, dev = world.hub, world.dev
    vis = hub.app.state.visibility
    put = lambda h, body: hub.client.put("/api/v1/visibility/policy", headers=h, json=body)  # noqa: E731
    # A device paired without a key can never relax (but can tighten).
    nonce = hub.client.post("/api/v1/visibility/challenge", headers=dev).json()["nonce"]
    r = put(dev, {"policy": "balanced", "nonce": nonce, "signature": "AAAA"})
    assert r.status_code == 403 and r.json()["error"]["code"] == "stepup_required"
    assert put(dev, {"policy": "strict"}).status_code == 200
    sdev, key = pair_stepup(hub)
    sdev2, key2 = pair_stepup(hub)
    ch = hub.client.post("/api/v1/visibility/challenge", headers=sdev)
    assert ch.status_code == 200 and len(ch.json()["nonce"]) == 43 and ch.json()["expires_at"].endswith("Z")
    assert put(sdev, {"policy": "balanced"}).json()["error"]["code"] == "stepup_required"  # no nonce/signature
    n1 = ch.json()["nonce"]
    r = put(sdev, {"policy": "balanced", "nonce": n1, "signature": sign_relax(key, "extended", n1)})
    assert r.status_code == 403 and r.json()["error"]["code"] == "stepup_failed"         # signed another policy
    r = put(sdev, {"policy": "balanced", "nonce": n1, "signature": sign_relax(key, "balanced", n1)})
    assert r.status_code == 403 and r.json()["error"]["code"] == "stepup_failed"         # nonce is single use
    n2 = hub.client.post("/api/v1/visibility/challenge", headers=sdev2).json()["nonce"]
    r = put(sdev, {"policy": "balanced", "nonce": n2, "signature": sign_relax(key, "balanced", n2)})
    assert r.status_code == 403                                                           # bound to its client
    n3 = hub.client.post("/api/v1/visibility/challenge", headers=sdev).json()["nonce"]
    r = put(sdev, {"policy": "balanced", "nonce": n3, "signature": sign_relax(key2, "balanced", n3)})
    assert r.status_code == 403                                                           # another client's key
    n4 = hub.client.post("/api/v1/visibility/challenge", headers=sdev).json()["nonce"]
    world.clock.t += 121
    r = put(sdev, {"policy": "balanced", "nonce": n4, "signature": sign_relax(key, "balanced", n4)})
    assert r.status_code == 403                                                           # expired after 120 s
    n5 = hub.client.post("/api/v1/visibility/challenge", headers=sdev).json()["nonce"]
    assert put(sdev, {"policy": "balanced", "nonce": n5, "signature": "!!!"}).status_code == 403
    assert vis.policy() == "strict"
    # extended without consent: 422 before the nonce is consumed, so the same nonce then works with consent.
    n6 = hub.client.post("/api/v1/visibility/challenge", headers=sdev).json()["nonce"]
    sig = sign_relax(key, "extended", n6)
    r = put(sdev, {"policy": "extended", "nonce": n6, "signature": sig})
    assert r.status_code == 422 and r.json()["error"]["code"] == "consent_required"
    r = put(sdev, {"policy": "extended", "nonce": n6, "signature": sig, "extended_consent": True})
    assert r.status_code == 200 and vis.policy() == "extended"
    assert put(dev, {"policy": "balanced"}).status_code == 200                           # tightening: any device


def test_h1_relaxation_clears_verification_tightening_keeps(world):
    hub, conn = world.hub, world.conn
    vis = hub.app.state.visibility
    sdev, key = pair_stepup(hub)
    assert world.get("/api/v1/assets").status_code == 200
    assert relax(hub, sdev, key, "balanced").status_code == 200
    assert vis.verified_at() is None and world.get("/api/v1/assets").status_code == 423
    assert hub.heartbeat(conn)["sweep_required"] is True
    sweep(hub, conn, [])
    v = vis.verified_at()
    assert world.get("/api/v1/assets").status_code == 200
    r = hub.client.put("/api/v1/visibility/policy", headers=world.dev, json={"policy": "strict"})
    assert r.status_code == 200 and vis.verified_at() == v and world.get("/api/v1/assets").status_code == 200


def test_h1_reset_policy_and_post_restore_cli(world, monkeypatch):
    hub = world.hub
    vis = hub.app.state.visibility
    sdev, key = pair_stepup(hub)
    assert relax(hub, sdev, key, "balanced").status_code == 200
    monkeypatch.setenv("CB_DATA_DIR", str(hub.settings.data_dir))
    monkeypatch.setenv("CB_VISIBILITY_POLICY", "strict")
    buf, h = _audit_capture()
    try:
        assert cli.main(["reset-policy"]) == 0
    finally:
        _audit_release(h)
    assert vis.policy() == "strict" and hub.db.kv_get("visibility_policy") is None
    rec = [json.loads(x) for x in buf.getvalue().splitlines() if "visibility_policy_reset" in x][0]
    assert (rec["policy_from"], rec["policy_to"]) == ("balanced", "strict")
    assert relax(hub, sdev, key, "balanced").status_code == 200
    seq = vis.revoke_seq()
    assert cli.main(["post-restore"]) == 0
    assert vis.policy() == "strict"
    assert world.get(f"/api/v1/assets/revoked?since={seq}").json()["reset"] is True


# ---- H2: triggers stop any code (an older hub) from re-adding tombstoned ids --------------------------------------
def test_h2_triggers_block_raw_writes_like_hub_01x(world):
    hub, H, V = world.hub, world.H, world.V
    sweep(hub, world.conn, [H[0]])
    c = sqlite3.connect(str(hub.settings.db_path))  # a separate connection, writing as hub 0.1.x would
    try:
        c.execute("INSERT INTO assets(id,created_at,media_type,subtypes,subtype_mask,favorite,updated_at) "
                  "VALUES(?,?,?,?,?,?,?) ON CONFLICT(id) DO UPDATE SET favorite=excluded.favorite",
                  (H[0], RECENT, "image", "[]", 0, 1, RECENT))
        c.execute("INSERT OR IGNORE INTO album_members(album_id,asset_id) VALUES('alb1',?)", (H[0],))
        c.execute("UPDATE album_members SET asset_id=? WHERE asset_id=?", (H[0], V[0]))
        for jid, aid in (("j" * 32, H[0]), ("k" * 32, V[1])):
            c.execute("INSERT INTO jobs(id,kind,asset_id,state,created_at,updated_at) VALUES(?,?,?,?,?,?)",
                      (jid, "fetch_preview", aid, "pending", RECENT, RECENT))
        c.execute("INSERT INTO cache_entries(kind,asset_id,size,sha256,content_type,last_access) "
                  "VALUES('preview',?,1,?,?,0)", (H[0], "0" * 64, "image/jpeg"))
        c.execute("UPDATE assets SET id=? WHERE id=?", (H[0], V[2]))
        c.execute("UPDATE albums SET cover_id=? WHERE id='alb1'", (H[0],))
        c.execute("INSERT INTO albums(id,title,kind,cover_id) VALUES('alb9','x','album',?)", (H[0],))
        c.commit()
    finally:
        c.close()
    for table, col in (("assets", "id"), ("album_members", "asset_id"), ("jobs", "asset_id"),
                       ("cache_entries", "asset_id")):
        assert world.n(f"SELECT COUNT(*) FROM {table} WHERE {col}=?", (H[0],)) == 0, table
    assert world.n("SELECT COUNT(*) FROM jobs WHERE asset_id=?", (V[1],)) == 1   # ordinary writes still work
    assert world.n("SELECT COUNT(*) FROM assets WHERE id=?", (V[2],)) == 1       # the rename was refused
    assert world.n("SELECT COUNT(*) FROM album_members WHERE asset_id=?", (V[0],)) == 1
    assert {r["cover_id"] for r in hub.db.all("SELECT cover_id FROM albums WHERE id IN ('alb1','alb9')")} == {None}
    names = {r["name"] for r in hub.db.all("SELECT name FROM sqlite_master WHERE type='trigger'")}
    assert {"tomb_block_assets_ins", "tomb_block_assets_upd", "tomb_block_members_ins", "tomb_block_members_upd",
            "tomb_block_jobs_ins", "tomb_block_jobs_upd", "tomb_block_cache_ins"} <= names


# ---- M1: generation bounds, reset CLI, verified_at = min(receipt, generation) ------------------------------------
def test_m1_generation_bounds_reset_cli_and_verified_at(world, monkeypatch):
    hub, conn = world.hub, world.conn
    vis = hub.app.state.visibility
    now_ms = int(world.clock.t * 1000)
    for g in (now_ms + 61_000,):
        r = raw_sweep(hub, conn, {"sweep_id": secrets.token_hex(16), "seq": 0, "hidden_ids": [], "final": True,
                                  "generation": g})
        assert r.status_code == 422 and r.json()["error"]["code"] == "generation_in_future"
        r = raw_delta(hub, conn, {"hidden_add": [world.H[0]], "generation": g})
        assert r.status_code == 422 and r.json()["error"]["code"] == "generation_in_future"
    assert not vis.is_tombstoned(world.H[0])
    sweep(hub, conn, [], generation=now_ms + 59_000)
    r = raw_sweep(hub, conn, {"sweep_id": secrets.token_hex(16), "seq": 0, "hidden_ids": [], "final": True,
                              "generation": now_ms + 1})
    assert r.status_code == 409 and r.json()["error"]["code"] == "stale_sweep"
    monkeypatch.setenv("CB_DATA_DIR", str(hub.settings.data_dir))
    assert cli.main(["reset-sweep-generation"]) == 0 and vis.sweep_generation() is None
    # Accepted after the reset; verified_at is the older of first-chunk receipt and the generation stamp.
    sweep(hub, conn, [], generation=int((world.clock.t - 100) * 1000))
    assert abs(vis.verified_at() - (world.clock.t - 100)) < 0.01


# ---- M2: connector readiness and the shrink guard -----------------------------------------------------------------
def _hb(hub, conn, photos=True, library=True):
    r = hub.client.post("/api/v1/connector/heartbeat", headers=conn,
                        json={"version": "t", "photos_authorized": photos, "library_available": library})
    assert r.status_code == 200


def test_m2_final_sweep_requires_ready_connector(world):
    hub, conn = world.hub, world.conn
    vis = hub.app.state.visibility
    before = vis.verified_at()
    sid, g = secrets.token_hex(16), next_gen()
    body = {"sweep_id": sid, "hidden_ids": [], "generation": g}
    for photos, library in ((False, True), (True, False)):
        _hb(hub, conn, photos, library)
        assert raw_sweep(hub, conn, {**body, "seq": 0, "final": False}).status_code in (200,)
        r = raw_sweep(hub, conn, {**body, "seq": 1, "final": True})
        assert r.status_code == 409 and r.json()["error"]["code"] == "connector_not_ready"
        assert vis.verified_at() == before
    _hb(hub, conn)
    r = raw_sweep(hub, conn, {**body, "seq": 1, "final": True})  # the same sweep completes once ready
    assert r.status_code == 200 and r.json()["complete"] is True


def test_m2_shrink_guard(world):
    hub, conn = world.hub, world.conn
    vis = hub.app.state.visibility
    many = [b32id(f"shrink-{TAG}-{i}") for i in range(150)]
    delta(hub, conn, add=many)
    before = vis.verified_at()
    world.clock.t += 1
    r = raw_sweep(hub, conn, {"sweep_id": secrets.token_hex(16), "seq": 0, "hidden_ids": [], "final": True})
    assert r.status_code == 409 and r.json()["error"]["code"] == "sweep_shrink_refused"
    assert vis.count() == 150 and vis.verified_at() == before
    buf, h = _audit_capture()
    try:
        res = sweep(hub, conn, [], allow_shrink=True)
    finally:
        _audit_release(h)
    assert res["removed"] == 150 and vis.count() == 0
    assert '"reason":"allow_shrink"' in buf.getvalue()
    # The 20% rule on a small set: 10 tombstones, un-hiding 3 is refused, un-hiding 2 is accepted. (A day later, so
    # the 150 above have left the cumulative 24 h window.)
    world.clock.t += visibility.UNTOMBSTONE_WINDOW_S + 1
    _hb(hub, conn)
    ten = many[:10]
    delta(hub, conn, add=ten)
    world.clock.t += 1
    r = raw_sweep(hub, conn, {"sweep_id": secrets.token_hex(16), "seq": 0, "hidden_ids": ten[:7], "final": True})
    assert r.status_code == 409 and vis.count() == 10
    res = sweep(hub, conn, ten[:8])
    assert res["removed"] == 2 and vis.count() == 8


# ---- M3: media responses revalidate --------------------------------------------------------------------------------
def test_m3_media_cache_control_revalidates(world):
    hub, V, H = world.hub, world.V, world.H
    r = world.get(f"/api/v1/assets/{V[0]}/thumb")
    assert r.status_code == 200 and r.headers["cache-control"] == "private, no-cache" and r.headers["etag"]
    r2 = hub.client.get(f"/api/v1/assets/{V[0]}/thumb", headers={**world.dev, "If-None-Match": r.headers["etag"]})
    assert r2.status_code == 304
    r = world.get(f"/api/v1/assets/{H[0]}/preview")
    assert r.status_code == 200 and r.headers["cache-control"] == "private, no-cache" and r.headers["etag"]
    sweep(hub, world.conn, [V[0]])
    r3 = hub.client.get(f"/api/v1/assets/{V[0]}/thumb", headers={**world.dev, "If-None-Match": r.headers["etag"]})
    assert r3.status_code == 404  # revalidation sees the hide at once


# ---- M4: monotonic anchor, verified_at in the future is invalid -----------------------------------------------------
def test_m4_monotonic_anchor_and_future_verified_at(world, monkeypatch):
    hub, conn = world.hub, world.conn
    vis = hub.app.state.visibility
    sweep(hub, conn, [])
    t_v = vis.verified_at()
    mono = Clock(world.clock.t)
    monkeypatch.setattr(visibility, "_mono", mono)
    world.clock.t = t_v + 50      # the wall clock was set back: only 50 s seem to have passed ...
    mono.t = t_v + 901            # ... but 901 s really passed
    assert vis.expired() is True and world.get("/api/v1/assets").status_code == 423
    mono.t = t_v + 100
    assert vis.expired() is False
    world.clock.t = t_v - 1       # verified_at in the future: invalid
    assert vis.expired() is True and vis.sweep_required() is True


# ---- M5: robust purge, retries re-purge, checkpoint, backups -----------------------------------------------------
def test_m5_purge_continues_on_oserror_and_retry_repurges(world, monkeypatch):
    hub, conn, H = world.hub, world.conn, world.H
    st = hub.app.state.storage
    original = st.delete_asset_files

    def flaky(aid):
        if aid == H[0]:
            raise OSError("synthetic I/O error")
        return original(aid)

    monkeypatch.setattr(st, "delete_asset_files", flaky)
    sid, g = secrets.token_hex(16), next_gen()
    buf, h = _audit_capture()
    try:
        sweep(hub, conn, H, sweep_id=sid, generation=g)
    finally:
        _audit_release(h)
    assert '"purge_file_errors"' in buf.getvalue() and H[0] not in buf.getvalue()
    assert asset_files(hub, H[1]) == [] and asset_files(hub, H[2]) == []
    # The failure left H0's cache row (the scrub still removed its files); it stays queued for a retry.
    assert world.n("SELECT COUNT(*) FROM cache_entries WHERE asset_id=?", (H[0],)) == 1
    assert _queue_row(hub, H[0]) is not None
    monkeypatch.setattr(st, "delete_asset_files", original)
    world.clock.t += 6  # the queue item is due again
    r = raw_sweep(hub, conn, {"sweep_id": sid, "seq": 0, "hidden_ids": H, "final": True, "generation": g})
    assert r.status_code == 200 and r.json()["complete"] is True
    assert asset_files(hub, H[0]) == []  # the retried final chunk re-ran purge, scrub and the queue
    assert world.n("SELECT COUNT(*) FROM cache_entries WHERE asset_id=?", (H[0],)) == 0
    assert _queue_row(hub, H[0]) is None


def test_m5_checkpoint_retries_when_busy(tmp_path):
    from cloudbridge_hub.db import Database
    db = Database(tmp_path / "x.db")
    db.kv_set("a", "1")
    reader = sqlite3.connect(str(tmp_path / "x.db"), isolation_level=None)
    reader.execute("BEGIN")
    reader.execute("SELECT COUNT(*) FROM kv").fetchone()
    db.kv_set("b", "2")
    assert db.checkpoint(attempts=2) is False  # a reader holds an older snapshot: busy, retried, reported
    reader.execute("COMMIT")
    reader.close()
    assert db.checkpoint() is True
    db.close()


def test_m5_backup_has_no_deleted_rows_and_prune_backups(tmp_path, monkeypatch):
    from cloudbridge_hub.db import Database
    data = tmp_path / "data"
    (data / "backups").mkdir(parents=True)
    db = Database(data / "hub.db")
    db.conn.execute("PRAGMA secure_delete=OFF")  # as a database written before 0.2.0
    mark = f"DELETEDROW{TAG}" * 4
    db.run("INSERT INTO assets(id,created_at,media_type,filename,updated_at) VALUES(?,?,?,?,?)",
           (b32id("gone"), RECENT, "image", mark, RECENT))
    db.run("DELETE FROM assets")
    db.checkpoint()
    db.close()
    monkeypatch.setenv("CB_DATA_DIR", str(data))
    assert mark.encode() in (data / "hub.db").read_bytes()   # the old row lingers in a free page
    assert cli.main(["backup-db", "b1.db"]) == 0
    assert mark.encode() not in (data / "backups" / "b1.db").read_bytes()
    old, new = data / "backups" / "old.db", data / "backups" / "new.db"
    old.write_bytes(b"x")
    new.write_bytes(b"y")
    t = now_ts() - 10 * 86400
    os.utime(old, (t, t))
    assert cli.main(["prune-backups", "--older-than", "0"]) == 2
    assert cli.main(["prune-backups", "--older-than", "7"]) == 0
    assert not old.exists() and new.exists() and (data / "backups" / "b1.db").exists()


# ---- M6: asset id shape on /connector/index ------------------------------------------------------------------------
@pytest.mark.parametrize("field", ["asset", "deleted", "member", "cover"])
@pytest.mark.parametrize("bad", ["UPPERCASEUPPERCASEUPPERCAS", "a" * 25, "a" * 25 + "1", "a" * 27, "a" * 25 + "\n"])
def test_m6_index_requires_connector_id_shape(world, field, bad):
    body = {"asset": {"assets": [mk(bad)]}, "deleted": {"deleted_ids": [bad]},
            "member": {"album_members": {"alb1": [bad]}},
            "cover": {"albums": [{"id": "albx", "title": "x", "kind": "album", "cover_id": bad}]}}[field]
    r = world.hub.client.post("/api/v1/connector/index", headers=world.conn, json=body)
    assert r.status_code == 422 and bad.strip() not in r.text


# ---- M8: the revoked feed only reaches back to the device's pairing ------------------------------------------------
def test_m8_revoked_feed_scoped_to_pairing(world):
    hub, conn, H = world.hub, world.conn, world.H
    sweep(hub, conn, H)                                             # revoke_seq 2, 3, 4
    late, _ = pair_stepup(hub)                                      # pairs at revoke_seq 4
    feed = lambda h, q: hub.client.get("/api/v1/assets/revoked" + q, headers=h).json()  # noqa: E731
    assert feed(late, "?since=0") == {"ids": [], "next_seq": 4, "reset": True, "more": False}
    assert feed(late, "?since=1")["reset"] is True                  # older than its pairing: nothing to learn
    assert feed(late, "?since=4") == {"ids": [], "next_seq": 4, "reset": False, "more": False}
    new = b32id(f"after-pairing-{TAG}")
    delta(hub, conn, add=[new])
    assert feed(late, "?since=4")["ids"] == [new]
    assert sorted(feed(world.dev, "?since=1")["ids"]) == sorted(H + [new])  # the older device still purges all


# ---- LOW ---------------------------------------------------------------------------------------------------------
def test_low_albums_emptied_by_hide_are_hidden(world):
    hub, conn, H, V = world.hub, world.conn, world.H, world.V
    hub.client.post("/api/v1/connector/index", headers=conn, json={
        "albums": [{"id": "alb2", "title": "Trip", "kind": "album", "cover_id": H[1]}],
        "album_members": {"alb2": [H[1]]}})
    ids = lambda: {a["id"] for a in world.get("/api/v1/albums").json()["albums"]}  # noqa: E731
    assert "alb2" in ids()
    sweep(hub, conn, [H[1]])
    assert "alb2" not in ids() and "alb1" in ids()
    hub.client.post("/api/v1/connector/index", headers=conn, json={"album_members": {"alb2": [H[1]]}})
    assert "alb2" not in ids()                                      # only tombstoned members sent: still hidden
    hub.client.post("/api/v1/connector/index", headers=conn, json={"album_members": {"alb2": [V[1]]}})
    assert "alb2" in ids()                                          # a visible member: shown again


def test_low_upload_status_hides_tombstoned_asset(world):
    hub, dev, conn, H = world.hub, world.dev, world.conn, world.H
    uid = upload_all(hub, dev, b"synthetic-upload-" + secrets.token_bytes(32))
    hub.db.run("UPDATE uploads SET photos_asset_id=? WHERE id=?", (H[0], uid))
    assert hub.client.get(f"/api/v1/uploads/{uid}", headers=dev).json()["photos_asset_id"] == H[0]
    delta(hub, conn, add=[H[0]])
    assert hub.client.get(f"/api/v1/uploads/{uid}", headers=dev).json()["photos_asset_id"] is None
    ups = hub.client.get("/api/v1/uploads", headers=dev).json()["uploads"]
    assert [u["photos_asset_id"] for u in ups if u["upload_id"] == uid] == [None]


def test_low_retried_final_after_restart_reports_unverified(tmp_path, monkeypatch):
    w = World(tmp_path, monkeypatch)
    sid, g = secrets.token_hex(16), next_gen()
    sweep(w.hub, w.conn, [w.H[0]], sweep_id=sid, generation=g)
    w.close()
    hub2 = Hub(tmp_path, verified=False)
    try:
        r = raw_sweep(hub2, w.conn, {"sweep_id": sid, "seq": 0, "hidden_ids": [w.H[0]], "final": True,
                                     "generation": g})
        assert r.status_code == 200
        assert r.json()["complete"] is False and r.json()["verified"] is False and r.json()["expired"] is True
        assert hub2.client.get("/api/v1/assets", headers=w.dev).status_code == 423
    finally:
        hub2.client.close()
        hub2.db.close()


def test_low_prune_tombstones_absent_and_old(world):
    hub, conn = world.hub, world.conn
    vis = hub.app.state.visibility
    stuck = b32id(f"stuck-{TAG}")
    delta(hub, conn, add=[stuck], generation=int(world.clock.t * 1000) + 50_000)  # newer than the next sweeps
    for _ in range(visibility.TOMBSTONE_PRUNE_ABSENT_SWEEPS):
        res = sweep(hub, conn, [])
        assert res["stale"] == 1
    assert world.n("SELECT absent_sweeps FROM hidden_tombstones WHERE id=?", (stuck,)) == 10
    hub.app.state.visibility_housekeeping()
    assert vis.is_tombstoned(stuck)                                 # absent long enough, but not 30 days old
    world.clock.t += 31 * 86400
    hub.app.state.visibility_housekeeping()
    assert not vis.is_tombstoned(stuck)


def test_low_large_sweep_never_holds_the_lock_for_more_than_one_chunk(world, monkeypatch):
    """Each transaction covers one chunk (<= 5000 ids): a 12,000-id sweep is three short transactions, and the final
    one only applies its own chunk instead of the whole union."""
    vis = world.hub.app.state.visibility
    sizes = []
    original = vis._tombstone

    def spy(c, ids, at, generation):
        sizes.append(len(ids))
        return original(c, ids, at, generation)

    monkeypatch.setattr(vis, "_tombstone", spy)
    tx_count = {"n": 0}
    real_tx = world.hub.db.tx

    def counting_tx():
        tx_count["n"] += 1
        return real_tx()

    monkeypatch.setattr(world.hub.db, "tx", counting_tx)
    ids = [b32id(f"bulk-{TAG}-{i}") for i in range(12_000)]
    res = sweep(world.hub, world.conn, ids)
    assert res["tombstones"] == 12_000 and sizes == [5000, 5000, 2000]
    assert tx_count["n"] >= 3


@pytest.mark.parametrize("path", ["/api/v1/assets", "/api/v1/assets/summary/by-month", "/api/v1/albums",
                                  "/api/v1/assets/{v}", "/api/v1/assets/{v}/thumb", "/api/v1/assets/{v}/preview",
                                  "/api/v1/assets/{v}/original", "/api/v1/assets/revoked", "/api/v1/visibility"])
def test_low_head_is_not_a_side_door(world, path):
    p = path.format(v=world.V[0])
    assert world.hub.client.head(p, headers=world.dev).status_code == 405
    assert world.hub.client.head(p.replace(world.V[0], world.H[0]) if "{v}" in path else p).status_code in (401, 405)


# ===============================================================================================================
# 0.2.1: persistent purge queue (schema v4) and re-verification items N1-N8
# ===============================================================================================================
from pathlib import Path as _Path  # noqa: E402


def _unlink_fault(monkeypatch, needle: str):
    """Make every unlink of a file whose name contains `needle` fail with EACCES until fault['on'] is False."""
    fault = {"on": True}
    real = _Path.unlink

    def faulty(self, missing_ok=False):
        if fault["on"] and needle in self.name:
            raise PermissionError(13, "synthetic fault")
        return real(self, missing_ok=missing_ok)

    monkeypatch.setattr(_Path, "unlink", faulty)
    return fault


def _queue_row(hub, aid):
    return hub.db.one("SELECT * FROM purge_queue WHERE asset_id=?", (aid,))


def _ts(s: str) -> float:
    return datetime.fromisoformat(s.replace("Z", "+00:00")).timestamp()


def _assert_inaccessible(w, aid):
    """404 while verified; 423 once verification expires (long clock jumps in these tests). Never 200."""
    expired = w.hub.app.state.visibility.expired()
    ok = (423,) if expired else (404,)
    for p in (f"/api/v1/assets/{aid}", f"/api/v1/assets/{aid}/thumb", f"/api/v1/assets/{aid}/preview",
              f"/api/v1/assets/{aid}/original"):
        r = w.get(p)
        assert r.status_code in ok and aid not in r.text, p
    if not expired:
        assert aid not in {x["id"] for x in w.get("/api/v1/assets?limit=500").json()["items"]}
        assert aid not in {m["cover_id"] for m in w.get("/api/v1/assets/summary/by-month").json()["months"]}
        assert aid not in {a["cover_id"] for a in w.get("/api/v1/albums").json()["albums"]}
    assert aid not in w.hub.client.get("/api/v1/connector/thumbs/missing", headers=w.conn).json()["ids"]
    # Independent of expiry: the store itself refuses to serve it.
    assert w.hub.app.state.visibility.is_tombstoned(aid)
    assert w.n("SELECT COUNT(*) FROM assets WHERE id=?", (aid,)) == 0


def test_queue_persistent_fault_backoff_inaccessible_throughout_then_clears(world, monkeypatch):
    hub, H = world.hub, world.H
    process = hub.app.state.process_purge_queue
    fault = _unlink_fault(monkeypatch, H[0])
    buf, h = _audit_capture()
    try:
        t0 = world.clock.t
        sweep(hub, world.conn, [H[0]])                  # tombstone + enqueue in one tx; immediate attempt fails
        row = _queue_row(hub, H[0])
        assert row["attempts"] == 1 and row["last_error_category"] == "permission"
        assert abs(_ts(row["next_attempt_at"]) - (t0 + 5)) < 0.01        # backoff starts at 5 s
        assert asset_files(hub, H[0])                    # artifacts still on disk ...
        _assert_inaccessible(world, H[0])                # ... but unreachable on every route
        world.clock.t = t0 + 1
        process()
        assert _queue_row(hub, H[0])["attempts"] == 1    # not due yet
        delays = []
        for _ in range(4):
            world.clock.t = _ts(_queue_row(hub, H[0])["next_attempt_at"]) + 0.001
            process()
            r = _queue_row(hub, H[0])
            delays.append(round(_ts(r["next_attempt_at"]) - world.clock.t))
            _assert_inaccessible(world, H[0])
        assert delays == [10, 20, 40, 80]                # exponential
        hub.db.run("UPDATE purge_queue SET attempts=30 WHERE asset_id=?", (H[0],))
        world.clock.t = _ts(_queue_row(hub, H[0])["next_attempt_at"]) + 0.001
        process()
        assert round(_ts(_queue_row(hub, H[0])["next_attempt_at"]) - world.clock.t) == 600   # capped at 10 min
        st = world.get("/api/v1/status").json()["purge_queue"]
        assert st["depth"] == 1 and st["failing"] == 1 and set(st) == {"depth", "oldest_age_s", "failing"}
        world.clock.t = t0 + 3700                        # older than 1 h: audit alert
        process()
        assert '"purge_queue_stale"' in buf.getvalue()
        # Fault removed: the next due pass verifies every artifact is gone and drops the row.
        fault["on"] = False
        world.clock.t += 601
        process()
        assert _queue_row(hub, H[0]) is None and asset_files(hub, H[0]) == []
        assert world.n("SELECT COUNT(*) FROM cache_entries WHERE asset_id=?", (H[0],)) == 0
        _assert_inaccessible(world, H[0])
        assert world.get("/api/v1/status").json()["purge_queue"]["depth"] == 0
    finally:
        _audit_release(h)
    assert H[0] not in buf.getvalue() and '"purge_queue_retry"' in buf.getvalue()


def test_queue_rows_persist_across_restart_and_resume(tmp_path, monkeypatch):
    w = World(tmp_path, monkeypatch)
    H0 = w.H[0]
    fault = _unlink_fault(monkeypatch, H0)
    sweep(w.hub, w.conn, [H0])
    assert _queue_row(w.hub, H0) is not None
    w.close()
    hub2 = Hub(tmp_path, verified=False)               # restart mid-queue, fault still present
    try:
        row = _queue_row(hub2, H0)
        assert row is not None and row["attempts"] >= 2  # the start-up pass retried and failed again
        assert hub2.app.state.visibility.is_tombstoned(H0)
        fault["on"] = False
        w.clock.t += 601
        hub2.app.state.process_purge_queue()
        assert _queue_row(hub2, H0) is None and asset_files(hub2, H0) == []
        out = io.StringIO()
        monkeypatch.setenv("CB_DATA_DIR", str(hub2.settings.data_dir))
        import contextlib
        with contextlib.redirect_stdout(out):
            assert cli.main(["status"]) == 0
        assert "purge queue: depth 0" in out.getvalue() and "schema: v5" in out.getvalue()
    finally:
        hub2.client.close()
        hub2.db.close()


def test_queue_drops_rows_of_ids_unhidden_meanwhile(world, monkeypatch):
    hub, H = world.hub, world.H
    fault = _unlink_fault(monkeypatch, H[1])
    sweep(hub, world.conn, [H[1]])
    assert _queue_row(hub, H[1]) is not None
    fault["on"] = False
    delta(hub, world.conn, remove=[H[1]])               # un-hidden before the retry
    world.clock.t += 601
    hub.app.state.process_purge_queue()
    assert _queue_row(hub, H[1]) is None


def test_migration_v3_to_v4(tmp_path):
    from cloudbridge_hub.db import Database
    data = tmp_path / "data"
    data.mkdir()
    db = Database(data / "hub.db")
    db.conn.execute("DROP TABLE purge_queue")
    db.conn.execute("PRAGMA user_version=3")
    db.run("INSERT INTO hidden_tombstones(id,revoke_seq,created_at,generation) VALUES(?,?,?,?)",
           (b32id("v3"), 2, RECENT, 1))
    db.close()
    hub = Hub(tmp_path, verified=False)
    try:
        assert hub.db.migrated == (3, 5)
        tables, version = _tables(data / "hub.db")
        assert version == 5 and "purge_queue" in tables
        assert hub.app.state.visibility.count() == 1
    finally:
        hub.client.close()
        hub.db.close()


# ---- N2 ----------------------------------------------------------------------------------------------------------
def test_n2_delete_asset_files_attempts_everything_and_enoent_forgets_row(world, monkeypatch):
    st = world.hub.app.state.storage
    H0 = world.H[0]
    real = st.cache_delete

    def flaky(kind, aid):
        if kind == "preview":
            raise PermissionError(13, "synthetic")
        return real(kind, aid)

    monkeypatch.setattr(st, "cache_delete", flaky)
    with pytest.raises(PermissionError):
        st.delete_asset_files(H0)
    d = world.hub.settings.data_dir
    assert not (d / "thumbs" / H0[:2] / f"{H0}.jpg").exists()      # the thumbnail was still attempted
    assert (d / "cache" / "preview" / f"{H0}.bin").exists()
    monkeypatch.setattr(st, "cache_delete", real)
    (d / "cache" / "preview" / f"{H0}.bin").unlink()
    st.cache_delete("preview", H0)                                  # ENOENT: the row is forgotten anyway
    assert world.n("SELECT COUNT(*) FROM cache_entries WHERE kind='preview' AND asset_id=?", (H0,)) == 0


def test_n2_housekeeping_requeues_leftover_files(world):
    hub, H0 = world.hub, world.H[0]
    sweep(hub, world.conn, [H0])
    p = hub.app.state.storage.thumb_path(H0)
    p.parent.mkdir(parents=True, exist_ok=True)
    p.write_bytes(jpeg(THUMB_MARK))                                 # a leftover, e.g. a failed unlink long ago
    buf, h = _audit_capture()
    try:
        hub.app.state.visibility_housekeeping()
    finally:
        _audit_release(h)
    assert not p.exists() and _queue_row(hub, H0) is None
    assert '"tombstone_periodic_purge"' in buf.getvalue()


# ---- N3, N1, N4 ---------------------------------------------------------------------------------------------------
def test_n3_replayed_chunk_rescrubs_its_tombstoned_ids_only(world):
    hub, conn, H = world.hub, world.conn, world.H
    sid = secrets.token_hex(16)
    body = {"sweep_id": sid, "seq": 0, "hidden_ids": [H[0], H[1]], "final": False}
    assert raw_sweep(hub, conn, body).status_code == 200
    st = hub.app.state.storage
    leftover = st.thumb_path(H[0])
    leftover.parent.mkdir(parents=True, exist_ok=True)
    leftover.write_bytes(jpeg(THUMB_MARK))
    delta(hub, conn, remove=[H[1]])                                 # H1 un-hidden since
    hub.client.post("/api/v1/connector/index", headers=conn, json={"assets": [mk(H[1])]})
    assert hub.client.put(f"/api/v1/connector/assets/{H[1]}/thumb", headers={**conn, "Content-Type": "image/jpeg"},
                          content=jpeg(VISIBLE_THUMB_MARK)).status_code == 200
    r = raw_sweep(hub, conn, body)                                  # replay of seq 0
    assert r.status_code == 200 and r.json()["added"] == 0
    assert not leftover.exists()                                    # re-scrubbed
    assert st.thumb_path(H[1]).exists() and world.get(f"/api/v1/assets/{H[1]}/thumb").status_code == 200


def test_n1_policy_change_and_verification_clear_in_one_transaction(world, monkeypatch):
    vis, db = world.hub.app.state.visibility, world.hub.db
    real = db.tx
    count = {"n": 0}

    def counting():
        count["n"] += 1
        return real()

    monkeypatch.setattr(db, "tx", counting)
    old, new, relaxed = vis.set_policy("balanced", False)
    assert relaxed and count["n"] == 1 and vis.verified_at() is None and vis.policy() == "balanced"
    count["n"] = 0
    vis.reset_policy()
    assert count["n"] == 1 and vis.policy() == "strict"


def test_n4_final_sweep_requires_recent_heartbeat(world):
    hub, conn = world.hub, world.conn
    hub.db.kv_set("connector_last_heartbeat", now_ts() - 120)       # flags still say "ready", but it is offline
    r = raw_sweep(hub, conn, {"sweep_id": secrets.token_hex(16), "seq": 0, "hidden_ids": [], "final": True})
    assert r.status_code == 409 and r.json()["error"]["code"] == "connector_not_ready"
    hub.heartbeat(conn)
    sweep(hub, conn, [])


# ---- N5 ----------------------------------------------------------------------------------------------------------
def test_n5_shrink_guard_uses_pre_sweep_count(world):
    hub, conn = world.hub, world.conn
    t = [b32id(f"pre-{TAG}-{i}") for i in range(10)]
    delta(hub, conn, add=t)
    world.clock.t += 1
    sid = secrets.token_hex(16)
    new = [b32id(f"new-{TAG}-{i}") for i in range(20)]
    assert raw_sweep(hub, conn, {"sweep_id": sid, "seq": 0, "hidden_ids": t[3:] + new, "final": False}
                     ).status_code == 200                           # count is now 30 ...
    buf, h = _audit_capture()
    try:
        r = raw_sweep(hub, conn, {"sweep_id": sid, "seq": 1, "hidden_ids": [], "final": True})
    finally:
        _audit_release(h)
    # ... but 3 un-hides are measured against the 10 before the sweep: refused (single guard).
    assert r.status_code == 409 and r.json()["error"]["code"] == "sweep_shrink_refused"
    assert '"kind":"single"' in buf.getvalue()
    assert all(hub.app.state.visibility.is_tombstoned(x) for x in t)


def test_n5_cumulative_24h_shrink_guard(world):
    hub, conn = world.hub, world.conn
    vis = hub.app.state.visibility
    t = [b32id(f"cum-{TAG}-{i}") for i in range(100)]
    delta(hub, conn, add=t)
    world.clock.t += 1
    assert sweep(hub, conn, t[15:])["removed"] == 15                 # 15 <= 20: fine
    world.clock.t += 60
    buf, h = _audit_capture()
    try:
        r = raw_sweep(hub, conn, {"sweep_id": secrets.token_hex(16), "seq": 0, "hidden_ids": t[30:], "final": True})
        assert r.status_code == 409 and r.json()["error"]["code"] == "sweep_shrink_refused"   # 15+15 > 20 in 24 h
        assert vis.count() == 85
        res = sweep(hub, conn, t[30:], allow_shrink=True)
    finally:
        _audit_release(h)
    assert res["removed"] == 15 and vis.count() == 70
    assert '"kind":"cumulative"' in buf.getvalue() and '"reason":"allow_shrink"' in buf.getvalue()
    world.clock.t += visibility.UNTOMBSTONE_WINDOW_S + 1             # the window has passed
    assert sweep(hub, conn, t[40:])["removed"] == 10                 # 10 <= 20% of 70


# ---- N6, N7 ------------------------------------------------------------------------------------------------------
def test_n6_challenge_cap_does_not_evict_young_nonces(world):
    hub = world.hub
    sdev, key = pair_stepup(hub)
    t0 = world.clock.t
    nonces = []
    for i in range(4):
        world.clock.t = t0 + i * 0.1  # distinct issue times, so "oldest" is well defined
        nonces.append(hub.client.post("/api/v1/visibility/challenge", headers=sdev).json()["nonce"])
    world.clock.t = t0 + 5
    r = hub.client.post("/api/v1/visibility/challenge", headers=sdev)
    assert r.status_code == 429 and int(r.headers["retry-after"]) >= 1
    world.clock.t = t0 + 11
    assert hub.client.post("/api/v1/visibility/challenge", headers=sdev).status_code == 200   # evicts the oldest
    r = hub.client.put("/api/v1/visibility/policy", headers=sdev, json={
        "policy": "balanced", "nonce": nonces[0], "signature": sign_relax(key, "balanced", nonces[0])})
    assert r.status_code == 403                                      # the evicted nonce is gone
    r = hub.client.put("/api/v1/visibility/policy", headers=sdev, json={
        "policy": "balanced", "nonce": nonces[1], "signature": sign_relax(key, "balanced", nonces[1])})
    assert r.status_code == 200


def test_n7_backup_uses_temp_name_and_prune_removes_stale_partials(world, monkeypatch):
    data = world.hub.settings.data_dir
    monkeypatch.setenv("CB_DATA_DIR", str(data))

    def boom(*a, **k):
        raise OSError("synthetic rename failure")

    monkeypatch.setattr(cli.os, "replace", boom)
    with pytest.raises(OSError):
        cli.main(["backup-db", "failing.db"])
    monkeypatch.undo()
    monkeypatch.setenv("CB_DATA_DIR", str(data))
    assert list((data / "backups").glob("failing.db*")) == []        # no half-written file left behind
    assert cli.main(["backup-db", "good.db"]) == 0 and not (data / "backups" / "good.db.partial").exists()
    old, fresh = data / "backups" / "x.db.partial", data / "backups" / "y.db.partial"
    old.write_bytes(b"x")
    fresh.write_bytes(b"y")
    t = now_ts() - 2 * 86400
    os.utime(old, (t, t))
    assert cli.main(["prune-backups", "--older-than", "30"]) == 0
    assert not old.exists() and fresh.exists() and (data / "backups" / "good.db").exists()


# ---- photos_asset_id references at rest -------------------------------------------------------------------------
def test_photos_asset_id_refs_nulled_at_rest(world):
    hub, dev, conn, H = world.hub, world.dev, world.conn, world.H
    u1 = upload_all(hub, dev, b"synthetic-a-" + secrets.token_bytes(32))
    assert hub.client.post(f"/api/v1/uploads/{u1}/complete", headers=dev).json()["state"] == "import_queued"
    hub.db.run("UPDATE uploads SET photos_asset_id=? WHERE id=?", (H[0], u1))
    hub.db.run("UPDATE jobs SET photos_asset_id=? WHERE upload_id=?", (H[0], u1))
    delta(hub, conn, add=[H[0]])
    assert world.n("SELECT COUNT(*) FROM uploads WHERE photos_asset_id=?", (H[0],)) == 0
    assert world.n("SELECT COUNT(*) FROM jobs WHERE photos_asset_id=?", (H[0],)) == 0
    # An import completed with an already-hidden asset id stores no pointer either.
    delta(hub, conn, add=[H[1]])
    u2 = upload_all(hub, dev, b"synthetic-b-" + secrets.token_bytes(32))
    hub.client.post(f"/api/v1/uploads/{u2}/complete", headers=dev)
    job = [j for j in hub.client.get("/api/v1/connector/jobs?wait=0", headers=conn).json()["jobs"]
           if j["kind"] == "import_upload" and j["upload_id"] == u2][0]
    r = hub.client.post(f"/api/v1/connector/jobs/{job['job_id']}/complete", headers=conn,
                        json={"ok": True, "photos_asset_id": H[1]})
    assert r.status_code == 200
    row = hub.db.one("SELECT state, photos_asset_id FROM uploads WHERE id=?", (u2,))
    assert row["state"] == "asset_confirmed" and row["photos_asset_id"] is None
