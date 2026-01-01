# SPDX-FileCopyrightText: 2026 CloudBridge contributors
# SPDX-License-Identifier: AGPL-3.0-only

"""Track 2 hub side (docs/api-reference.md sections 3a and 9): detail fields, offline places, versions, Live Photos, albums,
subtypes, the detail backfill feed, and metadata search with a 112k-asset benchmark. All data is synthetic (fictional
places in tests/fixtures/geonames)."""

from __future__ import annotations

import json
import statistics
import time
from datetime import datetime, timedelta, timezone
from pathlib import Path

import pytest

from cloudbridge_hub import places as placesmod
from cloudbridge_hub.modules import library as libmod
from conftest import JPEG, Hub, asset_id, sha, synth_assets

FIXTURE = Path(__file__).parent / "fixtures" / "geonames"


def _gen() -> int:
    _gen.n = max(getattr(_gen, "n", 0) + 1, int(time.time() * 1000))
    return _gen.n


class World:
    def __init__(self, tmp_path, monkeypatch=None, places=True, verified=True, **settings):
        if monkeypatch is not None:
            if places:
                monkeypatch.setenv("CB_PLACES_DIR", str(FIXTURE))
            else:
                monkeypatch.setenv("CB_PLACES_DIR", str(tmp_path / "no-places"))
        self.hub = Hub(tmp_path, verified=verified, **settings)
        self.c = self.hub.client
        self.dev_id, self.dev = self.hub.pair("device")
        self.dev2_id, self.dev2 = self.hub.pair("device")
        _, self.conn = self.hub.pair("connector")

    def close(self):
        self.c.close()
        self.hub.db.close()

    def index(self, assets=(), **extra):
        r = self.c.post("/api/v1/connector/index", headers=self.conn, json={"assets": list(assets), **extra})
        assert r.status_code == 200, r.text
        return r.json()

    def heartbeat(self, library=True):
        body = {"version": "t", "photos_authorized": True, "library_available": True}
        if library is not None:
            body["modules"] = {"library": {"available": library, "authorized": True, "version": "1"}}
        r = self.c.post("/api/v1/connector/heartbeat", headers=self.conn, json=body)
        assert r.status_code == 200, r.text

    def poll(self):
        r = self.c.get("/api/v1/connector/jobs?wait=0", headers=self.conn)
        assert r.status_code == 200, r.text
        return r.json()["jobs"]

    def hide(self, *ids):
        r = self.c.post("/api/v1/connector/visibility/delta", headers=self.conn,
                        json={"hidden_add": list(ids), "hidden_remove": [], "generation": _gen()})
        assert r.status_code == 200, r.text

    def answer(self, task_id, body: bytes, ctype: str, result=None, ok=True):
        r = self.c.put(f"/api/v1/connector/tasks/{task_id}/content", headers={
            **self.conn, "Content-Type": ctype, "X-Content-SHA256": sha(body)}, content=body)
        assert r.status_code == 200, r.text
        r = self.c.post(f"/api/v1/connector/tasks/{task_id}/complete", headers=self.conn,
                        json={"ok": ok, "result": result, "error": None if ok else "synthetic"})
        assert r.status_code == 200, r.text


@pytest.fixture
def w(tmp_path, monkeypatch):
    x = World(tmp_path, monkeypatch)
    yield x
    x.close()


def asset(i, **over):
    """A synthetic asset record: a plain image with no subtypes, location or detail unless given."""
    a = synth_assets(1, start=i)[0]
    a.update({"media_type": "image", "subtypes": [], "favorite": False, "location": None, "duration_s": None})
    a.update(over)
    return a


# ---- places ----------------------------------------------------------------------------------------------------
def test_gazetteer_loads_fixture_and_skips_bad_rows():
    g = placesmod.Gazetteer.load(FIXTURE)
    assert len(g) == 5  # feature class T, a short line and an unparsable coordinate are skipped
    assert {p.name for p in g.places} == {"Alphaville", "Betatown", "Gammaburg", "Deltaport"}


def test_gazetteer_nearest_describe_and_limits():
    g = placesmod.Gazetteer.load(FIXTURE)
    d = g.describe(45.51, 9.21)
    assert d["name"] == "Alphaville" and d["admin1"] == "North Synth Region" and d["country_code"] == "ZZ"
    assert d["country"] == "Synthland" and 1.0 < d["distance_km"] < 2.0
    assert g.describe(45.11, 9.89)["name"] == "Betatown"
    assert g.describe(0.0, 0.0) is None                     # nothing within 50 km
    assert g.describe(None, 9.0) is None and g.nearest(91.0, 0.0) is None
    hit = g.nearest(-10.0, -179.95)                          # across the antimeridian
    assert hit is not None and hit[0].name == "Deltaport" and hit[1] < 12


