# SPDX-FileCopyrightText: 2026 CloudBridge contributors
# SPDX-License-Identifier: AGPL-3.0-only

"""Contributor dev environment (deploy/dev, tools/devenv): the synthetic dataset generator and the mock connector.

The mock connector runs against an in-process hub through a TestClient transport, so these tests exercise the real
connector protocol end to end: pairing as `connector`, the visibility sweep (hidden synthetic items become
tombstones), the chunked index, thumbnails, fetch jobs, module sync, device backups and the Hidden-album relay.
All data is synthetic."""

from __future__ import annotations

import hashlib
import re
import sys
from datetime import date
from pathlib import Path

import pytest

REPO = Path(__file__).resolve().parents[2]
DEVENV = REPO / "tools" / "devenv"
if not (DEVENV / "mock_connector.py").exists():  # e.g. the hub directory exported on its own
    pytest.skip("tools/devenv is not present next to hub/", allow_module_level=True)
sys.path.insert(0, str(DEVENV))

import mock_connector as mc  # noqa: E402
import synthetic_dataset as sd  # noqa: E402
from conftest import Hub, sha  # noqa: E402
from test_private import (SESSION, DeviceCall, open_session, pair_private,  # noqa: E402
                          wait_registered)

ID26 = re.compile(r"[a-z2-7]{26}")
ANCHOR = date(2026, 11, 1)


def transport(client):
    def call(method, path, body=None, headers=None, timeout=60):
        r = client.request(method, path, content=body, headers=headers or {})
        return r.status_code, {k.lower(): v for k, v in r.headers.items()}, r.content
    return call


def dev_hub(tmp_path, **over) -> Hub:
    """The dev compose settings: modules on, Private gallery on with scope synthetic, visibility NOT pre-verified
    (the mock connector's own sweep must open the 423 gate)."""
    over.setdefault("modules_enabled", "calendar,contacts,reminders")
    over.setdefault("private_gallery_enabled", True)
    over.setdefault("private_scope_raw", "synthetic")
    return Hub(tmp_path, verified=False, **over)


@pytest.fixture
def env(tmp_path):
    hub = dev_hub(tmp_path)
    lib = sd.SyntheticLibrary(seed=7, photos=120, hidden=4, modules_anchor=ANCHOR)
    conn = mc.MockConnector(lib, transport(hub.client))
    conn.pair(hub.code("connector"))
    _, dev = hub.pair("device")
    yield hub, lib, conn, dev
    hub.client.close()
    hub.db.close()


def all_assets(hub, dev, limit=37, **params) -> list[dict]:
    items, cursor = [], None
    while True:
        q = {"limit": limit, **params, **({"cursor": cursor} if cursor else {})}
        r = hub.client.get("/api/v1/assets", headers=dev, params=q)
        assert r.status_code == 200, r.text
        items += r.json()["items"]
        cursor = r.json()["next_cursor"]
        if not cursor:
            return items


# ---------------------------------------------------------------------------------------------------------------------
# dataset generator
# ---------------------------------------------------------------------------------------------------------------------
def test_dataset_is_deterministic():
    a = sd.SyntheticLibrary(seed=3, photos=200, hidden=5, modules_anchor=ANCHOR)
    b = sd.SyntheticLibrary(seed=3, photos=200, hidden=5, modules_anchor=ANCHOR)
    assert a.index_batches() == b.index_batches()
    assert a.albums() == b.albums()
    assert a.hidden_ordinary_ids() == b.hidden_ordinary_ids()
    assert a.private_list(0, 500) == b.private_list(0, 500)
    for m in mc.MODULES:
        assert a.module_chunks(m) == b.module_chunks(m)
    assert a.token() == b.token()
    for i in (0, 57, 199):  # separate objects, so nothing comes from the media cache
        pa, pb = a.visible[i], b.visible[i]
        assert a.thumb(pa) == b.thumb(pb) and a.preview(pa) == b.preview(pb)
    assert a.original(a.hidden_items[0]) == b.original(b.hidden_items[0])


