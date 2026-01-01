# SPDX-FileCopyrightText: 2026 CloudBridge contributors
# SPDX-License-Identifier: AGPL-3.0-only

"""Timeline navigation on GET /api/v1/assets (docs/api-reference.md §3): `start_at` and `after` / `prev_cursor`. Synthetic data only."""
import pytest

from conftest import Hub, synth_assets
from test_assets import index, walk
from test_visibility import World, delta


def get(hub, dev, **params):
    r = hub.client.get("/api/v1/assets", headers=dev, params=params)
    assert r.status_code == 200, r.text
    return r.json()


def walk_up(hub, dev, prev, limit, **params):
    """Follows prev_cursor (`after`) to the top; returns the items newest first."""
    out = []
    while prev:
        body = get(hub, dev, after=prev, limit=limit, **params)
        assert len(body["items"]) <= limit and body["next_cursor"] is None
        out = body["items"] + out
        prev = body["prev_cursor"]
    return out


@pytest.fixture
def library(paired):
    hub, dev, conn = paired
    assets = synth_assets(1234, same_time_every=3)  # ties every 3 assets exercise the id tie-break
    for i in range(0, len(assets), 500):
        index(hub, conn, assets[i:i + 500])
    full, _ = walk(hub, dev, 500)
    return hub, dev, conn, full


def test_start_at_lists_older_items_in_list_order_and_both_directions_reassemble_the_list(library):
    hub, dev, _, full = library
    keys = [(x["created_at"], x["id"]) for x in full]
    anchor = full[600]["created_at"]  # a tied timestamp: every item of that second is newer-or-equal, so excluded
    first = next(i for i, x in enumerate(full) if x["created_at"] < anchor)
    body = get(hub, dev, start_at=anchor, limit=100)
    assert [x["id"] for x in body["items"]] == [x["id"] for x in full[first:first + 100]]
    assert body["next_cursor"] and body["prev_cursor"]
    # Older direction: the ordinary cursor continues from the anchored page.
    older, cursor = list(body["items"]), body["next_cursor"]
    while cursor:
        page = get(hub, dev, cursor=cursor, limit=100)
        older += page["items"]
        cursor = page["next_cursor"]
    # Newer direction: prev_cursor / after, each page newest first, contiguous.
    newer = walk_up(hub, dev, body["prev_cursor"], 77)
    assert [x["id"] for x in newer + older] == [x["id"] for x in full]
    assert [(x["created_at"], x["id"]) for x in newer + older] == keys


def test_start_at_accepts_offsets_and_normalizes_to_utc(library):
    hub, dev, _, full = library
    t = full[300]["created_at"]  # e.g. 2026-08-..T..:..:..Z
    as_offset = t.replace("Z", "+00:00")
    assert get(hub, dev, start_at=t, limit=5) == get(hub, dev, start_at=as_offset, limit=5)


def test_start_at_above_the_newest_item_is_the_top_of_the_list(library):
    hub, dev, _, full = library
    body = get(hub, dev, start_at="2100-01-01T00:00:00Z", limit=50)
    assert [x["id"] for x in body["items"]] == [x["id"] for x in full[:50]]
    assert body["prev_cursor"] is None


def test_start_at_below_the_oldest_item_lands_on_the_oldest_items(library):
    hub, dev, _, full = library
    body = get(hub, dev, start_at="1801-01-01T00:00:00Z", limit=40)
    assert [x["id"] for x in body["items"]] == [x["id"] for x in full[-40:]]
    assert body["next_cursor"] is None and body["prev_cursor"]
    newer = walk_up(hub, dev, body["prev_cursor"], 200)
    assert [x["id"] for x in newer + body["items"]] == [x["id"] for x in full]


def test_after_at_the_top_returns_nothing_newer(library):
    hub, dev, _, full = library
    top = get(hub, dev, start_at=full[5]["created_at"], limit=1)
    prev = top["prev_cursor"]
    newer = walk_up(hub, dev, prev, 500)
    assert [x["id"] for x in newer] == [x["id"] for x in full if (x["created_at"], x["id"]) >
                                        (top["items"][0]["created_at"], top["items"][0]["id"])]
    last = get(hub, dev, after=prev, limit=500)
    assert last["prev_cursor"] is None


def test_anchored_lists_respect_filters_and_albums(library):
    hub, dev, _, full = library
    favs, _ = walk(hub, dev, 500, filter="favorites")
    anchor = favs[len(favs) // 2]["created_at"]
    body = get(hub, dev, start_at=anchor, limit=500, filter="favorites")
    newer = walk_up(hub, dev, body["prev_cursor"], 10, filter="favorites")
    older = body["items"]
    cursor = body["next_cursor"]
    while cursor:
        page = get(hub, dev, cursor=cursor, limit=500, filter="favorites")
        older += page["items"]
        cursor = page["next_cursor"]
    assert [x["id"] for x in newer + older] == [x["id"] for x in favs]
    assert all(x["favorite"] for x in newer + older)


@pytest.mark.parametrize("params", [
    {"start_at": "2026-01-01T00:00:00Z", "cursor": "x"},
    {"start_at": "2026-01-01T00:00:00Z", "after": "x"},
    {"after": "x", "cursor": "y"},
])
def test_mutually_exclusive(library, params):
    hub, dev, _, _ = library
    assert hub.client.get("/api/v1/assets", headers=dev, params=params).status_code == 400


@pytest.mark.parametrize("params", [
    {"start_at": "yesterday"}, {"start_at": "2026-13-01T00:00:00Z"}, {"start_at": "x" * 41},
    {"after": "garbage!!"}, {"after": "a" * 257},
])
def test_bad_anchor_values_are_400(library, params):
    hub, dev, _, _ = library
    r = hub.client.get("/api/v1/assets", headers=dev, params=params)
    assert r.status_code in (400, 422), r.text


def test_anchored_requests_are_behind_the_visibility_gate(tmp_path):
    hub = Hub(tmp_path, verified=False)
    try:
        _, dev = hub.pair("device")
        for params in ({"start_at": "2026-01-01T00:00:00Z"}, {"after": "eyJ4Ijp9"}):
            assert hub.client.get("/api/v1/assets", headers=dev, params=params).status_code == 423
    finally:
        hub.client.close()
        hub.db.close()


def test_anchored_requests_never_list_tombstoned_assets(tmp_path, monkeypatch):
    w = World(tmp_path, monkeypatch)
    try:
        delta(w.hub, w.conn, add=[w.H[0], w.H[1], w.H[2]])
        seen = []
        body = w.get("/api/v1/assets", params={"start_at": "2100-01-01T00:00:00Z", "limit": 1}).json()
        seen += body["items"]
        prev, cursor = body["prev_cursor"], body["next_cursor"]
        while cursor:
            page = w.get("/api/v1/assets", params={"cursor": cursor, "limit": 1}).json()
            seen += page["items"]
            cursor = page["next_cursor"]
        low = w.get("/api/v1/assets", params={"start_at": "1801-01-01T00:00:00Z", "limit": 1}).json()
        up = low["prev_cursor"]
        while up:
            page = w.get("/api/v1/assets", params={"after": up, "limit": 1}).json()
            seen += page["items"]
            up = page["prev_cursor"]
        ids = {x["id"] for x in seen + low["items"]}
        assert ids == set(w.V) and not ids & set(w.H)
        assert prev is None
    finally:
        w.close()
