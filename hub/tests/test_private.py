# SPDX-FileCopyrightText: 2026 CloudBridge contributors
# SPDX-License-Identifier: AGPL-3.0-only

"""Private gallery v2 (docs/api-reference.md section 5a, docs/architecture.md): step-up sessions plus a memory-only live relay.

All data is synthetic. Device requests block until the connector answers, so each device call runs in its own thread
while the test plays the connector on the main thread. tests/test_visibility.py covers the disabled default."""

from __future__ import annotations

import asyncio
import base64
import io
import json
import logging
import re
import secrets
import threading
import time

import pytest

from cloudbridge_hub.config import Settings
from cloudbridge_hub.db import now_ts
from cloudbridge_hub.private_relay import Outcome, PrivateRelay, RelayConflict, RelayGone
from cloudbridge_hub.private_sessions import (PrivateChallenges, PrivateSessions, SessionInvalid,
                                              TooManyChallenges)
from cloudbridge_hub.security import audit
from conftest import JPEG, asset_id, synth_assets
from conftest import Hub as _BaseHub
from test_visibility import Clock, b32id, mk, pair_stepup, relax, sign_relax, stepup_keypair, sweep  # noqa: F401

PID = "qx7hiddenalbumqx7hiddenalb"          # 26 chars of [a-z2-7]
PID2 = "zz2privatezz3privatezz4pri"
MARK = b"PRIVATE-PAYLOAD-MARKER-" + secrets.token_hex(12).encode()
THUMB_BODY = b"\xff\xd8\xff\xe0" + MARK + b"-thumb" + b"\x00" * 64
PREVIEW_BODY = b"\xff\xd8\xff\xe0" + MARK + b"-preview" + bytes(range(256)) * 40
ORIGINAL = b"\x00\x00\x00\x18ftypheic" + MARK + b"-original" + bytes(range(256)) * 400   # ~102 KiB
OFFSET = 48611
HEX32 = re.compile(r"[0-9a-f]{32}")
SESSION = "X-CB-Private-Session"


def list_body(items=None, total=None, **extra) -> bytes:
    items = items if items is not None else [{"id": PID, "created_at": "2019-03-04T05:06:07Z", "media_type": "image",
                                              "width": 3024, "height": 4032, "duration_s": None, "synthetic": True,
                                              "marker": MARK.decode()}]
    return json.dumps({"items": items, "total": len(items) if total is None else total, **extra}).encode()


class Hub(_BaseHub):
    """Private gallery switched on with the synthetic scope (the coordinator's validation setting)."""

    def __init__(self, tmp_path, seed=True, **over):
        over.setdefault("private_gallery_enabled", True)
        over.setdefault("private_scope_raw", "synthetic")
        super().__init__(tmp_path, **over)
        if seed:  # as if the connector had just listed PID and PID2 as synthetic (see test_synthetic_id_gate)
            self.app.state.private_synthetic_ids.add([PID, PID2])


@pytest.fixture
def hub(tmp_path):  # overrides conftest's `hub` (and therefore `paired`) for this module
    h = Hub(tmp_path)
    yield h
    h.client.close()
    h.db.close()


# ---------------------------------------------------------------------------------------------------------------
# helpers
# ---------------------------------------------------------------------------------------------------------------
def sign_private(key, client_id, nonce, domain="cloudbridge-private:v1"):
    from cryptography.hazmat.primitives import hashes
    from cryptography.hazmat.primitives.asymmetric import ec
    return base64.b64encode(key.sign(f"{domain}:{client_id}:{nonce}".encode(), ec.ECDSA(hashes.SHA256()))).decode()


def pair_private(hub, stepup: bool = True):
    """Pair a device as CloudBridge Beta does: a step-up key (section 5b) AND a separate Hidden album key (section 5a,
    biometric-only on the phone). Returns (headers, Hidden album private key); the step-up key is in
    ``hub.stepup_keys[headers["Authorization"]]``."""
    skey, sspki = stepup_keypair()
    pkey, pspki = stepup_keypair()
    body = {"code": hub.code("device"), "client_name": "t", "platform": "android", "app_version": "1",
            "private_gallery_public_key": pspki}
    if stepup:
        body["stepup_public_key"] = sspki
    r = hub.client.post("/api/v1/pair", json=body)
    assert r.status_code == 201, r.text
    dev = {"Authorization": f"Bearer {r.json()['token']}"}
    if not hasattr(hub, "stepup_keys"):
        hub.stepup_keys = {}
    hub.stepup_keys[dev["Authorization"]] = skey if stepup else None
    hub.private_spki = getattr(hub, "private_spki", []) + [pspki]
    return dev, pkey


def client_id(hub, dev) -> str:
    return hub.client.get("/api/v1/me", headers=dev).json()["client_id"]


def challenge(hub, dev) -> str:
    r = hub.client.post("/api/v1/private/challenge", headers=dev)
    assert r.status_code == 200, r.text
    return r.json()["nonce"]


def open_session_raw(hub, dev, key, cid=None, nonce=None, domain="cloudbridge-private:v1"):
    cid = cid or client_id(hub, dev)
    nonce = nonce or challenge(hub, dev)
    return hub.client.post("/api/v1/private/session", headers=dev,
                           json={"nonce": nonce, "signature": sign_private(key, cid, nonce, domain)})


def open_session(hub, dev, key) -> dict:
    r = open_session_raw(hub, dev, key)
    assert r.status_code == 201, r.text
    return {**dev, SESSION: r.json()["session"]}


class DeviceCall(threading.Thread):
    def __init__(self, hub, headers, path):
        super().__init__(daemon=True)
        self.hub, self.headers, self.path = hub, headers, path
        self.resp = None
        self.elapsed = None

    def run(self):
        t0 = time.monotonic()
        self.resp = self.hub.client.get(self.path, headers=self.headers)
        self.elapsed = time.monotonic() - t0

    def result(self, timeout=15):
        self.join(timeout)
        assert not self.is_alive(), "device request did not finish"
        return self.resp


def relay(hub) -> PrivateRelay:
    return hub.app.state.private_relay


def sessions(hub) -> PrivateSessions:
    return hub.app.state.private_sessions


def wait_registered(hub, n, timeout=5.0):
    end = time.monotonic() + timeout
    while time.monotonic() < end:
        if len(relay(hub)) >= n:
            return
        time.sleep(0.02)
    raise AssertionError(f"expected {n} private jobs, have {len(relay(hub))}")


def next_private_job(hub, conn, timeout=10.0) -> dict:
    end = time.monotonic() + timeout
    while time.monotonic() < end:
        jobs = hub.client.get("/api/v1/connector/jobs?wait=5", headers=conn).json()["jobs"]
        priv = [j for j in jobs if j["kind"].startswith("private.")]
        if priv:
            assert len(priv) == 1, priv
            return priv[0]
    raise AssertionError("no private job handed out")


def put_content(hub, conn, job_id, body, ctype, **headers):
    return hub.client.put(f"/api/v1/connector/private/{job_id}/content",
                          headers={**conn, "Content-Type": ctype, **headers}, content=body)


def start(hub, sess, path, n_before=0, headers=None) -> DeviceCall:
    call = DeviceCall(hub, {**sess, **(headers or {})}, path)
    call.start()
    wait_registered(hub, n_before + 1)
    return call


@pytest.fixture
def ready(hub):
    """A Beta hub with a connector online, a device paired with a step-up key, and an open private session."""
    dev, key = pair_private(hub)
    _, conn = hub.pair("connector")
    hub.heartbeat(conn)
    sess = open_session(hub, dev, key)
    return hub, dev, key, conn, sess


ALL_DEVICE_PATHS = ("/api/v1/private/assets", f"/api/v1/private/assets/{PID}/thumb",
                    f"/api/v1/private/assets/{PID}/preview", f"/api/v1/private/assets/{PID}/original")


# ---------------------------------------------------------------------------------------------------------------
# mounting and the scope gate
# ---------------------------------------------------------------------------------------------------------------
@pytest.mark.parametrize("enabled,scope", [(False, "synthetic"), (False, "all"), (True, "off"), (True, ""),
                                           (True, "ALLX"), (True, "everything"), (False, "off")])
def test_routes_absent_unless_enabled_and_scoped(tmp_path, enabled, scope):
    hub = Hub(tmp_path, private_gallery_enabled=enabled, private_scope_raw=scope)
    dev, key = pair_private(hub)
    _, conn = hub.pair("connector")
    hub.heartbeat(conn)
    assert hub.app.state.private_gallery_enabled is False
    assert hub.client.post("/api/v1/private/challenge", headers=dev).status_code == 404
    assert hub.client.post("/api/v1/private/session", headers=dev, json={"nonce": "a", "signature": "b"}).status_code == 404
    assert hub.client.delete("/api/v1/private/session", headers=dev).status_code == 404
    for path in ALL_DEVICE_PATHS:
        assert hub.client.get(path, headers=dev).status_code == 404
    jid = secrets.token_hex(16)
    assert put_content(hub, conn, jid, THUMB_BODY, "image/jpeg").status_code == 404
    assert hub.client.post(f"/api/v1/connector/private/{jid}/fail", headers=conn, json={"error": "x"}).status_code == 404
    feats = hub.client.get("/api/v1/status", headers=dev).json()["api_features"]
    assert "private_gallery_v2" not in feats and "private_gallery_v1" not in feats

    async def _submit():  # even a job placed straight into the relay is never handed out or counted
        relay(hub).submit("private.thumb", PID)

    asyncio.run(_submit())
    assert hub.client.get("/api/v1/connector/jobs?wait=0", headers=conn).json() == {"jobs": []}
    assert hub.heartbeat(conn)["jobs_pending"] == 0
    hub.client.close()
    hub.db.close()


