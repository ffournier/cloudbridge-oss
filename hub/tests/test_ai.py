# SPDX-FileCopyrightText: 2026 CloudBridge contributors
# SPDX-License-Identifier: AGPL-3.0-only

"""Local AI module: schema, tombstone triggers and purge hook (invariants), the indexer, the device routes,
the sidecar client's socket checks, and the search latency target over 112k synthetic embeddings.

A fake sidecar speaks the real wire protocol over a real 0600 Unix socket. It derives deterministic vectors from tags
in the synthetic thumbnail bytes (b"tag:red", b"blur=12"), so search and duplicate results are predictable. All data
is synthetic."""

from __future__ import annotations

import hashlib
import os
import socket
import socketserver
import tempfile
import threading
import time

import numpy as np
import pytest

from cloudbridge_hub.modules import ModuleRegistry
from cloudbridge_hub.modules import ai as aimod
from cloudbridge_hub.visibility import TOMBSTONE_BOOKKEEPING_COLUMNS
from conftest import Hub, asset_id, synth_assets
from test_invariants import _rows_referencing, asset_columns, coverage_violations, text_columns_containing

DIM = 16
TAGS = ["red", "green", "blue", "dog", "beach", "cat", "car", "tree"]
MODEL = "synthetic/fake-siglip@000000000000"


def tag_vec(tag: str, jitter: bytes = b"") -> np.ndarray:
    v = np.zeros(DIM, np.float32)
    v[TAGS.index(tag)] = 1.0
    if jitter:
        rnd = np.random.default_rng(int.from_bytes(hashlib.sha256(jitter).digest()[:8], "big"))
        v += rnd.normal(0, 0.05, DIM).astype(np.float32)
    return v / np.linalg.norm(v)


def thumb(tag: str, extra: str = "") -> bytes:
    return b"\xff\xd8\xff\xe0" + f"tag:{tag};{extra};".encode() + b"synthetic" * 8


class FakeSidecar:
    """Real protocol, real socket, fake model. `down` makes every call fail; `calls` counts ops."""

    def __init__(self, path: str):
        self.path, self.down, self.calls, self.on_embed = path, False, [], None
        outer = self

        class Handler(socketserver.BaseRequestHandler):
            def handle(self):
                try:
                    while True:
                        try:
                            header, blobs = aimod.read_frame(self.request)
                        except aimod.SidecarError:
                            return
                        outer.calls.append(header.get("op"))
                        if outer.down:
                            self.request.sendall(aimod.encode_frame({"ok": False, "error": "down"}))
                            return
                        resp, out = outer.answer(header, blobs)
                        self.request.sendall(aimod.encode_frame(resp, out))
                except OSError:
                    return

        old = os.umask(0o177)
        try:
            self.server = socketserver.ThreadingUnixStreamServer(path, Handler)
        finally:
            os.umask(old)
        self.server.daemon_threads = True
        threading.Thread(target=self.server.serve_forever, daemon=True).start()

    def answer(self, header, blobs):
        op = header.get("op")
        if op == "hello":
            return {"ok": True, "model": MODEL, "dim": DIM, "device": "cpu", "max_side": 384}, []
        if op == "embed_text":
            words = [w for w in header["text"].lower().split() if w in TAGS]
            return {"ok": True}, [tag_vec(words[0] if words else "tree").astype("<f4").tobytes()]
        if op == "embed_images":
            if self.on_embed:
                self.on_embed()
            items, vecs = [], []
            for b in blobs:
                text = b.decode("latin-1")
                if "bad" in text:
                    items.append({"ok": False, "error": "decode"})
                    continue
                tag = text.split("tag:")[1].split(";")[0]
                blur = float(text.split("blur=")[1].split(";")[0]) if "blur=" in text else 500.0
                ph = (TAGS.index(tag) + 1) * 0x0101010101010101
                if "variant" in text:
                    ph ^= 0b101  # two bits off: still a near-duplicate
                items.append({"ok": True, "phash": f"{ph:016x}", "blur": blur})
                vecs.append(tag_vec(tag, b if "variant" in text or "jitter" in text else b"").astype("<f4").tobytes())
            return {"ok": True, "items": items}, vecs
        return {"ok": False, "error": "unknown_op"}, []

    def close(self):
        self.server.shutdown()
        self.server.server_close()