def test_dataset_seed_and_size_behaviour():
    a = sd.SyntheticLibrary(seed=3, photos=200)
    c = sd.SyntheticLibrary(seed=4, photos=200)
    assert not {p.id for p in a.visible} & {p.id for p in c.visible}
    assert a.token() != c.token()
    small = sd.SyntheticLibrary(seed=3, photos=50)
    # A photo depends only on (seed, n): growing the library for paging tests keeps the first items unchanged.
    assert [p.index_record() for p in small.visible] == [p.index_record() for p in a.visible[:50]]
    with pytest.raises(ValueError):
        sd.SyntheticLibrary(photos=sd.MAX_PHOTOS + 1)
    big = sd.SyntheticLibrary(seed=1, photos=sd.MAX_PHOTOS, hidden=0)
    assert len({p.id for p in big.visible}) == sd.MAX_PHOTOS


def test_dataset_content_is_synthetic_and_well_formed():
    lib = sd.SyntheticLibrary(seed=1, photos=500, hidden=6, modules_anchor=ANCHOR)
    ids = [p.id for p in lib.visible]
    assert len(set(ids)) == 500 and all(ID26.fullmatch(i) for i in ids)
    hidden = set(lib.hidden_ordinary_ids())
    assert len(hidden) == 6 and not hidden & set(ids)
    assert all(ID26.fullmatch(p.private_id) and p.private_id not in hidden | set(ids) for p in lib.hidden_items)
    assert all(it["synthetic"] is True for it in lib.private_list(0, 500)["items"])
    assert len({p.created_at[:4] for p in lib.visible}) >= 4  # spread over years
    assert 10 < sum(p.favorite for p in lib.visible) < 100
    _, members = lib.albums()
    assert all(m in set(ids) for ms in members.values() for m in ms)
    for p in (lib.visible[0], lib.visible[1], lib.hidden_items[0]):
        for data, edge in ((lib.thumb(p), 256), (lib.preview(p), 1600)):
            assert data[:3] == b"\xff\xd8\xff" and data.endswith(b"\xff\xd9") and b"CloudBridge synthetic" in data
            assert max(sd.jpeg_size(data)) == edge
    con = lib.contacts()["contacts"]
    emails = [e["value"] for c in con for e in c["emails"]]
    phones = [x["value"] for c in con for x in c["phones"]]
    assert emails and all(e.endswith("@example.com") for e in emails)
    assert phones and all(re.fullmatch(r"\+1 555-01\d\d", x) for x in phones)
    for m in mc.MODULES:
        for chunk in lib.module_chunks(m):
            assert len(mc.json.dumps(chunk)) <= 56 * 1024


# ---------------------------------------------------------------------------------------------------------------------
# mock connector against an in-process hub
# ---------------------------------------------------------------------------------------------------------------------
def test_library_browsable_through_the_device_api(env):
    hub, lib, conn, dev = env
    # Deny by default: nothing visual before the connector's first final sweep.
    assert hub.client.get("/api/v1/assets", headers=dev).status_code == 423
    res = conn.bootstrap()
    assert res["sweep_verified"] is True and res["tombstones"] == 4
    assert res["indexed"] == 120 and res["thumbs"] == 120
    assert res["modules"] == {"calendar": True, "contacts": True, "reminders": True}

    status = hub.client.get("/api/v1/status", headers=dev).json()
    assert status["connector"]["online"] is True and status["library"]["assets"] == 120

    items = all_assets(hub, dev)
    assert [i["id"] for i in items] == [p.id for p in sorted(lib.visible, key=lambda p: (p.created_at, p.id),
                                                             reverse=True)]
    assert all(i["has_thumb"] for i in items)
    for i in items[:5]:
        r = hub.client.get(f"/api/v1/assets/{i['id']}/thumb", headers=dev)
        assert r.status_code == 200 and r.content == lib.thumb(lib.by_id(i["id"]))
    favs = all_assets(hub, dev, filter="favorites")
    assert {i["id"] for i in favs} == {p.id for p in lib.visible if p.favorite}
    albums = hub.client.get("/api/v1/albums", headers=dev).json()["albums"]
    assert {"Holidays (synthetic)", "Favorites", "Projects (synthetic)"} <= {a["title"] for a in albums}

    # A second pass sends nothing new (the cursor token matches).
    assert conn.index() == 0 and conn.upload_thumbs() == 0