def test_scope_parsing_and_defaults():
    s = Settings()
    assert s.private_gallery_enabled is False and s.private_scope == "off" and not s.private_mounted
    for raw, want in (("synthetic", "synthetic"), (" ALL ", "all"), ("Off", "off"), ("bogus", "off"), ("", "off")):
        s.private_scope_raw = raw
        assert s.private_scope == want
    s.private_session_idle_s, s.private_session_max_s = 10_000, 10_000
    assert (s.private_idle_s, s.private_max_session_s) == (300, 900)  # clamped to the contract maxima
    s.private_session_idle_s, s.private_session_max_s = 1, 1
    assert (s.private_idle_s, s.private_max_session_s) == (30, 60)
    s.private_chunk_bytes = 10 ** 12
    assert s.private_chunk == s.private_max_bytes


@pytest.mark.parametrize("scope", ["synthetic", "all"])
def test_feature_reported_and_scope_handed_to_connector(tmp_path, scope):
    hub = Hub(tmp_path, private_scope_raw=scope)
    dev, key = pair_private(hub)
    _, conn = hub.pair("connector")
    hub.heartbeat(conn)
    assert "private_gallery_v2" in hub.client.get("/api/v1/status", headers=dev).json()["api_features"]
    r = open_session_raw(hub, dev, key)
    assert r.status_code == 201 and r.json()["scope"] == scope
    sess = {**dev, SESSION: r.json()["session"]}
    call = start(hub, sess, f"/api/v1/private/assets/{PID}/thumb")
    job = next_private_job(hub, conn)
    assert job == {"job_id": job["job_id"], "kind": "private.thumb", "private_id": PID, "offset": None,
                   "limit": None, "range_start": None, "range_length": None, "scope": scope}
    assert put_content(hub, conn, job["job_id"], THUMB_BODY, "image/jpeg").status_code == 200
    assert call.result().content == THUMB_BODY
    hub.client.close()
    hub.db.close()


# ---------------------------------------------------------------------------------------------------------------
# challenge and session opening (step-up)
# ---------------------------------------------------------------------------------------------------------------
def _audit_lines(fn):
    buf = io.StringIO()
    handler = logging.StreamHandler(buf)
    lg = logging.getLogger("cloudbridge.audit")
    lg.addHandler(handler)
    try:
        fn()
    finally:
        lg.removeHandler(handler)
    return [json.loads(line) for line in buf.getvalue().splitlines()]


def test_challenge_requires_private_key(hub):
    """Without a Hidden album key from pairing, nothing opens: not a plain device, and not a device that has only the
    section 5b step-up key (whose Keystore policy also accepts the device PIN)."""
    _, plain = hub.pair("device")          # paired without any key
    stepup_only, skey = pair_stepup(hub)   # a pre-change Beta pairing: step-up key only
    _, conn = hub.pair("connector")
    hub.heartbeat(conn)

    def run():
        for headers in (plain, stepup_only):
            r = hub.client.post("/api/v1/private/challenge", headers=headers)
            assert r.status_code == 403 and r.json()["error"]["code"] == "private_key_required"
            r = hub.client.post("/api/v1/private/session", headers=headers, json={"nonce": "x" * 43, "signature": "AAAA"})
            assert r.status_code == 403 and r.json()["error"]["code"] == "private_key_required"
        # Even a correct step-up signature over the private message and a real private nonce is refused.
        cid = client_id(hub, stepup_only)
        nonce = hub.app.state.private_challenges.issue(cid)[0]
        r = hub.client.post("/api/v1/private/session", headers=stepup_only,
                            json={"nonce": nonce, "signature": sign_private(skey, cid, nonce)})
        assert r.status_code == 403 and r.json()["error"]["code"] == "private_key_required"

    lines = _audit_lines(run)
    denies = [rec for rec in lines if rec["event"] == "private_session_deny"]
    assert len(denies) == 5 and {rec["reason"] for rec in denies} == {"private_key_required"}
    assert len(sessions(hub)) == 0
    assert hub.client.post("/api/v1/private/challenge", headers=conn).status_code == 403
    assert hub.client.post("/api/v1/private/challenge").status_code == 401
    assert hub.client.post("/api/v1/private/session", headers=conn, json={"nonce": "a", "signature": "b"}).status_code == 403


def test_stepup_key_signature_refused_for_a_private_session(hub):
    """A device paired with both keys: the step-up key's signature over the exact private payload is refused (and burns
    the nonce); only the Hidden album key opens a session. The Hidden album key cannot relax the policy either."""
    dev, pkey = pair_private(hub)
    skey = hub.stepup_keys[dev["Authorization"]]
    _, conn = hub.pair("connector")
    hub.heartbeat(conn)
    cid = client_id(hub, dev)
    nonce = challenge(hub, dev)
    r = hub.client.post("/api/v1/private/session", headers=dev,
                        json={"nonce": nonce, "signature": sign_private(skey, cid, nonce)})
    assert r.status_code == 403 and r.json()["error"]["code"] == "stepup_failed"
    assert len(sessions(hub)) == 0
    assert open_session_raw(hub, dev, pkey).status_code == 201
    # Section 5b keeps using the step-up key only.
    assert relax(hub, dev, pkey, "balanced").status_code == 403
    assert relax(hub, dev, skey, "balanced").status_code == 200


# ---------------------------------------------------------------------------------------------------------------
# the Hidden album key: accepted only at pairing, never replaced, gone on revocation
# ---------------------------------------------------------------------------------------------------------------
def _pair_raw(hub, code, **keys):
    return hub.client.post("/api/v1/pair", json={"code": code, "client_name": "t", "platform": "android",
                                                 "app_version": "1", **keys})


def _key_rows(hub):
    return hub.db.all("SELECT client_id, public_key FROM private_keys ORDER BY client_id")


def test_private_key_validated_before_the_code_is_consumed(hub):
    code = hub.code("device")
    _, ok_spki = stepup_keypair()
    from cryptography.hazmat.primitives.asymmetric import ec
    from cryptography.hazmat.primitives.serialization import Encoding, PublicFormat
    p384 = base64.b64encode(ec.generate_private_key(ec.SECP384R1()).public_key().public_bytes(
        Encoding.DER, PublicFormat.SubjectPublicKeyInfo)).decode()
    for bad in ("", "AAAA", "not base64!", p384, ok_spki + "AA", "A" * 600):
        r = _pair_raw(hub, code, private_gallery_public_key=bad)
        assert r.status_code in (400, 422), (bad[:10], r.text)
    # The same key for step-up and Hidden album is refused: it would give the Hidden album the PIN path.
    r = _pair_raw(hub, code, stepup_public_key=ok_spki, private_gallery_public_key=ok_spki)
    assert r.status_code == 400 and "differ" in r.json()["error"]["message"]
    assert _key_rows(hub) == []
    # None of that burned the code.
    r = _pair_raw(hub, code, private_gallery_public_key=ok_spki)
    assert r.status_code == 201
    rows = _key_rows(hub)
    assert len(rows) == 1 and rows[0]["client_id"] == r.json()["client_id"] and rows[0]["public_key"] == ok_spki
    # A failed pairing (wrong code) stores nothing.
    assert _pair_raw(hub, "WRONGCODE1", private_gallery_public_key=stepup_keypair()[1]).status_code == 401
    assert len(_key_rows(hub)) == 1


def test_private_key_stored_for_devices_only(hub):
    _, spki = stepup_keypair()
    r = hub.client.post("/api/v1/pair", json={"code": hub.code("connector"), "client_name": "mac", "platform": "macos",
                                              "app_version": "1", "private_gallery_public_key": spki})
    assert r.status_code == 201 and r.json()["role"] == "connector"
    assert _key_rows(hub) == []


def test_no_route_can_add_or_replace_a_private_key(hub):
    """The key is written by POST /api/v1/pair only. Re-sending pairing fields to any other route changes nothing, and
    the database itself refuses an update, a second key or a key for a revoked/unknown/connector client."""
    import inspect
    import sqlite3 as sq
    from cloudbridge_hub import app as appmod
    from cloudbridge_hub import private_keys as pk

    src = inspect.getsource(appmod)
    assert src.count("private_keys.insert_at_pairing(") == 1 and "INSERT INTO private_keys" not in src
    pair_src = inspect.getsource(appmod).split('@app.post("/api/v1/pair"', 1)[1].split("@app.", 1)[0]
    assert "private_keys.insert_at_pairing(" in pair_src
    writes = [line for line in inspect.getsource(pk).splitlines()
              if re.search(r"\b(INSERT|UPDATE|REPLACE)\b[^']*private_keys", line) and "TRIGGER" not in line
              and "BEFORE" not in line]
    assert len(writes) == 1 and "INSERT INTO private_keys" in writes[0]

    dev, pkey = pair_private(hub)
    cid = client_id(hub, dev)
    original = _key_rows(hub)[0]["public_key"]
    _, other = stepup_keypair()
    for method, path in (("post", "/api/v1/private/challenge"), ("post", "/api/v1/private/session"),
                         ("put", "/api/v1/visibility/policy"), ("post", "/api/v1/visibility/challenge"),
                         ("post", "/api/v1/pair"), ("get", "/api/v1/me")):
        getattr(hub.client, method)(path, headers=dev, **({} if method == "get" else
                                                         {"json": {"private_gallery_public_key": other,
                                                                   "code": "TEST000001", "platform": "android"}}))
    assert [r["public_key"] for r in _key_rows(hub)] == [original]
    with pytest.raises(sq.DatabaseError):
        hub.db.run("UPDATE private_keys SET public_key=? WHERE client_id=?", (other, cid))
    with pytest.raises(sq.DatabaseError):
        hub.db.run("INSERT OR REPLACE INTO private_keys(client_id,public_key,created_at) VALUES(?,?,?)",
                   (cid, other, "2026-11-28T00:00:00.000Z"))
    _, conn = hub.pair("connector")
    conn_id = hub.client.get("/api/v1/me", headers=conn).json()["client_id"]
    for target in (conn_id, "no-such-client"):
        with pytest.raises(sq.DatabaseError):
            hub.db.run("INSERT INTO private_keys(client_id,public_key,created_at) VALUES(?,?,?)",
                       (target, other, "2026-11-28T00:00:00.000Z"))
    assert [r["public_key"] for r in _key_rows(hub)] == [original]
    # The registered key still opens a session.
    hub.heartbeat(conn)
    assert open_session_raw(hub, dev, pkey).status_code == 201