@pytest.fixture
def sock_dir():
    # AF_UNIX paths are limited to ~107 bytes: pytest's tmp_path can be longer.
    d = tempfile.mkdtemp(prefix="cbai-")
    os.chmod(d, 0o700)
    yield d
    for f in os.listdir(d):
        os.unlink(os.path.join(d, f))
    os.rmdir(d)


class AiHub:
    def __init__(self, tmp_path, sock_dir, sidecar=True, verified=True):
        self.sock = os.path.join(sock_dir, "ai.sock")
        self.sidecar = FakeSidecar(self.sock) if sidecar else None
        reg = ModuleRegistry()
        self.mod = reg.register(aimod.make_module(socket_path=self.sock if sidecar else None, start_worker=False))
        self.hub = Hub(tmp_path, modules=reg, verified=verified)
        self.c = self.hub.client
        _, self.conn = self.hub.pair("connector")
        _, self.dev = self.hub.pair("device")

    @property
    def indexer(self) -> aimod.Indexer:
        return self.mod.ai_state["indexer"]

    def index_assets(self, n, start=0):
        r = self.c.post("/api/v1/connector/index", headers=self.conn, json={"assets": synth_assets(n, start)})
        assert r.status_code == 200, r.text

    def put_thumb(self, aid, body):
        r = self.c.put(f"/api/v1/connector/assets/{aid}/thumb", headers=self.conn, content=body)
        assert r.status_code == 200, r.text

    def enable(self):
        assert self.c.put("/api/v1/m/ai/settings", headers=self.dev, json={"enabled": True}).status_code == 200

    def drain(self):
        out = []
        for _ in range(100):
            r = self.indexer.run_once()
            out.append(r)
            if r["state"] != "indexing":
                return out
        raise AssertionError("indexer did not settle")

    def hide(self, aid):
        r = self.c.post("/api/v1/connector/visibility/delta", headers=self.conn,
                        json={"hidden_add": [aid], "hidden_remove": [], "generation": int(time.time() * 1000)})
        assert r.status_code == 200, r.text

    def close(self):
        self.c.close()
        self.hub.db.close()
        if self.sidecar:
            self.sidecar.close()


@pytest.fixture
def ai(tmp_path, sock_dir):
    h = AiHub(tmp_path, sock_dir)
    yield h
    h.close()


def seed(ai, tags):
    ai.index_assets(len(tags))
    for i, t in enumerate(tags):
        ai.put_thumb(asset_id(i), thumb(*t) if isinstance(t, tuple) else thumb(t))


def rows(ai, table="ai_embeddings"):
    return {r[0] for r in ai.hub.db.all(f"SELECT asset_id FROM {table}")}


# ---- schema and invariants --------------------------------------------------------------------------------------
def test_tables_triggers_and_invariant_coverage(ai):
    with ai.hub.db.lock:
        cols = asset_columns(ai.hub.db.conn)
        problems = coverage_violations(ai.hub.db.conn, ai.hub.app.state.visibility.purge_hooks)
    assert problems == []
    assert {("ai_embeddings", "asset_id"), ("ai_failures", "asset_id")} <= set(cols)
    names = {r[0] for r in ai.hub.db.all("SELECT name FROM sqlite_master WHERE type='trigger' AND name LIKE '%ai_%'")}
    assert {"tomb_block_ai_embeddings_ins", "tomb_block_ai_embeddings_upd", "tomb_block_ai_failures_ins",
            "tomb_block_ai_failures_upd", "ai_tomb_purge"} <= names
    assert ai.hub.db.kv_get("module_schema:ai") == "1"