def test_gazetteer_find_by_any_name():
    g = placesmod.Gazetteer.load(FIXTURE)
    assert [p.population for p in g.find("alphaville")] == [2000000, 3000]  # most populous first
    assert [p.name for p in g.find("  ALFASTADT ")] == ["Alphaville"]
    assert [p.name for p in g.find("new delta")] == ["Deltaport"]
    assert g.find("nowhere") == []
    lat0, lat1, lon0, lon1 = g.box(g.find("alfastadt")[0])
    assert lat0 < 45.5 < lat1 and lon0 < 9.2 < lon1 and (lat1 - lat0) * 111.195 == pytest.approx(50, rel=0.01)


def test_gazetteer_absent_without_dataset(tmp_path):
    assert placesmod.Gazetteer.load(tmp_path) is None
    assert placesmod.get_gazetteer(tmp_path / "missing") is None


# ---- detail fields (hub side) ----------------------------------------------------------------------------------
def test_detail_has_exif_v5_fields_and_offline_place(w):
    a = asset(1, location={"lat": 45.51, "lon": 9.21}, filename="IMG_0001.HEIC", uti="public.heic",
              file_size=2_345_678, modified_at="2026-11-02T10:00:00Z", has_adjustments=True, has_live_video=True,
              burst_id="burst-abc", represents_burst=True, playback_style="live_photo", source_type="user_library",
              exif={"make": "SynthCam", "model": "S1", "lens": "S1 back 6mm", "iso": 100, "exposure": 0.008,
                    "aperture": 1.8, "focal_length": 6.9, "focal_length_35mm": 26, "exposure_bias": -0.7,
                    "flash": False, "unknown_key": "dropped"})
    w.index([a])
    r = w.c.get(f"/api/v1/assets/{a['id']}", headers=w.dev)
    assert r.status_code == 200, r.text
    d = r.json()
    assert d["exif"] == {"make": "SynthCam", "model": "S1", "lens": "S1 back 6mm", "iso": 100.0, "exposure": 0.008,
                         "aperture": 1.8, "focal_length": 6.9, "focal_length_35mm": 26.0, "exposure_bias": -0.7,
                         "flash": False}
    assert d["filename"] == "IMG_0001.HEIC" and d["uti"] == "public.heic" and d["file_size"] == 2_345_678
    assert d["modified_at"] == "2026-11-02T10:00:00.000Z" and d["has_adjustments"] is True
    assert d["has_live_video"] is True and d["burst_id"] == "burst-abc" and d["represents_burst"] is True
    assert d["playback_style"] == "live_photo" and d["source_type"] == "user_library"
    assert d["place"]["name"] == "Alphaville" and d["place"]["country"] == "Synthland"
    # A later bulk record (detail fields null/absent) keeps the stored detail.
    w.index([asset(1, location={"lat": 45.51, "lon": 9.21})])
    d2 = w.c.get(f"/api/v1/assets/{a['id']}", headers=w.dev).json()
    assert d2["exif"]["model"] == "S1" and d2["has_adjustments"] is True and d2["file_size"] == 2_345_678


def test_detail_place_null_without_location_or_dataset(tmp_path, monkeypatch):
    x = World(tmp_path, monkeypatch, places=False)
    try:
        a = asset(2, location={"lat": 45.51, "lon": 9.21})
        x.index([a, asset(3, location=None)])
        assert x.c.get(f"/api/v1/assets/{a['id']}", headers=x.dev).json()["place"] is None
        d = x.c.get(f"/api/v1/assets/{asset_id(3)}", headers=x.dev).json()
        assert d["place"] is None and d["has_adjustments"] is None and d["burst_id"] is None
    finally:
        x.close()


def test_exif_validation(w):
    bad = asset(4, exif={"exposure_bias": 1000})
    r = w.c.post("/api/v1/connector/index", headers=w.conn, json={"assets": [bad]})
    assert r.status_code == 422 and "1000" not in r.text