def test_revocation_deletes_the_private_key(hub):
    dev, pkey = pair_private(hub)
    dev2, _ = pair_private(hub)
    cid = client_id(hub, dev)
    assert len(_key_rows(hub)) == 2
    # The CLI's revoke statement (cli.cmd_revoke): the trigger drops the key in the same statement.
    hub.db.run("UPDATE clients SET revoked_at=? WHERE id=? AND revoked_at IS NULL", ("2026-11-28T00:00:00.000Z", cid))
    rows = _key_rows(hub)
    assert len(rows) == 1 and rows[0]["client_id"] == client_id(hub, dev2)
    import sqlite3 as sq
    with pytest.raises(sq.DatabaseError):   # and it can never come back for that client
        hub.db.run("INSERT INTO private_keys(client_id,public_key,created_at) VALUES(?,?,?)",
                   (cid, stepup_keypair()[1], "2026-11-28T00:00:00.000Z"))
    assert hub.client.post("/api/v1/private/challenge", headers=dev).status_code == 401
    # Deleting a client row (manual cleanup) cascades too.
    hub.db.run("DELETE FROM clients WHERE id=?", (client_id(hub, dev2),))
    assert _key_rows(hub) == []


def test_private_schema_migration_forward_and_old_hub_compat(tmp_path):
    """An existing v5 database (as the previous hub left it, with a step-up-only device) gains the `private` schema
    on the next start; the core version stays 5. An older hub (the unchanged core Database class) opens it, pairs and
    revokes under it, and the revoke trigger still removes the key. A restart does not re-run the migration."""
    import sqlite3 as sq
    from cloudbridge_hub.db import SCHEMA_VERSION, Database
    from cloudbridge_hub.security import hash_secret
    from cloudbridge_hub.private_keys import run_migration

    data = tmp_path / "data"
    data.mkdir()
    old = Database(data / "hub.db")    # the core schema exactly as the previous hub creates it
    _, spki = stepup_keypair()
    old.run("INSERT INTO clients(id,role,name,token_hash,created_at,stepup_public_key) VALUES(?,?,?,?,?,?)",
            ("oldc1", "device", "phone", hash_secret("synthetic-old-token"), "2026-11-01T00:00:00.000Z", spki))
    assert old.one("SELECT name FROM sqlite_master WHERE name='private_keys'") is None
    old.close()

    hub = None

    def start():
        nonlocal hub
        hub = Hub(tmp_path, seed=False)

    lines = _audit_lines(start)
    try:
        migrated = [rec for rec in lines if rec["event"] == "module_migrated" and rec.get("kind") == "private"]
        assert len(migrated) == 1 and migrated[0].get("count") == 1
        assert hub.db.kv_get("module_schema:private") == "1"
        assert int(hub.db.one("PRAGMA user_version")[0]) == SCHEMA_VERSION == 5
        assert hub.db.migrated is None                      # the core schema did not change
        old_dev = {"Authorization": "Bearer synthetic-old-token"}
        r = hub.client.post("/api/v1/private/challenge", headers=old_dev)
        assert r.status_code == 403 and r.json()["error"]["code"] == "private_key_required"
        dev, _ = pair_private(hub)
        new_cid = client_id(hub, dev)
    finally:
        hub.client.close()
        hub.db.close()

    # The older hub: same core class, no `private` migration; it pairs a device and revokes the new one.
    older = Database(data / "hub.db")
    try:
        assert int(older.one("PRAGMA user_version")[0]) == 5
        older.run("INSERT INTO clients(id,role,name,token_hash,created_at) VALUES(?,?,?,?,?)",
                  ("oldc2", "device", "phone2", hash_secret("synthetic-old-token-2"), "2026-11-28T00:00:00.000Z"))
        older.run("UPDATE clients SET revoked_at=? WHERE id=?", ("2026-11-28T00:00:01.000Z", new_cid))
        assert older.one("SELECT COUNT(*) FROM private_keys")[0] == 0
    finally:
        older.close()

    # Restart on the new hub: nothing re-applied, data intact, the migration runner reports nothing pending.
    lines = _audit_lines(start)
    try:
        assert not [rec for rec in lines if rec["event"] == "module_migrated" and rec.get("kind") == "private"]
        assert run_migration(hub.db) == []
        assert hub.db.one("SELECT COUNT(*) FROM clients")[0] == 3
        assert hub.db.one("SELECT COUNT(*) FROM private_keys")[0] == 0     # revoked under the older hub
        hub._n = 100                     # fresh pairing-code numbers (the first start used TEST000001)
        pair_private(hub)                # pairing still stores keys
        assert hub.db.one("SELECT COUNT(*) FROM private_keys")[0] == 1
        with pytest.raises(sq.DatabaseError):
            hub.db.run("UPDATE private_keys SET public_key='x'")
    finally:
        hub.client.close()
        hub.db.close()


def test_challenge_shape_and_per_client_bound(hub):
    dev, _ = pair_private(hub)
    r = hub.client.post("/api/v1/private/challenge", headers=dev)
    assert r.status_code == 200 and len(r.json()["nonce"]) == 43 and r.json()["expires_at"].endswith("Z")
    assert r.headers["cache-control"] == "no-store, private" and r.headers["pragma"] == "no-cache"
    for _ in range(3):
        assert hub.client.post("/api/v1/private/challenge", headers=dev).status_code == 200
    r = hub.client.post("/api/v1/private/challenge", headers=dev)  # 5th within 10 s: would evict a fresh one
    assert r.status_code == 429 and "retry-after" in r.headers


def test_session_open_happy_path(hub):
    dev, key = pair_private(hub)
    _, conn = hub.pair("connector")
    hub.heartbeat(conn)
    r = open_session_raw(hub, dev, key)
    assert r.status_code == 201, r.text
    body = r.json()
    assert set(body) == {"session", "scope", "idle_timeout_s", "idle_expires_at", "expires_at"}
    assert len(body["session"]) == 43 and body["scope"] == "synthetic" and body["idle_timeout_s"] == 300
    assert body["expires_at"].endswith("Z") and body["idle_expires_at"] <= body["expires_at"]
    assert r.headers["cache-control"] == "no-store, private"
    assert len(sessions(hub)) == 1


@pytest.mark.parametrize("variant", ["relax_domain", "other_client_id", "v2_domain", "garbage", "other_key",
                                     "empty_client", "truncated", "stepup_key", "stepup_relax"])
def test_session_rejects_wrong_signature(hub, variant):
    dev, key = pair_private(hub)
    _, conn = hub.pair("connector")
    hub.heartbeat(conn)
    cid = client_id(hub, dev)
    nonce = challenge(hub, dev)
    if variant == "relax_domain":     # a valid policy-relax signature (section 5b) is not a private signature
        sig = sign_relax(key, "balanced", nonce)
    elif variant == "other_client_id":
        sig = sign_private(key, "c" * len(cid), nonce)
    elif variant == "v2_domain":
        sig = sign_private(key, cid, nonce, domain="cloudbridge-private:v2")
    elif variant == "garbage":
        sig = "AAAA"
    elif variant == "other_key":
        sig = sign_private(stepup_keypair()[0], cid, nonce)
    elif variant == "empty_client":
        sig = sign_private(key, "", nonce)
    elif variant == "stepup_key":     # the section 5b key (accepts the device PIN) over the exact private payload
        sig = sign_private(hub.stepup_keys[dev["Authorization"]], cid, nonce)
    elif variant == "stepup_relax":
        sig = sign_relax(hub.stepup_keys[dev["Authorization"]], "balanced", nonce)
    else:
        sig = sign_private(key, cid, nonce)[:-8]
    r = hub.client.post("/api/v1/private/session", headers=dev, json={"nonce": nonce, "signature": sig})
    assert r.status_code == 403 and r.json()["error"]["code"] == "stepup_failed"
    # The nonce was consumed by the failed attempt: even a correct signature cannot reuse it.
    r = hub.client.post("/api/v1/private/session", headers=dev,
                        json={"nonce": nonce, "signature": sign_private(key, cid, nonce)})
    assert r.status_code == 403
    assert len(sessions(hub)) == 0


def test_session_nonce_replay_foreign_and_expired(hub):
    dev, key = pair_private(hub)
    dev2, key2 = pair_private(hub)
    _, conn = hub.pair("connector")
    hub.heartbeat(conn)
    cid = client_id(hub, dev)
    nonce = challenge(hub, dev)
    good = {"nonce": nonce, "signature": sign_private(key, cid, nonce)}
    assert hub.client.post("/api/v1/private/session", headers=dev, json=good).status_code == 201
    r = hub.client.post("/api/v1/private/session", headers=dev, json=good)  # replay
    assert r.status_code == 403 and r.json()["error"]["code"] == "stepup_failed"
    # A nonce issued to another device is useless, even with that device's own valid signature over its id.
    n2 = challenge(hub, dev2)
    r = hub.client.post("/api/v1/private/session", headers=dev, json={"nonce": n2, "signature": sign_private(key, cid, n2)})
    assert r.status_code == 403
    # A nonce from the visibility challenge (section 5b) is not a private challenge.
    vn = hub.client.post("/api/v1/visibility/challenge", headers=dev).json()["nonce"]
    r = hub.client.post("/api/v1/private/session", headers=dev, json={"nonce": vn, "signature": sign_private(key, cid, vn)})
    assert r.status_code == 403
    # Expired nonce (120 s).
    clock = Clock(float(int(time.monotonic())))  # whole seconds: fake-clock arithmetic stays exact (issue #104)
    hub.app.state.private_challenges._clock = clock
    n3 = challenge(hub, dev)
    clock.t += 121
    r = hub.client.post("/api/v1/private/session", headers=dev, json={"nonce": n3, "signature": sign_private(key, cid, n3)})
    assert r.status_code == 403
    # Malformed bodies.
    assert hub.client.post("/api/v1/private/session", headers=dev, json={"nonce": nonce}).status_code == 422
    assert hub.client.post("/api/v1/private/session", headers=dev, content=b"{bad").status_code == 400