def test_coverage_check_catches_a_missing_ai_trigger(ai):
    with ai.hub.db.lock:
        ai.hub.db.conn.execute("DROP TRIGGER tomb_block_ai_failures_upd")
        problems = coverage_violations(ai.hub.db.conn, ai.hub.app.state.visibility.purge_hooks)
    assert problems == ["ai_failures.asset_id: tombstone trigger must cover both INSERT and UPDATE"]


@pytest.mark.parametrize("path", ["delta", "defensive"])
def test_hidden_asset_leaves_no_ai_row_anywhere(ai, path):
    seed(ai, ["red", ("dog", "bad")])
    ai.enable()
    ai.drain()
    target, failing = asset_id(0), asset_id(1)
    assert target in rows(ai) and failing in rows(ai, "ai_failures")
    # make both AI tables reference the target, then hide it
    ai.hub.db.run("INSERT INTO ai_failures(asset_id,attempts,next_attempt_at) VALUES(?,1,0)", (target,))
    with ai.hub.db.lock:
        pairs = [p for p in asset_columns(ai.hub.db.conn) if p not in TOMBSTONE_BOOKKEEPING_COLUMNS]
        before = _rows_referencing(ai.hub.db.conn, pairs, target)
    assert {"ai_embeddings.asset_id", "ai_failures.asset_id"} <= set(before)
    if path == "delta":
        ai.hide(target)
    else:  # a tombstone written by code that knows nothing about AI, then the defensive passes
        ai.hub.db.run("INSERT INTO hidden_tombstones(id,revoke_seq,created_at,generation) VALUES(?,?,?,?)",
                      (target, 999, "2026-11-27T00:00:00.000Z", 1))
        ai.hub.app.state.visibility_housekeeping()
        ai.hub.app.state.process_purge_queue()
    with ai.hub.db.lock:
        assert _rows_referencing(ai.hub.db.conn, pairs, target) == {}
        assert text_columns_containing(ai.hub.db.conn, target) == {}
    assert ai.hub.db.one("SELECT COUNT(*) FROM purge_queue")[0] == 0
    assert failing in rows(ai, "ai_failures")  # other assets untouched


def test_tombstone_triggers_block_writes_and_purge_without_the_module(tmp_path, sock_dir):
    h = AiHub(tmp_path, sock_dir)
    try:
        seed(h, ["red", "blue"])
        h.enable()
        h.drain()
        assert len(rows(h)) == 2
    finally:
        h.close()
    # reopen the same database WITHOUT the ai module (rollback / module switched off): the trigger still purges
    plain = Hub(tmp_path, modules=ModuleRegistry())
    try:
        target = asset_id(0)
        plain.db.run("INSERT INTO hidden_tombstones(id,revoke_seq,created_at,generation) VALUES(?,?,?,?)",
                     (target, 999, "2026-11-27T00:00:00.000Z", 1))
        assert {r[0] for r in plain.db.all("SELECT asset_id FROM ai_embeddings")} == {asset_id(1)}
        # and no code can write a row for a tombstoned id
        plain.db.run("INSERT INTO ai_embeddings(asset_id,model,dim,vec,created_at) VALUES(?,?,?,?,0)",
                     (target, MODEL, DIM, b"\0" * 32))
        plain.db.run("UPDATE ai_embeddings SET asset_id=? WHERE asset_id=?", (target, asset_id(1)))
        plain.db.run("INSERT INTO ai_failures(asset_id,attempts,next_attempt_at) VALUES(?,1,0)", (target,))
        assert plain.db.one("SELECT COUNT(*) FROM ai_embeddings WHERE asset_id=?", (target,))[0] == 0
        assert plain.db.one("SELECT COUNT(*) FROM ai_failures WHERE asset_id=?", (target,))[0] == 0
    finally:
        plain.client.close()
        plain.db.close()


