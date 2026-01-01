# SPDX-FileCopyrightText: 2026 CloudBridge contributors
# SPDX-License-Identifier: AGPL-3.0-only

from collections import Counter

from conftest import JPEG, asset_id, synth_assets


def index(hub, conn, assets=(), **extra):
    r = hub.client.post("/api/v1/connector/index", headers=conn, json={"assets": list(assets), **extra})
    assert r.status_code == 200, r.text
    return r.json()


def walk(hub, dev, limit, **params):
    items, cursor, pages = [], None, 0
    while True:
        q = {"limit": limit, **params}
        if cursor:
            q["cursor"] = cursor
        r = hub.client.get("/api/v1/assets", headers=dev, params=q)
        assert r.status_code == 200, r.text
        body = r.json()
        assert len(body["items"]) <= limit
        items += body["items"]
        pages += 1
        cursor = body["next_cursor"]
        if not cursor:
            return items, pages


def test_pagination_complete_and_ordered(paired):
    hub, dev, conn = paired
    assets = synth_assets(1234, same_time_every=3)  # timestamp ties every 3 assets
    for i in range(0, len(assets), 500):
        index(hub, conn, assets[i:i + 500])
    items, pages = walk(hub, dev, 100)
    assert pages == 13
    ids = [x["id"] for x in items]
    assert len(ids) == 1234 and len(set(ids)) == 1234
    keys = [(x["created_at"], x["id"]) for x in items]
    assert keys == sorted(keys, reverse=True)
    # hub-computed flags ignore the connector's values
    assert all(x["has_thumb"] is False and x["original_cached"] is False for x in items)


def test_pagination_limit_bounds(paired):
    hub, dev, conn = paired
    index(hub, conn, synth_assets(10))
    assert hub.client.get("/api/v1/assets?limit=501", headers=dev).status_code == 400
    assert hub.client.get("/api/v1/assets?limit=0", headers=dev).status_code == 400
    assert hub.client.get("/api/v1/assets?cursor=garbage!!", headers=dev).status_code == 400
    r = hub.client.get("/api/v1/assets?limit=10", headers=dev).json()
    assert len(r["items"]) == 10 and r["next_cursor"] is None


def test_filters(paired):
    hub, dev, conn = paired
    assets = synth_assets(300)
    index(hub, conn, assets)
    exp = {
        "videos": sum(a["media_type"] == "video" for a in assets),
        "favorites": sum(a["favorite"] for a in assets),
        "screenshots": sum("screenshot" in a["subtypes"] for a in assets),
        "live": sum("live" in a["subtypes"] for a in assets),
    }
    for f, n in exp.items():
        items, _ = walk(hub, dev, 37, filter=f)
        assert len(items) == n, f
    assert hub.client.get("/api/v1/assets?filter=bogus", headers=dev).status_code == 400


def test_year_month_and_by_month(paired):
    hub, dev, conn = paired
    assets = synth_assets(500)
    index(hub, conn, assets)
    months = Counter((int(a["created_at"][:4]), int(a["created_at"][5:7])) for a in assets)
    body = hub.client.get("/api/v1/assets/summary/by-month", headers=dev).json()
    got = {(m["year"], m["month"]): m["count"] for m in body["months"]}
    assert got == dict(months)
    ym = [(m["year"], m["month"]) for m in body["months"]]
    assert ym == sorted(ym, reverse=True)
    y, m = next(iter(months))
    items, _ = walk(hub, dev, 50, year=y, month=m)
    assert len(items) == months[(y, m)]
    # cover is the newest asset of the month
    first = hub.client.get("/api/v1/assets", headers=dev, params={"year": y, "month": m, "limit": 1}).json()
    assert body["months"][ym.index((y, m))]["cover_id"] == first["items"][0]["id"]
    items_y, _ = walk(hub, dev, 200, year=y)
    assert len(items_y) == sum(n for (yy, _), n in months.items() if yy == y)
    # cache invalidated by new index data
    index(hub, conn, synth_assets(1, start=10_000))
    body2 = hub.client.get("/api/v1/assets/summary/by-month", headers=dev).json()
    assert sum(m["count"] for m in body2["months"]) == 501