def test_preview_and_original_jobs_are_answered(env):
    hub, lib, conn, dev = env
    conn.bootstrap()
    p = lib.visible[10]
    for kind, expected in (("preview", lib.preview(p)), ("original", lib.original(p))):
        r = hub.client.get(f"/api/v1/assets/{p.id}/{kind}", headers=dev)
        assert r.status_code == 202, r.text
        assert conn.process_jobs(wait=0) >= 1
        r = hub.client.get(f"/api/v1/assets/{p.id}/{kind}", headers=dev)
        assert r.status_code == 200 and r.content == expected
    assert r.headers["x-content-sha256"] == sha(lib.original(p))


def test_hidden_synthetic_items_never_reach_the_ordinary_index(env):
    hub, lib, conn, dev = env
    # Even a connector that wrongly indexes the hidden items cannot make them visible after the sweep.
    conn.bootstrap()
    leaked = [p.index_record() for p in lib.hidden_items]
    r = hub.client.post("/api/v1/connector/index", headers={"Authorization": f"Bearer {conn.token}"},
                        json={"assets": leaked})
    assert r.status_code == 200 and r.json()["dropped_hidden"] == len(leaked)
    hidden = set(lib.hidden_ordinary_ids()) | {p.private_id for p in lib.hidden_items}
    listed = {i["id"] for i in all_assets(hub, dev)}
    assert listed and not listed & hidden
    for album in hub.client.get("/api/v1/albums", headers=dev).json()["albums"]:
        ids = {i["id"] for i in all_assets(hub, dev, album_id=album["id"])}
        assert not ids & hidden
    for hid in lib.hidden_ordinary_ids():
        assert hub.client.get(f"/api/v1/assets/{hid}", headers=dev).status_code == 404
        assert hub.client.get(f"/api/v1/assets/{hid}/thumb", headers=dev).status_code == 404
    search = hub.client.get("/api/v1/search", headers=dev, params={"q": "synthetic", "limit": 500}).json()["items"]
    assert not {i["id"] for i in search} & hidden


def test_modules_serve_synthetic_data(env):
    hub, lib, conn, dev = env
    conn.bootstrap(thumbs=False)
    cal = lib.calendar()
    r = hub.client.get("/api/v1/m/calendar/events", headers=dev,
                       params={"from": cal["window_start"], "to": "2027-09-01T00:00:00Z", "limit": 5000})  # <= 400 days
    assert r.status_code == 200, r.text
    events = r.json()["events"]
    assert events and any(e["title"] == "Team sync (synthetic)" for e in events)
    assert {e["id"] for e in events} <= {e["id"] for e in cal["events"]}
    contacts = hub.client.get("/api/v1/m/contacts/contacts", headers=dev, params={"limit": 500}).json()["items"]
    assert len(contacts) == len(lib.contacts()["contacts"])
    assert all(c["primary_email"].endswith("@example.com") for c in contacts if c["primary_email"])
    items = hub.client.get("/api/v1/m/reminders/items", headers=dev, params={"status": "all", "limit": 500}).json()
    assert len(items["items"]) == len(lib.reminders()["reminders"])
    # Pull-to-refresh: the hub creates a calendar.refresh task, the mock answers it by syncing again.
    r = hub.client.post("/api/v1/m/calendar/refresh", headers=dev)
    assert r.status_code == 202, r.text
    assert conn.process_jobs(wait=0) == 1 and conn.stats["tasks"] == 1
    assert hub.client.get(f"/api/v1/tasks/{r.json()['task_id']}", headers=dev).json()["state"] == "done"