def test_purge_hook_budget_500_ids(ai):
    hook = next(h for h in ai.hub.app.state.visibility.purge_hooks if h.kind == "ai")
    ids = [asset_id(i) for i in range(500)]
    vec = np.zeros(DIM, "<f2").tobytes()
    with ai.hub.db.tx() as c:
        c.executemany("INSERT INTO ai_embeddings(asset_id,model,dim,vec,created_at) VALUES(?,?,?,?,0)",
                      [(i, MODEL, DIM, vec) for i in ids])
        c.executemany("INSERT INTO ai_failures(asset_id,attempts,next_attempt_at) VALUES(?,1,0)",
                      [(i,) for i in ids])
    with ai.hub.db.tx() as c:
        t = time.perf_counter()
        hook.purge_rows(c, ids)
        elapsed = time.perf_counter() - t
    assert elapsed < 0.1
    assert not rows(ai) and not rows(ai, "ai_failures")


# ---- indexer -----------------------------------------------------------------------------------------------------
def test_indexer_is_opt_in(ai):
    seed(ai, ["red"])
    assert ai.indexer.run_once()["state"] == "disabled"
    assert ai.sidecar.calls == [] and not rows(ai)


def test_indexer_embeds_and_stores_unit_float16_vectors(ai):
    seed(ai, ["red", "blue", ("dog", "blur=12.5")])
    ai.enable()
    res = ai.drain()
    assert sum(r["embedded"] for r in res) == 3 and res[-1]["state"] == "idle"
    r = ai.hub.db.one("SELECT * FROM ai_embeddings WHERE asset_id=?", (asset_id(2),))
    v = np.frombuffer(r["vec"], "<f2").astype(np.float32)
    assert r["model"] == MODEL and r["dim"] == DIM and abs(np.linalg.norm(v) - 1) < 1e-2
    assert r["blur"] == 12.5 and r["phash"] == (TAGS.index("dog") + 1) * 0x0101010101010101
    # nothing new: no sidecar image call
    ai.sidecar.calls.clear()
    assert ai.indexer.run_once()["state"] == "idle"
    assert "embed_images" not in ai.sidecar.calls


def test_indexer_pauses_while_visibility_expired(tmp_path, sock_dir):
    h = AiHub(tmp_path, sock_dir, verified=False)
    try:
        seed(h, ["red"])
        assert h.c.put("/api/v1/m/ai/settings", headers=h.dev, json={"enabled": True}).status_code == 423
        h.hub.db.kv_set(aimod.KV_ENABLED, "true")  # enabled earlier, while visibility was verified
        assert h.indexer.run_once()["state"] == "paused_visibility"
        assert "embed_images" not in h.sidecar.calls and not rows(h)
        assert h.c.get("/api/v1/m/ai/status", headers=h.dev).status_code == 423
    finally:
        h.close()


def test_results_are_discarded_if_visibility_expires_mid_batch(ai):
    seed(ai, ["red", "blue"])
    ai.enable()
    ai.sidecar.on_embed = lambda: ai.hub.db.run("DELETE FROM kv WHERE key='visibility_verified_at'")
    assert ai.indexer.run_once()["state"] == "paused_visibility"
    assert not rows(ai)


def test_hidden_and_thumbless_assets_are_never_sent(ai):
    ai.index_assets(3)
    ai.put_thumb(asset_id(0), thumb("red"))
    ai.put_thumb(asset_id(1), thumb("blue"))
    ai.hide(asset_id(1))
    ai.enable()
    seen = []
    ai.sidecar.on_embed = lambda: seen.append(True)
    ai.drain()
    assert rows(ai) == {asset_id(0)} and len(seen) == 1


def test_new_thumbnail_is_re_embedded(ai):
    seed(ai, ["red"])
    ai.enable()
    ai.drain()
    ai.put_thumb(asset_id(0), thumb("green"))
    ai.drain()
    v = np.frombuffer(ai.hub.db.one("SELECT vec FROM ai_embeddings")[0], "<f2")
    assert int(np.argmax(v)) == TAGS.index("green")