def test_detail_nullable_fields_and_coalesce(paired):
    hub, dev, conn = paired
    a = synth_assets(1)[0]
    a["location"] = None
    index(hub, conn, [a])
    d = hub.client.get(f"/api/v1/assets/{a['id']}", headers=dev).json()
    for k in ("filename", "uti", "file_size", "exif", "location"):
        assert d[k] is None
    assert d["album_ids"] == []
    a2 = dict(a, filename="IMG_0001.HEIC", uti="public.heic", file_size=1234,
              exif={"make": "Apple", "model": "iPhone", "lens": None, "iso": 100, "exposure": "1/120",
                    "aperture": 1.8, "focal_length": 6.9},
              location={"lat": 1.5, "lon": 2.5})
    index(hub, conn, [a2])
    d = hub.client.get(f"/api/v1/assets/{a['id']}", headers=dev).json()
    assert d["filename"] == "IMG_0001.HEIC" and d["file_size"] == 1234 and d["exif"]["make"] == "Apple"
    assert d["location"] == {"lat": 1.5, "lon": 2.5}
    # a later bulk record with nulls does not erase filled-in detail fields
    index(hub, conn, [a])
    d = hub.client.get(f"/api/v1/assets/{a['id']}", headers=dev).json()
    assert d["filename"] == "IMG_0001.HEIC" and d["exif"]["model"] == "iPhone"
    assert hub.client.get("/api/v1/assets/NOPE", headers=dev).status_code == 404
    assert hub.client.get("/api/v1/assets/..%2F..%2Fetc", headers=dev).status_code in (400, 404)


def test_albums_members_and_filter(paired):
    hub, dev, conn = paired
    assets = synth_assets(50)
    ids = [a["id"] for a in assets]
    index(hub, conn, assets, albums=[{"id": "ALB1", "title": "Trip", "kind": "album", "parent_id": "FOLD1",
                                      "cover_id": ids[0]},
                                     {"id": "FOLD1", "title": "Folder", "kind": "folder"}],
          album_members={"ALB1": ids[:20]})
    albums = {a["id"]: a for a in hub.client.get("/api/v1/albums", headers=dev).json()["albums"]}
    assert albums["ALB1"]["count"] == 20 and albums["ALB1"]["parent_id"] == "FOLD1"
    assert albums["FOLD1"]["count"] == 0
    items, _ = walk(hub, dev, 7, album_id="ALB1")
    assert {x["id"] for x in items} == set(ids[:20])
    # replacement semantics
    index(hub, conn, [], album_members={"ALB1": ids[40:45]})
    items, _ = walk(hub, dev, 7, album_id="ALB1")
    assert {x["id"] for x in items} == set(ids[40:45])
    assert hub.client.get(f"/api/v1/assets/{ids[41]}", headers=dev).json()["album_ids"] == ["ALB1"]


def test_album_kinds_and_large_smart_album(paired):
    hub, dev, conn = paired
    assets = synth_assets(1000)
    index(hub, conn, assets)
    # ~20k member ids in one request (smart albums can exceed 10k); unknown ids are stored harmlessly
    members = [a["id"] for a in assets] + [asset_id(100_000 + i) for i in range(19_000)]
    index(hub, conn, [], albums=[{"id": "SMARTFAV", "title": "Favorites", "kind": "smart"},
                                 {"id": "SHARED1", "title": "Family", "kind": "shared"},
                                 {"id": "USER1", "title": "Mine", "kind": "album"},
                                 {"id": "FOLD1", "title": "F", "kind": "folder"}],
          album_members={"SMARTFAV": members, "SHARED1": members[:10]})
    albums = {a["id"]: a for a in hub.client.get("/api/v1/albums", headers=dev).json()["albums"]}
    assert {a["kind"] for a in albums.values()} == {"smart", "shared", "album", "folder"}
    assert albums["SMARTFAV"]["count"] == 1000  # members not in the index are not counted
    items, _ = walk(hub, dev, 500, album_id="SMARTFAV")
    assert len(items) == 1000  # only indexed assets are listed
    r = hub.client.post("/api/v1/connector/index", headers=conn,
                        json={"albums": [{"id": "BAD1", "title": "x", "kind": "moment"}]})
    assert r.status_code == 422 and r.json()["error"]["code"] == "invalid"