# ---- subtypes, filters, bursts ---------------------------------------------------------------------------------
def test_new_subtypes_filters_and_bursts(w):
    w.index([asset(10, media_type="video", subtypes=["slomo", "bogus"]),
             asset(11, media_type="video", subtypes=["timelapse", "screen_recording"]),
             asset(12, subtypes=["animated", "long_exposure", "panorama"]),
             asset(13, burst_id="b1", represents_burst=True),
             asset(14, burst_id="b1", represents_burst=False),
             asset(15, subtypes=["cinematic", "spatial", "portrait", "hdr"])])
    d = w.c.get(f"/api/v1/assets/{asset_id(10)}", headers=w.dev).json()
    assert d["subtypes"] == ["slomo"]  # unknown subtypes are dropped

    def ids(q):
        r = w.c.get(f"/api/v1/assets?{q}", headers=w.dev)
        assert r.status_code == 200, r.text
        return {x["id"] for x in r.json()["items"]}

    assert ids("filter=slomo") == {asset_id(10)}
    assert ids("filter=timelapse") == {asset_id(11)} == ids("filter=screen_recordings")
    assert ids("filter=animated") == {asset_id(12)} == ids("filter=long_exposures") == ids("filter=panoramas")
    assert ids("filter=cinematic") == ids("filter=spatial") == {asset_id(15)}
    assert ids("filter=portrait") == ids("filter=hdr") == {asset_id(15)}
    assert ids("filter=bursts") == {asset_id(13)}
    assert ids("burst_id=b1") == {asset_id(13), asset_id(14)}
    assert w.c.get("/api/v1/assets?burst_id=bad%20id", headers=w.dev).status_code == 400
    assert w.c.get("/api/v1/assets?filter=nope", headers=w.dev).status_code == 400


# ---- albums: folders and typed smart albums ----------------------------------------------------------------------
def test_albums_smart_types_folders_and_kind_filter(w):
    w.index([asset(20), asset(21)])
    w.index(albums=[
        {"id": "fold1", "title": "Trips", "kind": "folder"},
        {"id": "alb1", "title": "Summer", "kind": "album", "parent_id": "fold1"},
        {"id": "sm1", "title": "Favourites", "kind": "smart", "smart_type": "favorites"},
        {"id": "sm2", "title": "Older smart", "kind": "smart"},
        {"id": "sh1", "title": "Shared", "kind": "shared"}],
        album_members={"alb1": [asset_id(20)], "sm1": [asset_id(21)], "sm2": [asset_id(21)],
                       "sh1": [asset_id(20)]})
    albums = {a["id"]: a for a in w.c.get("/api/v1/albums", headers=w.dev).json()["albums"]}
    assert albums["sm1"]["kind"] == "smart" and albums["sm1"]["smart_type"] == "favorites"
    assert albums["sm2"]["kind"] == "smart" and albums["sm2"]["smart_type"] is None
    assert albums["fold1"]["kind"] == "folder" and albums["fold1"]["count"] == 0
    assert albums["alb1"]["parent_id"] == "fold1" and albums["alb1"]["smart_type"] is None
    smart = w.c.get("/api/v1/albums?kind=smart", headers=w.dev).json()["albums"]
    assert {a["id"] for a in smart} == {"sm1", "sm2"}
    assert [a["id"] for a in w.c.get("/api/v1/albums?kind=folder", headers=w.dev).json()["albums"]] == ["fold1"]
    assert w.c.get("/api/v1/albums?kind=hidden", headers=w.dev).status_code == 400
    # The album list still filters by album id.
    assert [x["id"] for x in w.c.get("/api/v1/assets?album_id=sm1", headers=w.dev).json()["items"]] == [asset_id(21)]


@pytest.mark.parametrize("album", [
    {"id": "x1", "title": "t", "kind": "album", "smart_type": "favorites"},  # smart_type only with kind smart
    {"id": "x2", "title": "t", "kind": "smart", "smart_type": "all_hidden"},  # never accepted
    {"id": "x3", "title": "t", "kind": "smart", "smart_type": "user_library"},
])
def test_smart_type_validation(w, album):
    r = w.c.post("/api/v1/connector/index", headers=w.conn, json={"albums": [album]})
    assert r.status_code == 422


# ---- detail backfill feed --------------------------------------------------------------------------------------
def test_details_missing_feed(w):
    w.index([asset(30), asset(31, media_type="video"), asset(32, file_size=10), asset(33), asset(34)])
    r = w.c.get("/api/v1/connector/details/missing?limit=10", headers=w.conn)
    assert r.status_code == 200
    assert r.json()["ids"] == [asset_id(30), asset_id(33), asset_id(34)]  # images without file_size, newest first
    w.hide(asset_id(33))
    assert asset_id(33) not in w.c.get("/api/v1/connector/details/missing", headers=w.conn).json()["ids"]
    w.index([asset(30, file_size=1234, exif={"make": "SynthCam"})])
    assert asset_id(30) not in w.c.get("/api/v1/connector/details/missing", headers=w.conn).json()["ids"]
    assert w.c.get("/api/v1/connector/details/missing", headers=w.dev).status_code == 403
    assert w.c.get("/api/v1/connector/details/missing?limit=0", headers=w.conn).status_code == 400