def test_session_open_denied_when_unverified_or_offline(tmp_path):
    hub = Hub(tmp_path, verified=False)      # deny by default: no final sweep yet
    dev, key = pair_private(hub)
    _, conn = hub.pair("connector")
    hub.heartbeat(conn)
    r = open_session_raw(hub, dev, key)
    assert r.status_code == 423 and r.json()["error"]["code"] == "visibility_expired"
    hub.db.kv_set("visibility_verified_at", repr(now_ts()))
    hub.db.kv_set("connector_last_heartbeat", now_ts() - 61)
    r = open_session_raw(hub, dev, key)
    assert r.status_code == 503 and r.json()["error"]["code"] == "connector_offline"
    assert len(sessions(hub)) == 0
    hub.heartbeat(conn)
    assert open_session_raw(hub, dev, key).status_code == 201
    hub.client.close()
    hub.db.close()


# ---------------------------------------------------------------------------------------------------------------
# the second factor on every content request
# ---------------------------------------------------------------------------------------------------------------
def test_content_requires_session(ready):
    hub, dev, key, conn, sess = ready
    for path in ALL_DEVICE_PATHS:
        r = hub.client.get(path, headers=dev)               # bearer only
        assert r.status_code == 401 and r.json()["error"]["code"] == "private_session_required"
        for bad in ("x", "A" * 43, sess[SESSION] + "A", sess[SESSION][:-1] + "!"):
            r = hub.client.get(path, headers={**dev, SESSION: bad})
            assert r.status_code == 401 and r.json()["error"]["code"] == "private_session_invalid"
        assert hub.client.get(path, headers={SESSION: sess[SESSION]}).status_code == 401   # session only
        assert hub.client.get(path, headers={**conn, SESSION: sess[SESSION]}).status_code == 403
    assert len(relay(hub)) == 0
    assert len(sessions(hub)) == 1   # garbage tokens do not disturb the real session


def test_other_clients_session_is_refused_and_dropped(ready):
    hub, dev, key, conn, sess = ready
    dev2, key2 = pair_private(hub)
    r = hub.client.get("/api/v1/private/assets", headers={**dev2, SESSION: sess[SESSION]})
    assert r.status_code == 401 and r.json()["error"]["code"] == "private_session_invalid"
    assert len(sessions(hub)) == 0   # a presented-elsewhere token is burned
    r = hub.client.get("/api/v1/private/assets", headers=sess)
    assert r.status_code == 401


def test_session_bound_to_source_address(ready):
    hub, dev, key, conn, sess = ready
    s = sessions(hub)
    token = sess[SESSION]
    cid = client_id(hub, dev)
    assert s.check(token, cid, "testclient")
    with pytest.raises(SessionInvalid) as e:
        s.check(token, cid, "10.9.9.9")
    assert e.value.reason == "mismatch" and len(s) == 0


def test_idle_and_absolute_expiry(ready):
    hub, dev, key, conn, sess = ready
    # Whole seconds (issue #104): from a fractional start such as monotonic() = 412.73, (t + 300) - t can round to
    # 299.99999999999994, which is below the 300 s idle limit, so the session stayed valid (about 4% of CI runs).
    # Integer-valued floats add exactly, so the boundary below is hit precisely.
    clock = Clock(float(int(time.monotonic()) + 1))
    s = sessions(hub)
    s._clock = clock
    sess = open_session(hub, dev, key)          # opened on the fake clock
    cid = client_id(hub, dev)
    # Sliding idle timeout: activity every 299 s keeps it alive up to the 900 s absolute lifetime.
    for _ in range(3):
        clock.t += 299
        assert s.check(sess[SESSION], cid, "testclient")
    clock.t += 299   # 1196 s > 900 s absolute
    r = hub.client.delete("/api/v1/private/session", headers={**dev})  # unrelated call: nothing to close
    assert r.status_code == 204
    r = hub.client.get("/api/v1/private/assets", headers=sess)
    assert r.status_code == 401 and r.json()["error"]["code"] == "private_session_invalid"
    # Idle: 300 s without a request.
    sess = open_session(hub, dev, key)
    clock.t += 300
    assert hub.client.get("/api/v1/private/assets", headers=sess).status_code == 401
    assert len(s) == 0


def test_visibility_expiry_mid_session_denies_and_drops(ready):
    hub, dev, key, conn, sess = ready
    dev2, key2 = pair_private(hub)
    sess2 = open_session(hub, dev2, key2)
    assert len(sessions(hub)) == 2
    hub.db.run("DELETE FROM kv WHERE key='visibility_verified_at'")
    r = hub.client.get(f"/api/v1/private/assets/{PID}/thumb", headers=sess)
    assert r.status_code == 423 and r.json()["error"]["code"] == "visibility_expired"
    assert len(sessions(hub)) == 0                  # every session ends, not just the caller's
    hub.db.kv_set("visibility_verified_at", repr(now_ts()))
    for h in (sess, sess2):
        assert hub.client.get("/api/v1/private/assets", headers=h).status_code == 401  # no silent resurrection


def test_connector_offline_denies_and_drops(ready):
    hub, dev, key, conn, sess = ready
    hub.db.kv_set("connector_last_heartbeat", now_ts() - 61)
    t0 = time.monotonic()
    r = hub.client.get("/api/v1/private/assets", headers=sess)
    assert r.status_code == 503 and r.json()["error"]["code"] == "connector_offline"
    assert time.monotonic() - t0 < 1 and len(sessions(hub)) == 0 and len(relay(hub)) == 0
    hub.heartbeat(conn)
    assert hub.client.get("/api/v1/private/assets", headers=sess).status_code == 401


def test_policy_relaxation_drops_sessions(ready):
    hub, dev, key, conn, sess = ready
    assert relax(hub, dev, hub.stepup_keys[dev["Authorization"]], "balanced").status_code == 200   # section 5b key
    assert len(sessions(hub)) == 0
    hub.db.kv_set("visibility_verified_at", repr(now_ts()))
    assert hub.client.get("/api/v1/private/assets", headers=sess).status_code == 401


def test_revoked_device_loses_session(ready):
    hub, dev, key, conn, sess = ready
    cid = client_id(hub, dev)
    hub.db.run("UPDATE clients SET revoked_at=? WHERE id=?", ("2026-11-27T00:00:00Z", cid))
    r = hub.client.get("/api/v1/private/assets", headers=sess)
    assert r.status_code == 401 and r.json()["error"]["code"] == "unauthorized"
    assert len(sessions(hub)) == 0


def test_close_is_idempotent_and_scoped(ready):
    hub, dev, key, conn, sess = ready
    dev2, key2 = pair_private(hub)
    # Another device cannot close it (and learns nothing).
    assert hub.client.delete("/api/v1/private/session", headers={**dev2, SESSION: sess[SESSION]}).status_code == 204
    assert len(sessions(hub)) == 1
    for h in (sess, sess, {**dev, SESSION: "garbage"}, dev):
        r = hub.client.delete("/api/v1/private/session", headers=h)
        assert r.status_code == 204 and r.content == b""
    assert len(sessions(hub)) == 0
    assert hub.client.get("/api/v1/private/assets", headers=sess).status_code == 401
    assert hub.client.delete("/api/v1/private/session", headers=conn).status_code == 403


def test_one_session_per_device_and_global_bound(ready):
    hub, dev, key, conn, sess = ready
    newer = open_session(hub, dev, key)
    assert hub.client.get("/api/v1/private/assets", headers=sess).status_code == 401   # replaced
    assert len(sessions(hub)) == 1
    s = PrivateSessions(300, 900, max_sessions=2)
    t1, _, _ = s.open("a", "x")
    s.open("b", "x")
    _, _, closed = s.open("c", "x")
    assert closed == [("a", "evicted")] and len(s) == 2
    with pytest.raises(SessionInvalid):
        s.check(t1, "a", "x")
    assert newer[SESSION] != sess[SESSION]


def test_restart_drops_sessions(tmp_path):
    hub = Hub(tmp_path)
    dev, key = pair_private(hub)
    _, conn = hub.pair("connector")
    hub.heartbeat(conn)
    sess = open_session(hub, dev, key)
    hub2 = Hub(tmp_path)          # a new process image on the same data dir
    hub2.heartbeat(conn)
    assert len(hub2.app.state.private_sessions) == 0
    r = hub2.client.get("/api/v1/private/assets", headers=sess)
    assert r.status_code == 401 and r.json()["error"]["code"] == "private_session_invalid"
    for h in (hub, hub2):
        h.client.close()
        h.db.close()


# ---------------------------------------------------------------------------------------------------------------
# validation
# ---------------------------------------------------------------------------------------------------------------
@pytest.mark.parametrize("pid", [PID.upper(), PID[:-1], PID + "a", PID[:-1] + "1", PID[:-1] + "8",
                                 PID[:-1] + "-", PID + "%0A", PID[:-1] + "%C3%A9"])
def test_private_id_validation(ready, pid):
    hub, dev, key, conn, sess = ready
    for kind in ("thumb", "preview", "original"):
        r = hub.client.get(f"/api/v1/private/assets/{pid}/{kind}", headers=sess)
        assert r.status_code == 400 and r.json()["error"]["code"] == "invalid"
        assert pid.lower() not in r.text.lower()
    assert len(relay(hub)) == 0


@pytest.mark.parametrize("query", ["limit=0", "limit=501", "limit=-1", "limit=1e2", "limit=01", "limit=+5",
                                   "limit=%205", "limit=5.0", "limit=", "limit=abc", "limit=1&limit=2",
                                   "offset=-1", "offset=x", "offset=1000000000", "offset=00", "offset=1&offset=2",
                                   "offset=0x10"])
def test_private_list_query_validation(ready, query):
    hub, dev, key, conn, sess = ready
    r = hub.client.get(f"/api/v1/private/assets?{query}", headers=sess)
    assert r.status_code == 400 and r.json()["error"]["code"] == "invalid", (query, r.text)
    assert len(relay(hub)) == 0


@pytest.mark.parametrize("rng", ["bytes=-5", "bytes=5-4", "bytes=0-1,2-3", "items=0-1", "bytes=a-", "bytes= 0-",
                                 "bytes=00-", "bytes=99999999999999999-", "bytes"])