def test_index_batch_limit_and_state(paired):
    hub, dev, conn = paired
    r = hub.client.post("/api/v1/connector/index", headers=conn, json={"assets": synth_assets(1001)})
    assert r.status_code == 413
    index(hub, conn, synth_assets(1000), cursor_token="tok-1")
    st = hub.client.get("/api/v1/connector/index/state", headers=conn).json()
    assert st == {"cursor_token": "tok-1", "assets": 1000}
    bad = synth_assets(1)
    bad[0]["id"] = "../../etc/passwd"
    # Since 0.2.0 every asset id must have the connector's exact shape: 422 (docs/api-reference.md section 5b).
    assert hub.client.post("/api/v1/connector/index", headers=conn, json={"assets": bad}).status_code == 422


def test_thumbs_flow_and_deletion(paired):
    hub, dev, conn = paired
    assets = synth_assets(5)
    index(hub, conn, assets)
    missing = hub.client.get("/api/v1/connector/thumbs/missing?limit=500", headers=conn).json()["ids"]
    assert set(missing) == {a["id"] for a in assets}
    aid = assets[0]["id"]
    assert hub.client.get(f"/api/v1/assets/{aid}/thumb", headers=dev).status_code == 404
    assert hub.client.put(f"/api/v1/connector/assets/{aid}/thumb", headers=conn, content=b"notjpeg").status_code == 400
    assert hub.client.put(f"/api/v1/connector/assets/{aid}/thumb", headers=conn,
                          content=b"\xff\xd8\xff" + b"x" * (512 * 1024)).status_code == 413
    assert hub.client.put(f"/api/v1/connector/assets/{aid}/thumb", headers=conn, content=JPEG).status_code == 200
    r = hub.client.get(f"/api/v1/assets/{aid}/thumb", headers=dev)
    assert r.status_code == 200 and r.content == JPEG and r.headers["content-type"] == "image/jpeg"
    etag = r.headers["etag"]
    assert hub.client.get(f"/api/v1/assets/{aid}/thumb", headers={**dev, "If-None-Match": etag}).status_code == 304
    assert aid not in hub.client.get("/api/v1/connector/thumbs/missing", headers=conn).json()["ids"]
    st = hub.client.get("/api/v1/status", headers=dev).json()
    assert st["library"]["thumbs_available"] == 1 and st["storage"]["thumbs_bytes"] == len(JPEG)
    index(hub, conn, [], deleted_ids=[aid])
    assert hub.client.get(f"/api/v1/assets/{aid}", headers=dev).status_code == 404
    assert not hub.app.state.storage.thumb_path(aid).exists()


def test_status_shape(paired):
    hub, dev, conn = paired
    st = hub.client.get("/api/v1/status", headers=dev).json()
    assert st["hub_version"] == "0.4.0"
    assert st["connector"]["online"] is False
    hub.heartbeat(conn)
    st = hub.client.get("/api/v1/status", headers=dev).json()
    assert st["connector"]["online"] is True and st["connector"]["photos_authorized"] is True
    assert st["modules"]["photos"]["browse"] is True and st["modules"]["drive"]["available"] is False
    for k in ("thumbs_bytes", "preview_cache_bytes", "preview_cache_limit", "original_cache_bytes",
              "original_cache_limit", "backup_queue_bytes", "backup_queue_limit", "disk_free_bytes"):
        assert isinstance(st["storage"][k], int)