def test_original_fetch_fills_file_size(w):
    w.index([asset(35, media_type="video")])
    w.heartbeat(library=None)
    r = w.c.get(f"/api/v1/assets/{asset_id(35)}/original", headers=w.dev)
    assert r.status_code == 202
    job = w.poll()[0]
    body = b"synthetic-video" * 100
    r = w.c.put(f"/api/v1/connector/jobs/{job['job_id']}/content", content=body, headers={
        **w.conn, "Content-Type": "video/quicktime", "X-Content-SHA256": sha(body), "X-Filename": "v.mov"})
    assert r.status_code == 200, r.text
    assert w.c.get(f"/api/v1/assets/{asset_id(35)}", headers=w.dev).json()["file_size"] == len(body)
    r = w.c.get(f"/api/v1/assets/{asset_id(35)}/original", headers=w.dev)
    assert r.status_code == 200 and r.headers["x-version"] == "original" and r.content == body


# ---- versions --------------------------------------------------------------------------------------------------
def test_default_versions_unchanged_and_labelled(w):
    w.index([asset(40, has_adjustments=True)])
    w.heartbeat(library=None)
    r = w.c.get(f"/api/v1/assets/{asset_id(40)}/preview", headers=w.dev)
    assert r.status_code == 202 and "job_id" in r.json()  # the legacy job flow
    job = w.poll()[0]
    assert job["kind"] == "fetch_preview"
    w.c.put(f"/api/v1/connector/jobs/{job['job_id']}/content", content=JPEG,
            headers={**w.conn, "Content-Type": "image/jpeg", "X-Content-SHA256": sha(JPEG)})
    r = w.c.get(f"/api/v1/assets/{asset_id(40)}/preview", headers=w.dev)
    assert r.status_code == 200 and r.headers["x-version"] == "current" and r.content == JPEG
    assert w.c.get(f"/api/v1/assets/{asset_id(40)}/preview?version=current", headers=w.dev).status_code == 200
    assert w.c.get(f"/api/v1/assets/{asset_id(40)}/preview?version=bogus", headers=w.dev).status_code == 400


def test_unedited_asset_versions_share_the_cache(w):
    w.index([asset(41, has_adjustments=False)])
    w.heartbeat(library=None)  # even an old connector can serve both: they are the same file
    r = w.c.get(f"/api/v1/assets/{asset_id(41)}/original?version=current", headers=w.dev)
    assert r.status_code == 202 and "job_id" in r.json()
    job = w.poll()[0]
    assert job["kind"] == "fetch_original"
    body = b"synthetic-original"
    w.c.put(f"/api/v1/connector/jobs/{job['job_id']}/content", content=body,
            headers={**w.conn, "Content-Type": "image/heic", "X-Content-SHA256": sha(body)})
    r = w.c.get(f"/api/v1/assets/{asset_id(41)}/original?version=current", headers=w.dev)
    assert r.status_code == 200 and r.headers["x-version"] == "current" and r.content == body
    r = w.c.get(f"/api/v1/assets/{asset_id(41)}/original", headers=w.dev)
    assert r.status_code == 200 and r.headers["x-version"] == "original"


def test_edited_version_needs_a_library_connector(w):
    w.index([asset(42, has_adjustments=True), asset(43)])  # 43: has_adjustments unknown (old connector)
    for aid in (asset_id(42), asset_id(43)):
        r = w.c.get(f"/api/v1/assets/{aid}/original?version=current", headers=w.dev)
        assert r.status_code == 503 and r.json()["error"]["code"] == "connector_offline"
    w.heartbeat(library=None)
    r = w.c.get(f"/api/v1/assets/{asset_id(42)}/original?version=current", headers=w.dev)
    assert r.status_code == 503 and r.json()["error"]["code"] == "connector_unsupported"
    w.heartbeat(library=False)
    assert w.c.get(f"/api/v1/assets/{asset_id(42)}/preview?version=original",
                   headers=w.dev).json()["error"]["code"] == "connector_unsupported"
    assert w.poll() == []