def test_original_range_validation(ready, rng):
    hub, dev, key, conn, sess = ready
    r = hub.client.get(f"/api/v1/private/assets/{PID}/original", headers={**sess, "Range": rng})
    assert r.status_code == 400 and r.json()["error"]["code"] == "invalid"
    assert len(relay(hub)) == 0


# ---------------------------------------------------------------------------------------------------------------
# relay
# ---------------------------------------------------------------------------------------------------------------
@pytest.mark.parametrize("kind,path,body,ctype", [
    ("private.thumb", f"/api/v1/private/assets/{PID}/thumb", THUMB_BODY, "image/jpeg"),
    ("private.preview", f"/api/v1/private/assets/{PID}/preview", PREVIEW_BODY, "image/jpeg"),
])
def test_image_relay(ready, kind, path, body, ctype):
    hub, dev, key, conn, sess = ready
    call = start(hub, sess, path)
    assert hub.heartbeat(conn)["jobs_pending"] == 1
    job = next_private_job(hub, conn)
    assert job["kind"] == kind and HEX32.fullmatch(job["job_id"]) and job["private_id"] == PID
    assert hub.client.get("/api/v1/connector/jobs?wait=0", headers=conn).json() == {"jobs": []}  # running
    assert put_content(hub, conn, job["job_id"], body, ctype).status_code == 200
    resp = call.result()
    assert resp.status_code == 200 and resp.content == body
    assert resp.headers["content-type"] == ctype
    assert resp.headers["cache-control"] == "no-store, private" and resp.headers["pragma"] == "no-cache"
    assert resp.headers["x-content-type-options"] == "nosniff"
    assert len(relay(hub)) == 0


def test_list_relay_reserializes_contract_fields_only(ready):
    hub, dev, key, conn, sess = ready
    call = start(hub, sess, f"/api/v1/private/assets?offset={OFFSET}&limit=7")
    job = next_private_job(hub, conn)
    assert (job["offset"], job["limit"], job["private_id"]) == (OFFSET, 7, None)
    video = {"id": PID2, "created_at": "2020-01-02T03:04:05.123Z", "media_type": "video", "width": 1920,
             "height": 1080, "duration_s": 3.5, "synthetic": True, "filename": "IMG_0001.MOV"}
    raw = json.loads(list_body())["items"] + [video]
    assert put_content(hub, conn, job["job_id"], list_body(raw, total=9, extra="x"),
                       "application/json; charset=utf-8").status_code == 200
    resp = call.result()
    assert resp.status_code == 200 and resp.headers["cache-control"] == "no-store, private"
    assert resp.json() == {"items": [
        {"id": PID, "created_at": "2019-03-04T05:06:07Z", "media_type": "image", "width": 3024, "height": 4032,
         "duration_s": None},
        {"id": PID2, "created_at": "2020-01-02T03:04:05.123Z", "media_type": "video", "width": 1920,
         "height": 1080, "duration_s": 3.5}], "total": 9, "scope": "synthetic"}
    assert MARK not in resp.content and b"IMG_0001" not in resp.content


def test_list_defaults(ready):
    hub, dev, key, conn, sess = ready
    call = start(hub, sess, "/api/v1/private/assets")
    job = next_private_job(hub, conn)
    assert (job["offset"], job["limit"]) == (0, 200)
    assert put_content(hub, conn, job["job_id"], b'{"items":[],"total":0}', "application/json").status_code == 200
    assert call.result().json() == {"items": [], "total": 0, "scope": "synthetic"}


@pytest.mark.parametrize("scope,synthetic,ok", [("synthetic", False, False), ("synthetic", None, False),
                                                 ("synthetic", True, True), ("all", False, True),
                                                 ("all", True, True)])
def test_synthetic_scope_rejects_real_items(tmp_path, scope, synthetic, ok):
    hub = Hub(tmp_path, private_scope_raw=scope)
    dev, key = pair_private(hub)
    _, conn = hub.pair("connector")
    hub.heartbeat(conn)
    sess = open_session(hub, dev, key)
    call = start(hub, sess, "/api/v1/private/assets")
    job = next_private_job(hub, conn)
    item = json.loads(list_body())["items"][0]
    if synthetic is None:
        del item["synthetic"]
    else:
        item["synthetic"] = synthetic
    r = put_content(hub, conn, job["job_id"], list_body([item]), "application/json")
    resp = call.result()
    if ok:
        assert r.status_code == 200 and resp.status_code == 200 and resp.json()["items"][0]["id"] == PID
    else:
        assert r.status_code == 400 and resp.status_code == 502
        assert resp.json()["error"]["code"] == "private_unavailable" and PID not in resp.text
    hub.client.close()
    hub.db.close()


@pytest.mark.parametrize("bad", [
    b"[1,2,3]", b"{not json", b"", b'{"items":[]}', b'{"items":{},"total":0}', b'{"items":[],"total":-1}',
    b'{"items":[],"total":true}', b'{"items":[1],"total":1}',
    b'{"items":[{"id":"BAD","created_at":"2019-03-04T05:06:07Z","media_type":"image","width":1,"height":1,'
    b'"duration_s":null,"synthetic":true}],"total":1}',
    b'{"items":[{"id":"qx7hiddenalbumqx7hiddenalb","created_at":"<script>","media_type":"image","width":1,'
    b'"height":1,"duration_s":null,"synthetic":true}],"total":1}',
    b'{"items":[{"id":"qx7hiddenalbumqx7hiddenalb","created_at":"2019-03-04T05:06:07Z","media_type":"audio",'
    b'"width":1,"height":1,"duration_s":null,"synthetic":true}],"total":1}',
    b'{"items":[{"id":"qx7hiddenalbumqx7hiddenalb","created_at":"2019-03-04T05:06:07Z","media_type":"image",'
    b'"width":-1,"height":1,"duration_s":null,"synthetic":true}],"total":1}',
    b'{"items":[{"id":"qx7hiddenalbumqx7hiddenalb","created_at":"2019-03-04T05:06:07Z","media_type":"image",'
    b'"width":1,"height":1,"duration_s":"x","synthetic":true}],"total":1}',
])
def test_list_validation_502(ready, bad):
    hub, dev, key, conn, sess = ready
    call = start(hub, sess, "/api/v1/private/assets")
    job = next_private_job(hub, conn)
    assert put_content(hub, conn, job["job_id"], bad, "application/json").status_code == 400
    resp = call.result()
    assert resp.status_code == 502 and resp.json()["error"]["code"] == "private_unavailable"


def test_original_ranged_relay(ready):
    hub, dev, key, conn, sess = ready
    total = len(ORIGINAL)
    # Open-ended range: capped at the chunk size (here the default 4 MiB covers the whole synthetic file).
    call = start(hub, sess, f"/api/v1/private/assets/{PID}/original")
    job = next_private_job(hub, conn)
    assert job["kind"] == "private.original" and (job["range_start"], job["range_length"]) == (0, 4 * 1024 * 1024)
    assert put_content(hub, conn, job["job_id"], ORIGINAL, "image/heic", **{"X-Private-Total": str(total)}).status_code == 200
    resp = call.result()
    assert resp.status_code == 206 and resp.content == ORIGINAL
    assert resp.headers["content-range"] == f"bytes 0-{total - 1}/{total}"
    assert resp.headers["content-type"] == "image/heic" and resp.headers["x-private-media"] == "image"
    assert resp.headers["accept-ranges"] == "bytes" and resp.headers["cache-control"] == "no-store, private"
    # Bounded range in the middle.
    call = start(hub, sess, f"/api/v1/private/assets/{PID}/original", headers={"Range": "bytes=100-1123"})
    job = next_private_job(hub, conn)
    assert (job["range_start"], job["range_length"]) == (100, 1024)
    assert put_content(hub, conn, job["job_id"], ORIGINAL[100:1124], "image/heic",
                       **{"X-Private-Total": str(total)}).status_code == 200
    resp = call.result()
    assert resp.status_code == 206 and resp.content == ORIGINAL[100:1124]
    assert resp.headers["content-range"] == f"bytes 100-1123/{total}"
    # Tail shorter than requested.
    call = start(hub, sess, f"/api/v1/private/assets/{PID}/original", headers={"Range": f"bytes={total - 10}-"})
    job = next_private_job(hub, conn)
    assert put_content(hub, conn, job["job_id"], ORIGINAL[-10:], "image/heic",
                       **{"X-Private-Total": str(total)}).status_code == 200
    assert call.result().headers["content-range"] == f"bytes {total - 10}-{total - 1}/{total}"
    # Past the end: 416 with the total.
    call = start(hub, sess, f"/api/v1/private/assets/{PID}/original", headers={"Range": f"bytes={total}-"})
    job = next_private_job(hub, conn)
    assert put_content(hub, conn, job["job_id"], b"", "image/heic", **{"X-Private-Total": str(total)}).status_code == 200
    resp = call.result()
    assert resp.status_code == 416 and resp.headers["content-range"] == f"bytes */{total}"
    assert resp.headers["cache-control"] == "no-store, private"


def test_original_chunk_cap_and_video(tmp_path):
    hub = Hub(tmp_path, private_chunk_bytes=64 * 1024)
    dev, key = pair_private(hub)
    _, conn = hub.pair("connector")
    hub.heartbeat(conn)
    sess = open_session(hub, dev, key)
    video = b"\x00\x00\x00\x14ftypqt  " + bytes(range(256)) * 1024  # 256 KiB synthetic
    got = b""
    while len(got) < len(video):
        call = start(hub, sess, f"/api/v1/private/assets/{PID2}/original",
                     headers={"Range": f"bytes={len(got)}-{len(video) * 2}"})
        job = next_private_job(hub, conn)
        assert job["range_length"] == 64 * 1024 and job["range_start"] == len(got)
        part = video[job["range_start"]:job["range_start"] + job["range_length"]]
        assert put_content(hub, conn, job["job_id"], part, "video/quicktime",
                           **{"X-Private-Total": str(len(video))}).status_code == 200
        resp = call.result()
        assert resp.status_code == 206 and resp.headers["x-private-media"] == "video"
        got += resp.content
    assert got == video
    hub.client.close()
    hub.db.close()