def test_failures_back_off_and_retry(ai):
    seed(ai, [("red", "bad")])
    ai.enable()
    ai.drain()
    f = ai.hub.db.one("SELECT * FROM ai_failures")
    assert f["attempts"] == 1 and f["next_attempt_at"] > time.time() + 60
    ai.sidecar.calls.clear()
    ai.drain()
    assert "embed_images" not in ai.sidecar.calls  # backing off
    ai.hub.db.run("UPDATE ai_failures SET next_attempt_at=0")
    ai.drain()
    assert ai.hub.db.one("SELECT attempts FROM ai_failures")[0] == 2


def test_sidecar_down_then_back(ai):
    seed(ai, ["red"])
    ai.enable()
    ai.sidecar.down = True
    assert ai.indexer.run_once()["state"] == "sidecar_unavailable"
    ai.sidecar.down = False
    ai.drain()
    assert rows(ai) == {asset_id(0)}


def test_deleted_assets_are_garbage_collected(ai):
    seed(ai, ["red", "blue"])
    ai.enable()
    ai.drain()
    r = ai.c.post("/api/v1/connector/index", headers=ai.conn, json={"assets": [], "deleted_ids": [asset_id(1)]})
    assert r.status_code == 200
    assert ai.indexer.collect_garbage() == 1
    assert rows(ai) == {asset_id(0)}


# ---- routes -------------------------------------------------------------------------------------------------------
def test_routes_are_visual_and_device_only(ai):
    seed(ai, ["red"])
    ai.enable()
    ai.drain()
    assert ai.c.get("/api/v1/m/ai/search?q=red", headers=ai.dev).status_code == 200
    assert ai.c.get("/api/v1/m/ai/search?q=red", headers=ai.conn).status_code == 403
    assert ai.c.get("/api/v1/m/ai/search?q=red").status_code == 401
    ai.hub.db.run("DELETE FROM kv WHERE key='visibility_verified_at'")
    for path in ("/search?q=red", f"/similar/{asset_id(0)}", "/duplicates", "/blurry", "/status"):
        assert ai.c.get(f"/api/v1/m/ai{path}", headers=ai.dev).status_code == 423, path


def test_text_search_ranks_and_filters(ai):
    seed(ai, ["red", "dog", "beach", ("dog", "jitter")])
    ai.enable()
    ai.drain()
    r = ai.c.get("/api/v1/m/ai/search?q=a%20dog%20running&limit=2", headers=ai.dev)
    assert r.status_code == 200
    body = r.json()
    assert body["model"] == MODEL
    assert {x["id"] for x in body["items"]} == {asset_id(1), asset_id(3)}
    assert body["items"][0]["score"] >= body["items"][1]["score"]
    assert set(body["items"][0]) == {"id", "created_at", "media_type", "width", "height", "duration_s", "favorite",
                                     "score"}
    # a hide drops the cache and the result at once
    ai.hide(asset_id(1))
    ids = [x["id"] for x in ai.c.get("/api/v1/m/ai/search?q=dog", headers=ai.dev).json()["items"]]
    assert asset_id(1) not in ids and ids[0] == asset_id(3)


def test_search_rechecks_sql_even_with_a_stale_cache(ai):
    seed(ai, ["dog", "red"])
    ai.enable()
    ai.drain()
    ai.c.get("/api/v1/m/ai/search?q=dog", headers=ai.dev)  # cache loaded
    # a tombstone written behind the module's back: the cache is not told, the SQL re-check still excludes it
    ai.hub.db.run("INSERT INTO hidden_tombstones(id,revoke_seq,created_at,generation) VALUES(?,?,?,?)",
                  (asset_id(0), 999, "2026-11-27T00:00:00.000Z", 1))
    ids = [x["id"] for x in ai.c.get("/api/v1/m/ai/search?q=dog", headers=ai.dev).json()["items"]]
    assert asset_id(0) not in ids