def test_edited_original_current_round_trip(w):
    aid = asset_id(44)
    w.index([asset(44, has_adjustments=True, filename="IMG_0044.HEIC")])
    w.heartbeat()
    r = w.c.get(f"/api/v1/assets/{aid}/original?version=current", headers=w.dev)
    assert r.status_code == 202, r.text
    tid = r.json()["task_id"]
    assert r.headers["retry-after"] == str(r.json()["retry_after_s"])
    # A repeat (from any device) while it runs returns the same task; only its creator sees its status.
    assert w.c.get(f"/api/v1/assets/{aid}/original?version=current", headers=w.dev2).json()["task_id"] == tid
    assert w.c.get(f"/api/v1/tasks/{tid}", headers=w.dev).json()["state"] == "pending"
    assert w.c.get(f"/api/v1/tasks/{tid}", headers=w.dev2).status_code == 404
    jobs = w.poll()
    assert [(j["kind"], j["payload"], j["asset_ids"]) for j in jobs] == [
        ("library.fetch_variant", {"variant": "original_current"}, [aid])]
    body = bytes(range(256)) * 40
    w.answer(tid, body, "image/jpeg", result={"filename": "IMG_0044.JPG"})
    r = w.c.get(f"/api/v1/assets/{aid}/original?version=current", headers=w.dev2)
    assert r.status_code == 200 and r.content == body
    assert r.headers["x-version"] == "current" and r.headers["x-content-sha256"] == sha(body)
    assert r.headers["content-type"] == "image/jpeg" and r.headers["cache-control"] == "private, no-cache"
    assert r.headers["content-disposition"] == "attachment; filename*=UTF-8''IMG_0044.JPG"
    r = w.c.get(f"/api/v1/assets/{aid}/original?version=current", headers={**w.dev, "Range": "bytes=10-19"})
    assert r.status_code == 206 and r.content == body[10:20]
    # The default original is a different (legacy) cache, untouched by the variant.
    assert w.c.get(f"/api/v1/assets/{aid}/original", headers=w.dev).status_code == 202


def test_preview_original_round_trip_and_failure_is_retried(w):
    aid = asset_id(45)
    w.index([asset(45, has_adjustments=True)])
    w.heartbeat()
    tid = w.c.get(f"/api/v1/assets/{aid}/preview?version=original", headers=w.dev).json()["task_id"]
    job = w.poll()[0]
    assert job["payload"] == {"variant": "preview_original"}
    r = w.c.post(f"/api/v1/connector/tasks/{tid}/complete", headers=w.conn,
                 json={"ok": False, "result": None, "error": "image_unavailable"})
    assert r.status_code == 200 and r.json()["state"] == "failed"
    r = w.c.get(f"/api/v1/assets/{aid}/preview?version=original", headers=w.dev)
    assert r.status_code == 202 and r.json()["task_id"] != tid  # a failure is not cached
    tid2 = r.json()["task_id"]
    assert w.hub.db.one("SELECT COUNT(*) AS n FROM tasks")["n"] == 1  # the failed one was dropped
    w.poll()
    w.answer(tid2, JPEG, "image/jpeg")
    r = w.c.get(f"/api/v1/assets/{aid}/preview?version=original", headers=w.dev)
    assert r.status_code == 200 and r.content == JPEG and r.headers["x-version"] == "original"
    assert "content-disposition" not in r.headers


def test_done_without_content_is_refetched(w):
    aid = asset_id(46)
    w.index([asset(46, has_adjustments=True)])
    w.heartbeat()
    tid = w.c.get(f"/api/v1/assets/{aid}/preview?version=original", headers=w.dev).json()["task_id"]
    w.poll()
    w.c.post(f"/api/v1/connector/tasks/{tid}/complete", headers=w.conn, json={"ok": True, "result": None})
    r = w.c.get(f"/api/v1/assets/{aid}/preview?version=original", headers=w.dev)
    assert r.status_code == 202 and r.json()["task_id"] != tid


def test_missing_content_file_is_refetched(w):
    aid = asset_id(47)
    w.index([asset(47, has_adjustments=True)])
    w.heartbeat()
    tid = w.c.get(f"/api/v1/assets/{aid}/preview?version=original", headers=w.dev).json()["task_id"]
    w.poll()
    w.answer(tid, JPEG, "image/jpeg")
    w.hub.app.state.tasks.content_path(tid).unlink()
    r = w.c.get(f"/api/v1/assets/{aid}/preview?version=original", headers=w.dev)
    assert r.status_code == 202 and r.json()["task_id"] != tid