@pytest.mark.parametrize("ctype,total,body,status", [
    ("image/gif", "10", b"0123456789", 415), ("text/html", "10", b"0123456789", 415),
    ("application/octet-stream", "10", b"0123456789", 415), ("image/heic", None, b"0123456789", 400),
    ("image/heic", "-1", b"0123456789", 400), ("image/heic", "1e3", b"0123456789", 400),
    ("image/heic", "10", b"01234", 400), ("image/heic", "5", b"0123456789", 400),
    ("image/heic", "10", b"", 400),
])
def test_original_connector_validation(ready, ctype, total, body, status):
    hub, dev, key, conn, sess = ready
    call = start(hub, sess, f"/api/v1/private/assets/{PID}/original")
    job = next_private_job(hub, conn)
    extra = {"X-Private-Total": total} if total is not None else {}
    assert put_content(hub, conn, job["job_id"], body, ctype, **extra).status_code == status
    resp = call.result()
    assert resp.status_code == 502 and resp.json()["error"]["code"] == "private_unavailable"


def test_synthetic_id_gate(tmp_path):
    hub = Hub(tmp_path, seed=False)
    dev, key = pair_private(hub)
    _, conn = hub.pair("connector")
    hub.heartbeat(conn)
    sess = open_session(hub, dev, key)
    for kind in ("thumb", "preview", "original"):   # never listed: refused before reaching the Mac
        r = hub.client.get(f"/api/v1/private/assets/{PID}/{kind}", headers=sess)
        assert r.status_code == 404 and PID not in r.text
    assert len(relay(hub)) == 0
    call = start(hub, sess, "/api/v1/private/assets")
    job = next_private_job(hub, conn)
    assert put_content(hub, conn, job["job_id"], list_body(), "application/json").status_code == 200
    assert call.result().status_code == 200
    call = start(hub, sess, f"/api/v1/private/assets/{PID}/thumb")   # listed as synthetic: relayed
    job = next_private_job(hub, conn)
    assert put_content(hub, conn, job["job_id"], THUMB_BODY, "image/jpeg").status_code == 200
    assert call.result().content == THUMB_BODY
    assert hub.client.get(f"/api/v1/private/assets/{PID2}/thumb", headers=sess).status_code == 404
    # Dropping every session forgets the ids.
    hub.db.kv_set("connector_last_heartbeat", now_ts() - 61)
    assert hub.client.get("/api/v1/private/assets", headers=sess).status_code == 503
    assert len(hub.app.state.private_synthetic_ids) == 0
    hub.client.close()
    hub.db.close()


def test_all_scope_has_no_id_gate_and_mac_scope_wins(tmp_path):
    hub = Hub(tmp_path, seed=False, private_scope_raw="all")
    dev, key = pair_private(hub)
    _, conn = hub.pair("connector")
    hub.heartbeat(conn)
    sess = open_session(hub, dev, key)
    call = start(hub, sess, f"/api/v1/private/assets/{PID}/thumb")
    job = next_private_job(hub, conn)
    assert put_content(hub, conn, job["job_id"], THUMB_BODY, "image/jpeg").status_code == 200
    assert call.result().status_code == 200
    # The Mac reports a stricter effective scope: the listing is reported (and checked) as synthetic.
    item = json.loads(list_body())["items"][0]
    for syn, ok in ((True, True), (False, False)):
        call = start(hub, sess, "/api/v1/private/assets")
        job = next_private_job(hub, conn)
        r = put_content(hub, conn, job["job_id"], list_body([{**item, "synthetic": syn}], scope="synthetic"),
                        "application/json")
        resp = call.result()
        if ok:
            assert r.status_code == 200 and resp.json()["scope"] == "synthetic"
        else:
            assert r.status_code == 400 and resp.status_code == 502
    call = start(hub, sess, "/api/v1/private/assets")
    job = next_private_job(hub, conn)
    assert put_content(hub, conn, job["job_id"], list_body(scope="nonsense"), "application/json").status_code == 400
    assert call.result().status_code == 502
    hub.client.close()
    hub.db.close()


def test_session_closed_during_wait_gets_no_bytes(ready):
    hub, dev, key, conn, sess = ready
    call = start(hub, sess, f"/api/v1/private/assets/{PID}/preview")
    job = next_private_job(hub, conn)
    assert hub.client.delete("/api/v1/private/session", headers=sess).status_code == 204   # app locked meanwhile
    assert put_content(hub, conn, job["job_id"], PREVIEW_BODY, "image/jpeg").status_code == 200
    resp = call.result()
    assert resp.status_code == 401 and MARK not in resp.content


def test_visibility_lapses_while_waiting(ready):
    hub, dev, key, conn, sess = ready
    call = start(hub, sess, f"/api/v1/private/assets/{PID}/preview")
    job = next_private_job(hub, conn)
    hub.db.run("DELETE FROM kv WHERE key='visibility_verified_at'")   # expires during the transfer
    assert put_content(hub, conn, job["job_id"], PREVIEW_BODY, "image/jpeg").status_code == 200
    resp = call.result()
    assert resp.status_code == 423 and MARK not in resp.content
    assert len(sessions(hub)) == 0


def test_private_jobs_come_before_ordinary_jobs(ready):
    hub, dev, key, conn, sess = ready
    hub.client.post("/api/v1/connector/index", headers=conn, json={"assets": synth_assets(1)})
    aid = asset_id(0)
    assert hub.client.get(f"/api/v1/assets/{aid}/preview", headers=dev).status_code == 202
    call = start(hub, sess, f"/api/v1/private/assets/{PID}/thumb")
    r = hub.client.get("/api/v1/connector/jobs?wait=0", headers=conn)
    jobs = r.json()["jobs"]
    assert [j["kind"] for j in jobs] == ["private.thumb", "fetch_preview"]
    assert r.headers["cache-control"] == "no-store, private"
    assert put_content(hub, conn, jobs[0]["job_id"], THUMB_BODY, "image/jpeg").status_code == 200
    assert call.result().content == THUMB_BODY
    assert [r["kind"] for r in hub.db.all("SELECT kind FROM jobs")] == ["fetch_preview"]


def test_long_poll_woken_immediately(ready):
    hub, dev, key, conn, sess = ready
    result = {}

    def poll():
        t0 = time.monotonic()
        result["jobs"] = hub.client.get("/api/v1/connector/jobs?wait=10", headers=conn).json()["jobs"]
        result["elapsed"] = time.monotonic() - t0

    t = threading.Thread(target=poll, daemon=True)
    t.start()
    time.sleep(0.5)
    call = DeviceCall(hub, sess, f"/api/v1/private/assets/{PID2}/preview")
    call.start()
    t.join(15)
    assert result["jobs"][0]["kind"] == "private.preview" and result["jobs"][0]["private_id"] == PID2
    assert 0.4 <= result["elapsed"] < 3
    assert put_content(hub, conn, result["jobs"][0]["job_id"], PREVIEW_BODY, "image/jpeg").status_code == 200
    assert call.result().status_code == 200


def test_timeout_504_then_job_gone(tmp_path):
    hub = Hub(tmp_path, private_timeout_s=1)
    dev, key = pair_private(hub)
    _, conn = hub.pair("connector")
    hub.heartbeat(conn)
    sess = open_session(hub, dev, key)
    call = start(hub, sess, f"/api/v1/private/assets/{PID}/preview")
    job = next_private_job(hub, conn)
    resp = call.result()
    assert resp.status_code == 504 and resp.json()["error"]["code"] == "timeout"
    assert resp.headers["cache-control"] == "no-store, private"
    assert put_content(hub, conn, job["job_id"], PREVIEW_BODY, "image/jpeg").status_code == 404
    assert hub.client.post(f"/api/v1/connector/private/{job['job_id']}/fail", headers=conn,
                           json={"error": "late"}).status_code == 404
    hub.client.close()
    hub.db.close()


def test_oversize_413_device_502(ready):
    hub, dev, key, conn, sess = ready
    limit = hub.settings.private_max_bytes
    assert limit == 8 * 1024 * 1024
    call = start(hub, sess, f"/api/v1/private/assets/{PID}/preview")
    job = next_private_job(hub, conn)
    r = put_content(hub, conn, job["job_id"], b"\xff\xd8\xff" + b"\x00" * (limit - 2), "image/jpeg")
    assert r.status_code == 413 and r.json()["error"]["code"] == "payload_too_large"
    assert call.result().status_code == 502
    call = start(hub, sess, f"/api/v1/private/assets/{PID}/preview")
    job = next_private_job(hub, conn)

    def gen():
        yield b"\xff\xd8\xff"
        for _ in range(9):
            yield b"\x00" * (1024 * 1024)

    r = hub.client.put(f"/api/v1/connector/private/{job['job_id']}/content",
                       headers={**conn, "Content-Type": "image/jpeg"}, content=gen())
    assert r.status_code == 413
    assert call.result().status_code == 502
    assert len(relay(hub)) == 0


@pytest.mark.parametrize("path,body,ctype,status", [
    (f"/api/v1/private/assets/{PID}/thumb", THUMB_BODY, "image/png", 415),
    (f"/api/v1/private/assets/{PID}/preview", PREVIEW_BODY, "application/octet-stream", 415),
    (f"/api/v1/private/assets/{PID}/thumb", THUMB_BODY, "", 415),
    ("/api/v1/private/assets", list_body(), "image/jpeg", 415),
    ("/api/v1/private/assets", list_body(), "text/html", 415),
    (f"/api/v1/private/assets/{PID}/preview", b"<html>not a jpeg</html>", "image/jpeg", 400),
])
def test_wrong_content_502(ready, path, body, ctype, status):
    hub, dev, key, conn, sess = ready
    call = start(hub, sess, path)
    job = next_private_job(hub, conn)
    headers = {**conn}
    if ctype:
        headers["Content-Type"] = ctype
    r = hub.client.put(f"/api/v1/connector/private/{job['job_id']}/content", headers=headers, content=body)
    assert r.status_code == status, r.text
    resp = call.result()
    assert resp.status_code == 502 and resp.json()["error"]["code"] == "private_unavailable"
    assert len(relay(hub)) == 0