def test_search_errors(tmp_path, sock_dir, ai):
    assert ai.c.get("/api/v1/m/ai/search?q=dog", headers=ai.dev).json()["error"]["code"] == "ai_disabled"
    ai.enable()
    assert ai.c.get("/api/v1/m/ai/search?q=", headers=ai.dev).status_code == 400
    assert ai.c.get("/api/v1/m/ai/search?q=" + "x" * 300, headers=ai.dev).status_code == 400
    assert ai.c.get("/api/v1/m/ai/search?q=%20%20", headers=ai.dev).status_code == 400
    assert ai.c.get("/api/v1/m/ai/search?q=dog", headers=ai.dev).json() == {"items": [], "model": MODEL}
    ai.sidecar.down = True
    ai.mod.ai_state["indexer"].client._hello = None
    r = ai.c.get("/api/v1/m/ai/search?q=dog", headers=ai.dev)
    assert r.status_code == 503 and r.json()["error"]["code"] == "ai_unavailable"


def test_unconfigured_sidecar(tmp_path, sock_dir):
    h = AiHub(tmp_path, sock_dir, sidecar=False)
    try:
        h.enable()
        assert h.c.get("/api/v1/m/ai/search?q=dog", headers=h.dev).status_code == 503
        st = h.c.get("/api/v1/m/ai/status", headers=h.dev).json()
        assert st["sidecar"] == "unavailable" and st["enabled"] is True
        assert h.indexer.run_once()["state"] == "sidecar_unconfigured"
    finally:
        h.close()


def test_similar(ai):
    seed(ai, ["cat", ("cat", "jitter"), "car", "tree"])
    ai.enable()
    ai.drain()
    items = ai.c.get(f"/api/v1/m/ai/similar/{asset_id(0)}?limit=3", headers=ai.dev).json()["items"]
    assert items[0]["id"] == asset_id(1) and asset_id(0) not in [x["id"] for x in items]
    unknown = asset_id(999)
    r = ai.c.get(f"/api/v1/m/ai/similar/{unknown}", headers=ai.dev)
    assert r.status_code == 404 and unknown not in r.text
    ai.hide(asset_id(1))
    r = ai.c.get(f"/api/v1/m/ai/similar/{asset_id(1)}", headers=ai.dev)
    assert r.status_code == 404 and asset_id(1) not in r.text
    ai.index_assets(1, start=50)
    r = ai.c.get(f"/api/v1/m/ai/similar/{asset_id(50)}", headers=ai.dev)
    assert r.status_code == 409 and r.json()["error"]["code"] == "pending"


def test_duplicates_and_blurry_are_lists_only(ai):
    seed(ai, ["beach", ("beach", "variant"), ("beach", "variant2 jitter"), "car", ("tree", "blur=3"),
              ("tree", "blur=40;variant")])
    ai.enable()
    ai.drain()
    n_assets = ai.hub.db.one("SELECT COUNT(*) FROM assets")[0]
    body = ai.c.get("/api/v1/m/ai/duplicates", headers=ai.dev).json()
    groups = [sorted(x["id"] for x in g["items"]) for g in body["groups"]]
    assert groups[0] == sorted(asset_id(i) for i in range(3))
    assert sorted([asset_id(4), asset_id(5)]) in groups
    assert all(asset_id(3) not in g for g in groups) and body["next_offset"] is None
    blurry = ai.c.get("/api/v1/m/ai/blurry?threshold=50", headers=ai.dev).json()
    assert [x["id"] for x in blurry["items"]] == [asset_id(4), asset_id(5)]
    assert blurry["items"][0]["blur"] == 3.0
    # hiding one member shrinks the group; a group of one disappears
    ai.hide(asset_id(5))
    groups = [sorted(x["id"] for x in g["items"]) for g in
              ai.c.get("/api/v1/m/ai/duplicates", headers=ai.dev).json()["groups"]]
    assert all(asset_id(5) not in g and asset_id(4) not in g for g in groups)
    assert ai.hub.db.one("SELECT COUNT(*) FROM assets")[0] == n_assets - 1  # only the hide removed anything