def test_device_backup_is_imported_as_a_new_asset(env):
    hub, lib, conn, dev = env
    conn.bootstrap(thumbs=False)
    data = sd.render(lib.visible[0], 64, 48, label="UPLOAD").to_jpeg()
    r = hub.client.post("/api/v1/uploads", headers=dev, json={
        "sha256": sha(data), "size": len(data), "filename": "synthetic.jpg", "mime": "image/jpeg",
        "captured_at": "2026-11-25T10:00:00Z", "media_type": "image", "device_media_id": "m1"})
    uid = r.json()["upload_id"]
    assert hub.client.put(f"/api/v1/uploads/{uid}/chunk?offset=0", content=data, headers={
        **dev, "X-Chunk-SHA256": sha(data), "Content-Type": "application/octet-stream"}).status_code == 200
    assert hub.client.post(f"/api/v1/uploads/{uid}/complete", headers=dev).json()["state"] == "import_queued"
    assert conn.process_jobs(wait=0) == 1
    up = hub.client.get(f"/api/v1/uploads/{uid}", headers=dev).json()
    assert up["state"] == "asset_confirmed" and ID26.fullmatch(up["photos_asset_id"])
    assert up["photos_asset_id"] in {i["id"] for i in all_assets(hub, dev)}
    # Its original is the uploaded file, byte for byte.
    assert hub.client.get(f"/api/v1/assets/{up['photos_asset_id']}/original", headers=dev).status_code == 202
    conn.process_jobs(wait=0)
    r = hub.client.get(f"/api/v1/assets/{up['photos_asset_id']}/original", headers=dev)
    assert r.status_code == 200 and hashlib.sha256(r.content).hexdigest() == sha(data)


def test_hidden_album_relay_serves_only_the_synthetic_hidden_items(env):
    hub, lib, conn, _ = env
    pdev, key = pair_private(hub)
    conn.bootstrap(thumbs=False)
    sess = open_session(hub, pdev, key)
    call = DeviceCall(hub, sess, "/api/v1/private/assets?limit=500")
    call.start()
    wait_registered(hub, 1)
    assert conn.process_jobs(wait=5) == 1
    r = call.result()
    assert r.status_code == 200, r.text
    body = r.json()
    assert body["scope"] == "synthetic" and body["total"] == 4
    assert [i["id"] for i in body["items"]] == [i["id"] for i in lib.private_list(0, 500)["items"]]
    pid = body["items"][0]["id"]
    call = DeviceCall(hub, sess, f"/api/v1/private/assets/{pid}/thumb")
    call.start()
    wait_registered(hub, 1)
    conn.process_jobs(wait=5)
    r = call.result()
    assert r.status_code == 200 and r.content == lib.thumb(lib.by_private_id(pid), 384)
    assert r.headers["cache-control"] == "no-store, private" and SESSION not in r.headers


# ---------------------------------------------------------------------------------------------------------------------
# the dev bootstrap stays out of production
# ---------------------------------------------------------------------------------------------------------------------
def test_dev_bootstrap_is_not_part_of_production():
    """Auto-pairing in deploy/dev uses the existing admin CLI on the dev data volume; no hub code path exists for it.
    The production compose files must not mount the dev tools or run the mock, and the dev hub binds loopback only."""
    # deploy/compose.yaml is the public production file; hub/compose.yaml exists only in the private repository.
    prods = [p for p in (REPO / "hub" / "compose.yaml", REPO / "deploy" / "compose.yaml") if p.exists()]
    assert REPO / "deploy" / "compose.yaml" in prods
    for prod in prods:
        text = prod.read_text()
        assert "devenv" not in text and "mock-connector" not in text and "mock_connector" not in text
    hub_src = "\n".join(p.read_text() for p in (REPO / "hub" / "cloudbridge_hub").rglob("*.py"))
    assert "CB_DEV_MODE" not in hub_src and "mock_connector" not in hub_src
    dev = (REPO / "deploy" / "dev" / "compose.yaml").read_text()
    ports = re.findall(r'^\s*-\s*"([^"]*CB_DEV_PORT[^"]*)"\s*$', dev, re.M)  # the only published port
    assert len(ports) == 1 and ports[0].startswith("127.0.0.1:"), ports
    assert "0.0.0.0:" not in dev and "CB_DEV_MODE" not in dev