def test_double_put_409_unknown_404_and_role_scoping(ready):
    hub, dev, key, conn, sess = ready
    call = start(hub, sess, f"/api/v1/private/assets/{PID}/thumb")
    job = next_private_job(hub, conn)
    assert put_content(hub, conn, job["job_id"], THUMB_BODY, "image/jpeg").status_code == 200
    assert call.result().status_code == 200
    assert put_content(hub, conn, job["job_id"], THUMB_BODY, "image/jpeg").status_code == 409
    assert hub.client.post(f"/api/v1/connector/private/{job['job_id']}/fail", headers=conn,
                           json={"error": "x"}).status_code == 409
    for jid in (secrets.token_hex(16), "nothex", job["job_id"].upper(), job["job_id"] + "00"):
        assert put_content(hub, conn, jid, THUMB_BODY, "image/jpeg").status_code == 404
        assert hub.client.post(f"/api/v1/connector/private/{jid}/fail", headers=conn,
                               json={"error": "x"}).status_code == 404
    jid = secrets.token_hex(16)
    assert put_content(hub, sess, jid, JPEG, "image/jpeg").status_code == 403   # devices never answer jobs
    assert hub.client.post(f"/api/v1/connector/private/{jid}/fail", json={"error": "x"}).status_code == 401


def test_registry_bound_503(tmp_path):
    hub = Hub(tmp_path, private_max_pending=3, private_timeout_s=10)
    dev, key = pair_private(hub)
    _, conn = hub.pair("connector")
    hub.heartbeat(conn)
    sess = open_session(hub, dev, key)
    calls = [start(hub, sess, f"/api/v1/private/assets/{PID}/thumb", n_before=i) for i in range(3)]
    r = hub.client.get(f"/api/v1/private/assets/{PID}/thumb", headers=sess)
    assert r.status_code == 503 and r.json()["error"]["code"] == "busy" and "retry-after" in r.headers
    jobs = hub.client.get("/api/v1/connector/jobs?wait=0", headers=conn).json()["jobs"]
    assert len(jobs) == 3
    for j in jobs:
        assert hub.client.post(f"/api/v1/connector/private/{j['job_id']}/fail", headers=conn,
                               json={"error": "busy_test"}).status_code == 200
    assert all(c.result().status_code == 502 for c in calls)
    hub.client.close()
    hub.db.close()


def test_fail_502_generic(ready):
    hub, dev, key, conn, sess = ready
    call = start(hub, sess, f"/api/v1/private/assets/{PID}/preview")
    job = next_private_job(hub, conn)
    url = f"/api/v1/connector/private/{job['job_id']}/fail"
    for bad in ("Photos_Denied", "a" * 65, "has space", "", "x/y", "é"):
        assert hub.client.post(url, headers=conn, json={"error": bad}).status_code == 422
    assert call.is_alive()
    assert hub.client.post(url, headers=conn, json={"error": "photos_denied#3.x-y"}).status_code == 200
    resp = call.result()
    assert resp.status_code == 502
    assert resp.json() == {"error": {"code": "private_unavailable", "message": "private content is not available"}}


def test_connector_busy_is_retryable_503(ready):
    """The Mac's private job queue was full: the device gets a retryable 503 busy with Retry-After (not the generic
    502), the session survives, and a retry of the same thumbnail succeeds."""
    hub, dev, key, conn, sess = ready
    path = f"/api/v1/private/assets/{PID}/thumb"
    call = start(hub, sess, path)
    job = next_private_job(hub, conn)
    assert hub.client.post(f"/api/v1/connector/private/{job['job_id']}/fail", headers=conn,
                           json={"error": "busy"}).status_code == 200
    resp = call.result()
    assert resp.status_code == 503 and "retry-after" in resp.headers
    assert resp.json() == {"error": {"code": "busy", "message": "too many private requests in flight"}}
    assert "no-store" in resp.headers["cache-control"]
    call = start(hub, sess, path)
    job = next_private_job(hub, conn)
    assert put_content(hub, conn, job["job_id"], JPEG, "image/jpeg").status_code == 200
    resp = call.result()
    assert resp.status_code == 200 and resp.content == JPEG


def test_only_the_exact_busy_category_is_retryable(ready):
    hub, dev, key, conn, sess = ready
    for category in ("busy_test", "busy.x", "notbusy", "asset_not_found"):
        call = start(hub, sess, f"/api/v1/private/assets/{PID}/thumb")
        job = next_private_job(hub, conn)
        assert hub.client.post(f"/api/v1/connector/private/{job['job_id']}/fail", headers=conn,
                               json={"error": category}).status_code == 200
        resp = call.result()
        assert resp.status_code == 502 and resp.json()["error"]["code"] == "private_unavailable"


def test_rate_buckets(tmp_path):
    hub = Hub(tmp_path, rate_general_per_min=4, rate_thumb_per_min=3)
    dev, key = pair_private(hub)
    _, conn = hub.pair("connector")
    hub.heartbeat(conn)
    sess = open_session(hub, dev, key)   # /me, challenge and session use 3 of the 4 general tokens
    hub.db.kv_set("connector_last_heartbeat", now_ts() - 61)
    codes = [hub.client.get(p, headers=sess).status_code for p in
             ("/api/v1/private/assets", "/api/v1/private/assets")]
    assert codes == [503, 429]
    codes = [hub.client.get(f"/api/v1/private/assets/{PID}/thumb", headers=dev).status_code for _ in range(4)]
    assert codes == [401, 401, 401, 429]   # thumbs use the device thumb bucket, untouched by the general one
    hub.client.close()
    hub.db.close()


# ---------------------------------------------------------------------------------------------------------------
# strict separation: ordinary endpoints are unaffected while a private session is active
# ---------------------------------------------------------------------------------------------------------------
def test_ordinary_endpoints_never_show_hidden_ids_during_private_session(ready):
    hub, dev, key, conn, sess = ready
    visible = [b32id(f"visible-{i}") for i in range(3)]
    hidden = b32id("hidden-0")
    r = hub.client.post("/api/v1/connector/index", headers=conn,
                        json={"assets": [mk(a) for a in visible + [hidden]],
                              "albums": [{"id": b32id("album"), "title": "Trip", "kind": "album",
                                          "cover_id": hidden}],
                              "album_members": {b32id("album"): visible + [hidden]}})
    assert r.status_code == 200, r.text
    sweep(hub, conn, [hidden])        # hidden on the Mac: tombstoned and purged from the ordinary index
    sess = open_session(hub, dev, key)   # the sweep's verification is fresh; reopen to be explicit
    # Exercise the private surface with the hidden asset's own private-namespace id and the tombstoned id.
    call = start(hub, sess, "/api/v1/private/assets")
    job = next_private_job(hub, conn)
    assert put_content(hub, conn, job["job_id"], list_body(), "application/json").status_code == 200
    assert call.result().status_code == 200
    # A tombstoned ordinary id is not a private id: under `synthetic` the hub refuses it without asking the Mac.
    r = hub.client.get(f"/api/v1/private/assets/{hidden}/thumb", headers=sess)
    assert r.status_code == 404 and hidden not in r.text and len(relay(hub)) == 0

    texts = []
    for path in ("/api/v1/assets?limit=500", "/api/v1/assets/summary/by-month", "/api/v1/albums",
                 f"/api/v1/assets?album_id={b32id('album')}", "/api/v1/search?q=screenshot",
                 "/api/v1/assets?filter=screenshots", "/api/v1/status", "/api/v1/assets/revoked?since=0"):
        r = hub.client.get(path, headers=dev)
        assert r.status_code == 200, (path, r.text)
        texts.append((path, r.text))
    for path, text in texts:
        assert PID not in text and PID2 not in text, path
        if path != "/api/v1/assets/revoked?since=0":   # the revocation feed must name it, so phones purge it
            assert hidden not in text, path
    ids = {i["id"] for i in hub.client.get("/api/v1/assets?limit=500", headers=dev).json()["items"]}
    assert ids == set(visible)
    for sub in ("", "/thumb", "/preview", "/original"):
        assert hub.client.get(f"/api/v1/assets/{hidden}{sub}", headers=dev).status_code == 404
    # A private session is not an ordinary credential and never relaxes the 423 gate.
    hub.db.run("DELETE FROM kv WHERE key='visibility_verified_at'")
    assert hub.client.get("/api/v1/assets", headers=sess).status_code == 423
    # Nothing private reached the ordinary tables.
    for table, col in (("assets", "id"), ("album_members", "asset_id"), ("jobs", "asset_id")):
        vals = {r[col] for r in hub.db.all(f"SELECT {col} FROM {table}")}
        assert PID not in vals and PID2 not in vals