def test_duplicate_banding_finds_every_pair_within_threshold():
    rng = np.random.default_rng(3)
    n = 400
    base = rng.integers(0, 2**63, n, dtype=np.int64)
    ph = base.copy()
    ph[1::2] = base[0::2] ^ np.int64(0b1011001)  # 4 bits apart
    mat = np.tile(np.eye(1, 8, 0, dtype=np.float32), (n, 1))
    groups = aimod.duplicate_groups([str(i) for i in range(n)], mat, ph, np.ones(n, bool))
    pairs = {tuple(sorted(g)) for g in groups if len(g) == 2}
    assert {(i, i + 1) for i in range(0, n, 2)} <= pairs


def test_status_settings_and_wipe(ai):
    seed(ai, ["red", ("blue", "bad")])
    st = ai.c.get("/api/v1/m/ai/status", headers=ai.dev).json()
    assert st == {"enabled": False, "sidecar": "ready", "model": MODEL, "state": "idle", "indexed": 0,
                  "eligible": 2, "faces": "not_available"}
    assert ai.c.put("/api/v1/m/ai/settings", headers=ai.dev, json={"enabled": "yes", "x": 1}).status_code == 400
    ai.enable()
    ai.drain()
    assert ai.c.get("/api/v1/m/ai/status", headers=ai.dev).json()["indexed"] == 1
    r = ai.c.delete("/api/v1/m/ai/index", headers=ai.dev)
    assert r.status_code == 200 and r.json() == {"deleted": 2}
    assert not rows(ai) and not rows(ai, "ai_failures")
    assert ai.c.get("/api/v1/m/ai/search?q=red", headers=ai.dev).json()["items"] == []
    ai.c.put("/api/v1/m/ai/settings", headers=ai.dev, json={"enabled": False})
    assert ai.indexer.run_once()["state"] == "disabled"


# ---- sidecar client ----------------------------------------------------------------------------------------------
def test_client_refuses_unsafe_sockets(ai, sock_dir):
    client = aimod.SidecarClient(ai.sock)
    assert client.hello()["model"] == MODEL
    os.chmod(ai.sock, 0o660)
    with pytest.raises(aimod.SidecarError, match="0600"):
        client.hello(refresh=True)
    os.chmod(ai.sock, 0o600)
    link = os.path.join(sock_dir, "link.sock")
    os.symlink(ai.sock, link)
    with pytest.raises(aimod.SidecarError, match="not a socket"):
        aimod.SidecarClient(link).hello()
    regular = os.path.join(sock_dir, "file.sock")
    open(regular, "w").close()
    with pytest.raises(aimod.SidecarError, match="not a socket"):
        aimod.SidecarClient(regular).hello()
    with pytest.raises(aimod.SidecarError, match="missing"):
        aimod.SidecarClient(os.path.join(sock_dir, "none.sock")).hello()


def test_client_rejects_malformed_responses(sock_dir):
    path = os.path.join(sock_dir, "evil.sock")
    srv = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    old = os.umask(0o177)
    srv.bind(path)
    os.umask(old)
    srv.listen(4)
    answers = [b"\xff\xff\xff\xff", aimod.encode_frame({"ok": True, "model": "m", "dim": 3}),
               aimod.encode_frame({"ok": True, "model": "m", "dim": 16}, [b"x" * 8])]

    def serve():
        for a in answers:
            conn, _ = srv.accept()
            try:
                aimod.read_frame(conn)
                conn.sendall(a)
            finally:
                conn.close()

    t = threading.Thread(target=serve, daemon=True)
    t.start()
    c = aimod.SidecarClient(path, timeout=5)
    with pytest.raises(aimod.SidecarError, match="bad header length"):
        c.hello()
    with pytest.raises(aimod.SidecarError, match="bad hello"):
        c.hello()
    c._hello = {"model": "m", "dim": 16, "device": "cpu"}
    with pytest.raises(aimod.SidecarError, match="bad vector"):
        c.embed_text("dog")
    t.join(5)
    srv.close()