# ---- Live Photos -----------------------------------------------------------------------------------------------
def test_live_photo_round_trip_and_not_live(w):
    live, live_by_subtype, still = asset_id(50), asset_id(51), asset_id(52)
    w.index([asset(50, has_live_video=True), asset(51, subtypes=["live"]), asset(52, has_live_video=False,
                                                                                  subtypes=["live"])])
    w.heartbeat()
    r = w.c.get(f"/api/v1/assets/{still}/live", headers=w.dev)
    assert r.status_code == 404 and r.json()["error"]["code"] == "not_live"
    r = w.c.get(f"/api/v1/assets/{live}/live", headers=w.dev)
    assert r.status_code == 202
    tid = r.json()["task_id"]
    r2 = w.c.get(f"/api/v1/assets/{live_by_subtype}/live?version=original", headers=w.dev)
    assert r2.status_code == 202
    jobs = {j["task_id"]: j for j in w.poll()}
    assert jobs[tid]["kind"] == "library.fetch_live" and jobs[tid]["payload"] == {"version": "current"}
    assert jobs[r2.json()["task_id"]]["payload"] == {"version": "original"}
    video = b"\x00\x00\x00\x14ftypqt  " + b"synthetic-live" * 50
    w.answer(tid, video, "video/quicktime")
    r = w.c.get(f"/api/v1/assets/{live}/live", headers=w.dev)
    assert r.status_code == 200 and r.content == video and r.headers["content-type"] == "video/quicktime"
    assert r.headers["x-version"] == "current" and r.headers["accept-ranges"] == "bytes"
    # The original version is a separate cache entry.
    assert w.c.get(f"/api/v1/assets/{live}/live?version=original", headers=w.dev).status_code == 202
    assert w.c.get(f"/api/v1/assets/{asset_id(999)}/live", headers=w.dev).status_code == 404
    assert w.c.get(f"/api/v1/assets/{live}/live", headers=w.conn).status_code == 403


def test_live_and_variants_behind_expiry_gate(tmp_path, monkeypatch):
    x = World(tmp_path, monkeypatch, verified=False)
    try:
        x.index([asset(53, has_live_video=True, has_adjustments=True)])
        x.heartbeat()
        for path in (f"/api/v1/assets/{asset_id(53)}/live", f"/api/v1/assets/{asset_id(53)}/preview?version=original",
                     f"/api/v1/assets/{asset_id(53)}/original?version=current", "/api/v1/search?q=photo"):
            r = x.c.get(path, headers=x.dev)
            assert r.status_code == 423, path
            assert x.c.get(path).status_code == 401
        assert x.poll() == []
    finally:
        x.close()


def test_tombstone_removes_cached_live_video_and_task(w):
    aid = asset_id(54)
    w.index([asset(54, has_live_video=True)])
    w.heartbeat()
    tid = w.c.get(f"/api/v1/assets/{aid}/live", headers=w.dev).json()["task_id"]
    w.poll()
    w.answer(tid, b"synthetic-live-video", "video/quicktime")
    path = w.hub.app.state.tasks.content_path(tid)
    assert path.exists()
    w.hide(aid)
    assert w.c.get(f"/api/v1/assets/{aid}/live", headers=w.dev).status_code == 404
    assert w.hub.db.one("SELECT COUNT(*) AS n FROM tasks")["n"] == 0
    assert not path.exists()  # the orphaned content file went with the purge queue pass after the delta


def test_hidden_while_pending_is_never_handed_out(w):
    aid = asset_id(55)
    w.index([asset(55, has_live_video=True)])
    w.heartbeat()
    tid = w.c.get(f"/api/v1/assets/{aid}/live", headers=w.dev).json()["task_id"]
    w.hide(aid)
    assert w.poll() == []
    assert w.c.get(f"/api/v1/tasks/{tid}", headers=w.dev).status_code == 404


def test_cache_eviction_keeps_the_library_share(tmp_path, monkeypatch):
    x = World(tmp_path, monkeypatch, task_content_quota_bytes=1000)  # library share: 800 bytes
    try:
        x.index([asset(60, has_live_video=True), asset(61, has_live_video=True), asset(62, has_live_video=True)])
        x.heartbeat()
        tids = []
        for i in (60, 61):
            tid = x.c.get(f"/api/v1/assets/{asset_id(i)}/live", headers=x.dev).json()["task_id"]
            x.poll()
            x.answer(tid, bytes([i]) * 450, "video/quicktime")
            tids.append(tid)
        # Over the share (900 > 800): the next fetch evicts the least recently used entry first.
        x.hub.db.run("UPDATE tasks SET updated_at='2026-01-01T00:00:00.000Z' WHERE id=?", (tids[0],))
        assert x.c.get(f"/api/v1/assets/{asset_id(62)}/live", headers=x.dev).status_code == 202
        left = {r["id"] for r in x.hub.db.all("SELECT id FROM tasks WHERE state='done'")}
        assert left == {tids[1]}
        assert not x.hub.app.state.tasks.content_path(tids[0]).exists()
        assert x.c.get(f"/api/v1/assets/{asset_id(61)}/live", headers=x.dev).status_code == 200
    finally:
        x.close()