# ---------------------------------------------------------------------------------------------------------------
# privacy: nothing private in SQLite, the data dir or any log
# ---------------------------------------------------------------------------------------------------------------
def test_nothing_persisted_or_logged(hub, caplog, capfd):
    caplog.set_level(logging.DEBUG)
    audit_buf = io.StringIO()
    handler = logging.StreamHandler(audit_buf)
    audit_logger = logging.getLogger("cloudbridge.audit")
    audit_logger.addHandler(handler)
    job_ids, tokens, nonces = [], [], []
    try:
        dev, key = pair_private(hub)
        _, conn = hub.pair("connector")
        hub.heartbeat(conn)
        cid = client_id(hub, dev)
        nonce = challenge(hub, dev)
        nonces.append(nonce)
        r = hub.client.post("/api/v1/private/session", headers=dev,
                            json={"nonce": nonce, "signature": sign_private(key, cid, nonce)})
        sess = {**dev, SESSION: r.json()["session"]}
        tokens.append(r.json()["session"])
        bad_nonce = challenge(hub, dev)
        nonces.append(bad_nonce)
        assert hub.client.post("/api/v1/private/session", headers=dev,
                               json={"nonce": bad_nonce, "signature": "AAAA"}).status_code == 403
        for path, body, ctype, extra in (
                (f"/api/v1/private/assets?offset={OFFSET}&limit=7", list_body(), "application/json", {}),
                (f"/api/v1/private/assets/{PID}/thumb", THUMB_BODY, "image/jpeg", {}),
                (f"/api/v1/private/assets/{PID}/preview", PREVIEW_BODY, "image/jpeg", {}),
                (f"/api/v1/private/assets/{PID}/original", ORIGINAL, "image/heic",
                 {"X-Private-Total": str(len(ORIGINAL))}),
                (f"/api/v1/private/assets/{PID2}/preview", None, None, {})):
            call = start(hub, sess, path)
            job = next_private_job(hub, conn)
            job_ids.append(job["job_id"])
            if body is None:
                assert hub.client.post(f"/api/v1/connector/private/{job['job_id']}/fail", headers=conn,
                                       json={"error": "zz2privatezz3privatezz4pri"}).status_code == 200
                assert call.result().status_code == 502
            else:
                assert put_content(hub, conn, job["job_id"], body, ctype, **extra).status_code == 200
                resp = call.result()
                assert resp.status_code in (200, 206)
                if ctype != "application/json":
                    assert resp.content == body
        assert put_content(hub, conn, job_ids[0], THUMB_BODY, "image/jpeg").status_code == 409
        assert hub.client.get(f"/api/v1/private/assets/{PID.upper()}/thumb", headers=sess).status_code == 400
        assert hub.client.get("/api/v1/private/assets", headers={**dev, SESSION: "Z" * 43}).status_code == 401
        assert hub.client.delete("/api/v1/private/session", headers=sess).status_code == 204
    finally:
        audit_logger.removeHandler(handler)

    secrets_bytes = ([PID.encode(), PID2.encode(), MARK, PID.upper().encode()] + [j.encode() for j in job_ids]
                     + [t.encode() for t in tokens] + [n.encode() for n in nonces])

    # 1. SQLite: no private rows; raw DB/WAL/SHM bytes and every file in the data dir contain nothing private.
    assert hub.db.one("SELECT COUNT(*) AS n FROM jobs")["n"] == 0
    assert hub.db.one("SELECT COUNT(*) AS n FROM cache_entries")["n"] == 0
    assert hub.db.one("SELECT COUNT(*) AS n FROM assets")["n"] == 0
    files = [p for p in hub.settings.data_dir.rglob("*") if p.is_file()]
    assert any(p.name == "hub.db" for p in files)
    for p in files:
        data = p.read_bytes()
        for needle in secrets_bytes:
            assert needle not in data, f"private bytes found in {p.name}"
    for d in ("tmp", "cache/preview", "cache/original", "thumbs"):
        assert list((hub.settings.data_dir / d).iterdir()) == [], f"unexpected files in {d}"

    # 2. Logs: audit lines, every hub-side Python logger, and process stdout/stderr.
    out, errout = capfd.readouterr()
    client_side = ("httpx", "httpcore")   # the test client's own request logs (it plays phone and Mac)
    hub_records = [r for r in caplog.records if not r.name.startswith(client_side)]
    hub_log = "\n".join(f"{r.name} {r.getMessage()} {r.exc_text or ''}" for r in hub_records)
    log_text = audit_buf.getvalue() + hub_log + out + errout
    assert audit_buf.getvalue().strip(), "audit capture is empty"
    for needle in secrets_bytes:
        assert needle.decode() not in log_text
    # The Hidden album public key: never logged; in the database only in private_keys.public_key.
    spki = hub.private_spki[-1]
    assert spki not in log_text and spki[:24] not in log_text
    holders = []
    for (table,) in hub.db.all("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%'"):
        for col in hub.db.all(f"PRAGMA table_info({table})"):
            n = hub.db.one(f"SELECT COUNT(*) FROM {table} WHERE instr(CAST({col[1]} AS TEXT), ?) > 0", (spki,))[0]
            if n:
                holders.append((table, col[1], n))
    assert holders == [("private_keys", "public_key", 1)], holders
    assert str(OFFSET) not in audit_buf.getvalue() and str(len(ORIGINAL)) not in audit_buf.getvalue()
    assert "photos_denied" not in log_text
    lines = [json.loads(line) for line in audit_buf.getvalue().splitlines()]
    private_lines = [rec for rec in lines if "/private" in (rec.get("route") or "")
                     or rec["event"].startswith("private_session")]
    events = {rec["event"] for rec in private_lines}
    assert {"private_session_open", "private_session_deny", "private_session_close", "request"} <= events
    for rec in private_lines:
        assert set(rec) <= {"ts", "event", "client_id", "status", "method", "route", "ip", "ms", "reason"}, rec
    routes = {rec.get("route") for rec in private_lines}
    assert "/api/v1/private/assets/{private_id}/original" in routes
    assert "/api/v1/connector/private/{job_id}/content" in routes


def test_audit_private_mode_drops_identifiers():
    buf = io.StringIO()
    h = logging.StreamHandler(buf)
    lg = logging.getLogger("cloudbridge.audit")
    lg.addHandler(h)
    try:
        audit("request", "c1", 200, private=True, route="/api/v1/private/assets", job_id="j" * 32, kind="private.list",
              reason="r", upload_id="u", count=5, method="GET", ip="1.2.3.4", ms=3, private_id=PID, offset=7)
        audit("job_done", "c1", "done", job_id="k" * 32, kind="fetch_preview")
    finally:
        lg.removeHandler(h)
    priv, normal = [json.loads(x) for x in buf.getvalue().splitlines()]
    assert set(priv) == {"ts", "event", "client_id", "status", "route", "method", "ip", "ms", "reason"}
    assert normal["job_id"] == "k" * 32


# ---------------------------------------------------------------------------------------------------------------
# lifecycle and units
# ---------------------------------------------------------------------------------------------------------------
def test_lifespan_shutdown_clears(tmp_path):
    from fastapi.testclient import TestClient
    hub = Hub(tmp_path)
    dev, key = pair_private(hub)
    _, conn = hub.pair("connector")
    hub.heartbeat(conn)
    open_session(hub, dev, key)
    with TestClient(hub.app) as c:  # runs lifespan startup and shutdown
        c.get("/healthz")
    assert len(relay(hub)) == 0 and len(sessions(hub)) == 0 and len(hub.app.state.private_challenges) == 0
    hub.client.close()
    hub.db.close()


def test_session_store_units():
    clock = Clock(1000.0)
    s = PrivateSessions(300, 900, clock=clock, wall=lambda: 5_000_000.0)
    token, sess, closed = s.open("dev1", "10.0.0.5")
    assert closed == [] and len(token) == 43 and token not in repr(s) and "dev1" not in repr(sess)
    assert token not in str(vars(s))  # only the digest is stored
    t = s.times(sess)
    assert t["expires_at"] == 5_000_900.0 and t["idle_expires_at"] == 5_000_300.0
    with pytest.raises(SessionInvalid) as e:
        s.check(None, "dev1", "10.0.0.5")
    assert e.value.reason == "required"
    with pytest.raises(SessionInvalid) as e:
        s.check("short", "dev1", "10.0.0.5")
    assert e.value.reason == "invalid"
    clock.t += 200
    s.check(token, "dev1", "10.0.0.5")
    assert s.times(sess)["idle_expires_at"] == 5_000_500.0
    assert not s.close(token, "dev2") and s.close(token, "dev1") and not s.close(token, "dev1")
    token, sess, _ = s.open("dev1", "10.0.0.5")
    clock.t += 300
    with pytest.raises(SessionInvalid) as e:
        s.check(token, "dev1", "10.0.0.5")
    assert e.value.reason == "idle" and len(s) == 0
    s.open("a", "x"), s.open("b", "y")
    assert sorted(s.drop_all()) == ["a", "b"] and len(s) == 0


def test_challenge_store_units():
    clock = Clock(0.0)
    c = PrivateChallenges(clock=clock)
    n, ttl = c.issue("a")
    assert ttl == 120 and not c.consume(n, "b") and not c.consume(n, "a")   # single use, even after a wrong client
    n, _ = c.issue("a")
    clock.t = 120.0
    assert not c.consume(n, "a")
    for _ in range(4):
        c.issue("a")
    with pytest.raises(TooManyChallenges):
        c.issue("a")
    clock.t += 11
    c.issue("a")
    assert len(c) == 4
    c.drop_client("a")
    assert len(c) == 0 and not c.consume("bad nonce", "a")


def test_relay_unit_semantics():
    async def main():
        r = PrivateRelay(max_pending=2, ttl_s=0.3)
        j = r.submit("private.original", PID, range_start=10, range_length=20, scope="all")
        assert PID not in repr(j) and j.job_id not in repr(j)
        assert r.take_pending(5) == [{"job_id": j.job_id, "kind": "private.original", "private_id": PID,
                                      "offset": None, "limit": None, "range_start": 10, "range_length": 20,
                                      "scope": "all"}]
        claimed = r.claim(j.job_id)
        with pytest.raises(RelayConflict):
            r.claim(j.job_id)
        assert r.finish(claimed, Outcome("ok", b"x" * 20, "image/heic", 100))
        out = await r.wait(j)
        assert out.status == "ok" and out.total == 100 and repr(out) == "<Outcome ok>"
        with pytest.raises(RelayGone):
            r.claim(secrets.token_hex(16))
        j2 = r.submit("private.list", None, 0, 10)
        assert (await r.wait(j2)).status == "timeout"
        r.discard(j2)
        await asyncio.sleep(0.35)
        assert len(r) == 0
        j3 = r.submit("private.preview", PID)
        r.clear()
        assert (await r.wait(j3)).status == "failed" and len(r) == 0
        for bad in (dict(kind="fetch_preview"), dict(kind="private.thumb", scope="off"),
                    dict(kind="private.original"), dict(kind="private.original", range_start=0, range_length=0),
                    dict(kind="private.original", range_start=-1, range_length=5)):
            kind = bad.pop("kind")
            with pytest.raises(ValueError):
                r.submit(kind, PID, **bad)

    asyncio.run(main())