def test_builtin_registration_is_off_by_default(monkeypatch, tmp_path):
    from cloudbridge_hub.config import Settings
    from cloudbridge_hub.modules import REGISTRY, ModuleRegistry
    monkeypatch.delenv("CB_AI_ENABLED", raising=False)
    monkeypatch.delenv("CB_AI_SOCKET", raising=False)
    s = Settings()
    assert s.ai_enabled is False and s.ai_socket == ""
    assert aimod.ensure_registered(ModuleRegistry(), s) is None
    hub = Hub(tmp_path)                                        # default hub: no ai module, no ai tables
    assert "ai" not in REGISTRY.ids()
    assert hub.db.one("SELECT COUNT(*) AS n FROM sqlite_master WHERE name LIKE 'ai_%'")["n"] == 0
    monkeypatch.setenv("CB_AI_ENABLED", "true")
    monkeypatch.setenv("CB_AI_SOCKET", "/run/cb-ai/ai.sock")
    s = Settings()
    assert s.ai_enabled is True and s.ai_socket == "/run/cb-ai/ai.sock"
    reg = ModuleRegistry()
    mod = aimod.ensure_registered(reg, s)
    assert mod is not None and reg.ids() == ["ai"] and aimod.ensure_registered(reg, s) is mod


# ---- Latency target: < 500 ms per query over 112k synthetic embeddings ----------------------------------------------
def test_search_latency_112k(tmp_path, sock_dir):
    h = AiHub(tmp_path, sock_dir)
    try:
        # Realistic matrix size: the production model (SigLIP 2 base) has 768 dims. Measures the hub path end to end
        # (HTTP, auth and visibility gate, query embedding call, matrix product, top-k, SQL re-check, summaries).
        n, big = 112_000, 768
        assets = synth_assets(n)
        cols = ("id", "created_at", "media_type", "subtypes", "width", "height", "favorite", "has_thumb",
                "updated_at")
        rng = np.random.default_rng(5)
        with h.hub.db.tx() as c:
            c.executemany(f"INSERT INTO assets({','.join(cols)}) VALUES({','.join('?' * len(cols))})",
                          [(a["id"], a["created_at"], a["media_type"], "[]", a["width"], a["height"],
                            int(a["favorite"]), 1, a["created_at"]) for a in assets])
            for s in range(0, n, 10_000):
                m = rng.standard_normal((min(10_000, n - s), big)).astype(np.float32)
                m /= np.linalg.norm(m, axis=1, keepdims=True)
                m = m.astype("<f2")
                c.executemany("INSERT INTO ai_embeddings(asset_id,model,dim,vec,phash,blur,created_at) "
                              "VALUES(?,?,?,?,?,?,0)",
                              [(assets[s + i]["id"], MODEL, big, m[i].tobytes(), i, 100.0) for i in range(len(m))])
        h.enable()
        # The fake sidecar's vectors are 16-dim; make the module see a 768-dim model (query from the same RNG).
        client = h.indexer.client
        client._hello = {"model": MODEL, "dim": big, "device": "cpu"}
        q = rng.standard_normal(big).astype(np.float32)
        client.embed_text = lambda text: q / np.linalg.norm(q)
        t = time.perf_counter()
        r = h.c.get("/api/v1/m/ai/search?q=dog&limit=50", headers=h.dev)
        cold = time.perf_counter() - t
        assert r.status_code == 200 and len(r.json()["items"]) == 50
        lat = []
        for _ in range(20):
            t = time.perf_counter()
            r = h.c.get("/api/v1/m/ai/search?q=dog&limit=50", headers=h.dev)
            lat.append(time.perf_counter() - t)
            assert r.status_code == 200
        lat.sort()
        median, p95 = lat[len(lat) // 2], lat[int(0.95 * (len(lat) - 1))]
        print(f"\nAI search over {n} x {big}: cold {cold * 1000:.0f} ms, warm median {median * 1000:.1f} ms, "
              f"p95 {p95 * 1000:.1f} ms")
        assert p95 < 0.5
        assert cold < 5.0
    finally:
        h.close()