# ---- metadata search -------------------------------------------------------------------------------------------
def test_parse_terms():
    assert libmod.parse_terms('  SynthCam  "new  delta" 2024 ') == ["SynthCam", "new delta", "2024"]
    assert len(libmod.parse_terms("a " * 20)) == 8
    assert libmod.parse_terms('""') == []


@pytest.fixture
def sw(w):
    base = datetime(2024, 6, 1, tzinfo=timezone.utc)

    def at(days):
        return (base - timedelta(days=days)).strftime("%Y-%m-%dT%H:%M:%SZ")

    w.index([
        asset(70, created_at=at(0), exif={"make": "SynthCam", "model": "S1", "lens": "Wide 6mm"},
              filename="IMG_0070.HEIC", location={"lat": 45.52, "lon": 9.22}),
        asset(71, created_at=at(1), exif={"make": "OtherCam", "model": "O2"}, filename="DSC_0071.JPG",
              media_type="video", favorite=True),
        asset(72, created_at=at(400), filename="Screenshot_100%_done.PNG", subtypes=["screenshot"],
              location={"lat": 45.10, "lon": 9.90}),
        asset(73, created_at=at(2), exif={"make": "SynthCam", "model": "model"}, has_adjustments=True,
              location={"lat": 12.0, "lon": -70.0}),
        asset(74, created_at=at(3), location={"lat": 30.0, "lon": 30.0}),
    ], albums=[{"id": "albA", "title": "Mountain trip", "kind": "album"}],
        album_members={"albA": [asset_id(74), asset_id(71)]})
    return w


def _search(w, query, headers=None, expect=200):
    r = w.c.get(f"/api/v1/search?{query}", headers=headers or w.dev)
    assert r.status_code == expect, r.text
    return r.json()


def _ids(w, query):
    return [x["id"] for x in _search(w, query)["items"]]


def test_search_terms(sw):
    w = sw
    assert _ids(w, "q=synthcam") == [asset_id(70), asset_id(73)]
    assert _ids(w, "q=wide") == [asset_id(70)]                         # lens
    assert _ids(w, "q=model") == [asset_id(73)]                        # a value, never a JSON key
    assert _ids(w, "q=img_00") == [asset_id(70)]                       # LIKE wildcards are literal
    assert _ids(w, "q=100%25") == [asset_id(72)]
    assert _ids(w, "q=heic") == [asset_id(70)]
    assert _ids(w, "q=mountain") == [asset_id(71), asset_id(74)]       # album title
    assert _ids(w, "q=alphaville") == [asset_id(70), asset_id(73)]     # both places named "Alphaville"
    assert _ids(w, "q=alfastadt") == [asset_id(70)]                    # an alternate name of the first only
    assert _ids(w, "q=betaborg") == [asset_id(72)]
    assert _ids(w, "q=%22new%20delta%22") == []
    assert _ids(w, "q=videos") == [asset_id(71)]
    assert _ids(w, "q=favourite") == [asset_id(71)]
    assert _ids(w, "q=edited") == [asset_id(73)]
    assert _ids(w, "q=screenshots") == [asset_id(72)]
    assert _ids(w, "q=2023") == [asset_id(72)]
    assert _ids(w, "q=synthcam+alphaville") == [asset_id(70), asset_id(73)]   # terms are ANDed
    assert _ids(w, "q=synthcam+betatown") == []
    assert _ids(w, "q=nothing-matches") == []


def test_search_structured_filters_and_pagination(sw):
    w = sw
    assert _ids(w, "media_type=video") == [asset_id(71)]
    assert _ids(w, "favorite=true") == [asset_id(71)]
    assert set(_ids(w, "has_location=true")) == {asset_id(70), asset_id(72), asset_id(73), asset_id(74)}
    assert _ids(w, "has_location=false") == [asset_id(71)]
    assert _ids(w, "album_id=albA&q=video") == [asset_id(71)]
    assert _ids(w, "from=2024-05-30T00:00:00Z&to=2024-06-01T00:00:00Z") == [asset_id(71), asset_id(73)]
    p1 = _search(w, "has_location=true&limit=2")
    assert len(p1["items"]) == 2 and p1["next_cursor"]
    p2 = _search(w, f"has_location=true&limit=2&cursor={p1['next_cursor']}")
    assert [x["id"] for x in p1["items"] + p2["items"]] == [asset_id(70), asset_id(73), asset_id(74), asset_id(72)]
    assert p2["next_cursor"] is None
    assert _search(w, "", expect=400)["error"]["code"] == "invalid"
    _search(w, "q=%20%20", expect=400)
    _search(w, "from=yesterday", expect=400)
    _search(w, "q=x&mode=semantic", expect=400)        # reserved for semantic search
    _search(w, "q=x&cursor=bad", expect=400)
    _search(w, "q=x", headers=w.conn, expect=403)


def test_search_never_returns_hidden_assets(sw):
    w = sw
    w.hide(asset_id(70))
    assert _ids(w, "q=synthcam") == [asset_id(73)]
    assert asset_id(70) not in _ids(w, "has_location=true")


def test_search_results_are_summaries(sw):
    item = _search(sw, "q=img_0070")["items"][0]
    assert set(item) == {"id", "created_at", "media_type", "subtypes", "width", "height", "duration_s", "favorite",
                         "has_thumb", "original_cached"}


def test_search_benchmark_112k(tmp_path, monkeypatch):
    """Search performance: every query shape answers in under 300 ms over 112k synthetic assets (median of 3, through
    the HTTP stack). Rows are inserted directly; every asset has EXIF and a filename (the worst case for text terms)."""
    x = World(tmp_path, monkeypatch)
    try:
        n = 112_000
        base = datetime(2026, 1, 1, tzinfo=timezone.utc)
        makes = ["SynthCam", "OtherCam", "ThirdCam", "FourthCam"]
        rows, members = [], []
        now = "2026-11-27T00:00:00.000Z"
        for i in range(n):
            aid = asset_id(i)
            exif = json.dumps({"make": makes[i % 4], "model": f"M{i % 50}", "lens": f"L{i % 7}", "iso": 100},
                              separators=(",", ":"))
            loc = (45.0 + (i % 1000) / 1000, 9.0 + (i % 997) / 997) if i % 3 == 0 else (None, None)
            mask = 2 if i % 7 == 0 else (1 if i % 5 == 0 else 0)
            subs = '["screenshot"]' if mask == 2 else ('["live"]' if mask == 1 else "[]")
            rows.append((aid, (base - timedelta(minutes=37 * i)).strftime("%Y-%m-%dT%H:%M:%SZ"),
                         "video" if i % 10 == 0 else "image", subs, mask, 4032, 3024, None, 1 if i % 11 == 0 else 0,
                         f"IMG_{i:06d}.HEIC", "public.heic", 1_000_000 + i, exif, loc[0], loc[1], now,
                         1 if i % 13 == 0 else 0))
            if i % 2 == 0:
                members.append((f"alb{i % 300}", aid))
        with x.hub.db.tx() as c:
            c.executemany("INSERT INTO assets(id,created_at,media_type,subtypes,subtype_mask,width,height,duration_s,"
                          "favorite,filename,uti,file_size,exif,lat,lon,updated_at,has_adjustments) "
                          "VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)", rows)
            c.executemany("INSERT INTO albums(id,title,kind) VALUES(?,?,'album')",
                          [(f"alb{k}", f"Synthetic album {k}") for k in range(300)])
            c.executemany("INSERT INTO album_members(album_id,asset_id) VALUES(?,?)", members)
            # A few hundred tombstones, so the not-tombstoned filter does real work.
            c.executemany("INSERT INTO hidden_tombstones(id,revoke_seq,created_at) VALUES(?,?,?)",
                          [(asset_id(n + k), 10 + k, now) for k in range(500)])
        x.hub.db.run("ANALYZE")
        queries = ["q=zzz-no-such-term", "q=synthcam", "q=img_011", "q=m7+l3", "q=alfastadt", "q=betatown+synthcam",
                   "q=2025", "q=video+favorite", "q=%22synthetic%20album%20299%22", "q=edited+screenshot",
                   "has_location=true&favorite=true", "from=2025-06-01T00:00:00Z&to=2025-07-01T00:00:00Z&q=othercam",
                   "album_id=alb7&q=heic"]
        timings = {}
        for q in queries:
            samples = []
            for _ in range(3):
                t0 = time.perf_counter()
                r = x.c.get(f"/api/v1/search?{q}&limit=200", headers=x.dev)
                samples.append(time.perf_counter() - t0)
                assert r.status_code == 200, r.text
            timings[q] = statistics.median(samples)
        print("\nsearch benchmark (112k assets, median of 3, seconds):")
        for q, t in timings.items():
            print(f"  {t:.3f}  {q}")
        slow = {q: round(t, 3) for q, t in timings.items() if t >= 0.300}
        assert not slow, slow
        # Results are correct, not just fast.
        r = x.c.get("/api/v1/search?q=img_000123", headers=x.dev).json()
        assert [i["id"] for i in r["items"]] == [asset_id(123)]
    finally:
        x.close()
