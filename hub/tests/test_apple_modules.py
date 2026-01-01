# SPDX-FileCopyrightText: 2026 CloudBridge contributors
# SPDX-License-Identifier: AGPL-3.0-only

"""Read-only Apple modules: calendar, reminders, contacts (docs/modules/APPLE_MODULES.md).

All data is synthetic. Every hub here uses the built-in registry (the modules are registered there), with the hub
switch set per test through `Settings.modules_enabled`."""

from __future__ import annotations

import hashlib
import json
import logging
import secrets

import pytest

from cloudbridge_hub.config import Settings
from cloudbridge_hub.modules import REGISTRY, ModuleRegistry
from cloudbridge_hub.modules.apple import enabled_modules, fold, norm_ts, register_apple_modules
from conftest import Hub, asset_id, synth_assets
from test_invariants import asset_columns, coverage_violations, text_columns_containing


def oid(*parts) -> str:
    return hashlib.sha256(":".join(map(str, parts)).encode()).hexdigest()[:32]


CAL_W, CAL_H = oid("cal", "work"), oid("cal", "home")


def hub_with(tmp_path, enabled: str = "calendar,contacts,reminders", **kw) -> Hub:
    return Hub(tmp_path, modules_enabled=enabled, **kw)


@pytest.fixture
def h(tmp_path):
    hub = hub_with(tmp_path)
    _, dev = hub.pair("device")
    _, conn = hub.pair("connector")
    hub.dev, hub.conn = dev, conn
    yield hub
    hub.client.close()
    hub.db.close()


def sync(hub, module, chunks, sync_id=None, start_seq=0, expect=200):
    sid = sync_id or secrets.token_hex(16)
    out = None
    for i, chunk in enumerate(chunks):
        body = {"sync_id": sid, "seq": start_seq + i, "final": i == len(chunks) - 1, **chunk}
        out = hub.client.post(f"/api/v1/connector/m/{module}/sync", headers=hub.conn, json=body)
        assert out.status_code == expect, out.text
    return out.json() if out is not None else None


def event(i, start, end, cal=CAL_W, **kw):
    return {"id": oid("ev", i), "calendar_id": cal, "title": f"Event {i}", "start_at": start, "end_at": end,
            "status": "confirmed", "availability": "busy", **kw}


CALS = [{"id": CAL_W, "title": "Work", "color": "#1e88e5", "source": "iCloud", "type": "caldav", "writable": True},
        {"id": CAL_H, "title": "Home", "color": None, "source": "On My Mac", "type": "local"}]


# ---- switches -----------------------------------------------------------------------------------------------------
def test_registered_but_off_by_default(tmp_path, monkeypatch):
    monkeypatch.delenv("CB_MODULES_ENABLED", raising=False)
    assert {"calendar", "contacts", "reminders"} <= set(REGISTRY.ids())
    hub = Hub(tmp_path)  # Settings.modules_enabled comes from the (empty) environment
    _, dev = hub.pair("device")
    _, conn = hub.pair("connector")
    for mid, read in (("calendar", "/calendars"), ("reminders", "/lists"), ("contacts", "/contacts")):
        st = hub.client.get(f"/api/v1/m/{mid}/state", headers=dev)
        assert st.status_code == 200 and st.json()["enabled"] is False and st.json()["counts"] == {}
        r = hub.client.get(f"/api/v1/m/{mid}{read}", headers=dev)
        assert r.status_code == 409 and r.json()["error"]["code"] == "module_disabled"
        assert hub.client.post(f"/api/v1/m/{mid}/refresh", headers=dev).status_code == 409
        r = hub.client.post(f"/api/v1/connector/m/{mid}/sync", headers=conn,
                            json={"sync_id": "0" * 32, "seq": 0, "final": True})
        assert r.status_code == 409 and r.json()["error"]["code"] == "module_disabled"
        assert hub.client.post(f"/api/v1/connector/m/{mid}/clear", headers=conn).status_code == 200


def test_enabled_modules_parsing(monkeypatch):
    monkeypatch.setenv("CB_MODULES_ENABLED", " Calendar , photos,mail,,contacts")
    s = Settings()                                         # config.py reads CB_MODULES_ENABLED
    assert enabled_modules(s) == {"calendar", "contacts"}  # unknown / non-Apple ids are ignored
    s.modules_enabled = "reminders"
    assert enabled_modules(s) == {"reminders"}
    monkeypatch.delenv("CB_MODULES_ENABLED")
    assert Settings().modules_enabled == ""                # default: every Apple module OFF
    s.modules_enabled = ""
    assert enabled_modules(s) == set()


def test_only_enabled_modules_answer(tmp_path):
    hub = hub_with(tmp_path, enabled="contacts")
    _, dev = hub.pair("device")
    assert hub.client.get("/api/v1/m/contacts/contacts", headers=dev).status_code == 200
    assert hub.client.get("/api/v1/m/calendar/calendars", headers=dev).status_code == 409
    assert hub.client.get("/api/v1/m/reminders/lists", headers=dev).status_code == 409


def test_disabling_on_the_hub_purges_at_next_start(tmp_path):
    hub = hub_with(tmp_path)
    _, conn = hub.pair("connector")
    hub.conn = conn
    sync(hub, "calendar", [{"calendars": CALS, "events": [event(1, "2026-12-01T09:00:00Z", "2026-12-01T10:00:00Z")]}])
    sync(hub, "contacts", [{"contacts": [{"id": oid("c", 1), "given_name": "Ada"}]}])
    assert hub.db.one("SELECT COUNT(*) FROM calendar_events")[0] == 1
    hub.client.close()
    hub.db.close()
    hub2 = hub_with(tmp_path, enabled="contacts")   # calendar switched off on the hub
    try:
        assert hub2.db.one("SELECT COUNT(*) FROM calendar_events")[0] == 0
        assert hub2.db.one("SELECT COUNT(*) FROM calendar_calendars")[0] == 0
        assert hub2.db.kv_get("module_sync:calendar") is None
        assert hub2.db.one("SELECT COUNT(*) FROM contacts_contacts")[0] == 1   # still enabled: kept
    finally:
        hub2.client.close()
        hub2.db.close()


def test_role_scoping(h):
    assert h.client.get("/api/v1/m/calendar/state").status_code == 401
    assert h.client.get("/api/v1/m/calendar/calendars", headers=h.conn).status_code == 403
    assert h.client.post("/api/v1/connector/m/calendar/sync", headers=h.dev,
                         json={"sync_id": "0" * 32, "seq": 0}).status_code == 403
    assert h.client.post("/api/v1/connector/m/calendar/clear", headers=h.dev).status_code == 403
    assert h.client.get("/api/v1/m/calendar/nope", headers=h.dev).status_code == 404


def test_modules_are_not_behind_the_photos_expiry_gate(tmp_path):
    hub = hub_with(tmp_path, verified=False)   # visibility never verified: Photos routes answer 423
    _, dev = hub.pair("device")
    assert hub.client.get("/api/v1/assets", headers=dev).status_code == 423
    assert hub.client.get("/api/v1/m/calendar/calendars", headers=dev).status_code == 200


# ---- sync protocol ------------------------------------------------------------------------------------------------
def test_chunked_sync_and_final_removes_untouched_rows(h):
    evs = [event(i, f"2026-12-{i + 1:02d}T09:00:00Z", f"2026-12-{i + 1:02d}T10:00:00Z") for i in range(6)]
    out = sync(h, "calendar", [{"calendars": CALS, "events": evs[:3]}, {"events": evs[3:]}])
    assert out == {"ok": True, "upserted": 3, "removed": 0, "final": True}
    assert h.db.one("SELECT COUNT(*) FROM calendar_events")[0] == 6
    # Second sync: event 0 deleted on the Mac, event 1 renamed, calendar "Home" removed.
    evs[1]["title"] = "Renamed"
    out = sync(h, "calendar", [{"calendars": CALS[:1], "events": evs[1:]}])
    assert out["removed"] == 2  # event 0 + calendar Home
    ids = {r[0] for r in h.db.all("SELECT id FROM calendar_events")}
    assert ids == {e["id"] for e in evs[1:]}
    assert h.db.one("SELECT title FROM calendar_events WHERE id=?", (evs[1]["id"],))[0] == "Renamed"
    assert h.db.kv_get("module_sync:calendar") is not None


def test_out_of_order_chunks_are_refused_and_partial_sync_keeps_old_data(h):
    sync(h, "calendar", [{"calendars": CALS, "events": [event(1, "2026-12-01T09:00:00Z", "2026-12-01T10:00:00Z")]}])
    sid = secrets.token_hex(16)
    url = "/api/v1/connector/m/calendar/sync"
    assert h.client.post(url, headers=h.conn, json={"sync_id": sid, "seq": 0, "events": []}).status_code == 200
    for bad in ({"sync_id": sid, "seq": 2}, {"sync_id": secrets.token_hex(16), "seq": 1}, {"sync_id": sid, "seq": 0,
                                                                                            "final": False}):
        r = h.client.post(url, headers=h.conn, json=bad)
        if bad["seq"] == 0:   # seq 0 always (re)starts a sync
            assert r.status_code == 200
        else:
            assert r.status_code == 409 and r.json()["error"]["code"] == "sync_out_of_order"
    # Nothing was finalised: the previous data is still served.
    assert h.db.one("SELECT COUNT(*) FROM calendar_events")[0] == 1
    assert h.client.post(url, headers=h.conn, json={"sync_id": sid, "seq": 1, "final": True}).status_code == 200
    assert h.db.one("SELECT COUNT(*) FROM calendar_events")[0] == 0


@pytest.mark.parametrize("bad", [
    {"events": [event(1, "2026-12-01T10:00:00Z", "2026-12-01T09:00:00Z")]},                  # end before start
    {"events": [event(1, "yesterday", "2026-12-01T09:00:00Z")]},                              # not RFC 3339
    {"events": [event(1, "2026-12-01T09:00:00", "2026-12-01T10:00:00Z")]},                    # no offset
    {"events": [{**event(1, "2026-12-01T09:00:00Z", "2026-12-01T10:00:00Z"), "title": "x" * 513}]},
    {"events": [{**event(1, "2026-12-01T09:00:00Z", "2026-12-01T10:00:00Z"), "id": "ABC"}]},  # not an opaque id
    {"events": [{**event(1, "2026-12-01T09:00:00Z", "2026-12-01T10:00:00Z"), "status": "maybe"}]},
    {"calendars": [{**CALS[0], "color": "blue"}]},
    {"calendars": [{**CALS[0], "id": asset_id(1)}]},                                          # photo id shape refused
])
def test_invalid_chunks_are_422_without_echoing_values(h, bad):
    r = h.client.post("/api/v1/connector/m/calendar/sync", headers=h.conn,
                      json={"sync_id": secrets.token_hex(16), "seq": 0, "final": True, **bad})
    assert r.status_code == 422, r.text
    assert "x" * 50 not in r.text and "yesterday" not in r.text and "blue" not in r.text


def test_body_limit_and_item_cap(h):
    many = [{"id": oid("c", i), "given_name": "A"} for i in range(501)]
    r = h.client.post("/api/v1/connector/m/contacts/sync", headers=h.conn,
                      json={"sync_id": secrets.token_hex(16), "seq": 0, "contacts": many})
    assert r.status_code == 413


def test_timestamps_are_normalised_to_utc_seconds():
    assert norm_ts("2026-12-01T10:00:00+02:00") == "2026-12-01T08:00:00Z"
    assert norm_ts("2026-12-01T10:00:00.123456789Z") == "2026-12-01T10:00:00Z"
    assert norm_ts("2026-12-01t10:00z") == "2026-12-01T10:00:00Z"
    for bad in ("2026-12-01", "12/01/2026 10:00", "2026-12-01T10:00:00", "x" * 41):
        with pytest.raises(ValueError):
            norm_ts(bad)


def test_clear_removes_everything(h):
    sync(h, "contacts", [{"groups": [{"id": oid("g", 1), "name": "Family"}],
                          "contacts": [{"id": oid("c", 1), "given_name": "Ada", "group_ids": [oid("g", 1)]}]}])
    r = h.client.post("/api/v1/connector/m/contacts/clear", headers=h.conn)
    assert r.status_code == 200 and r.json()["removed"] == 3
    for t in ("contacts_contacts", "contacts_groups", "contacts_members", "contacts_sync"):
        assert h.db.one(f"SELECT COUNT(*) FROM {t}")[0] == 0
    st = h.client.get("/api/v1/m/contacts/state", headers=h.dev).json()
    assert st["last_sync_at"] is None and st["counts"] == {"contacts": 0, "groups": 0}


def test_module_content_is_never_logged(h, caplog):
    secret = "Dentist-Appointment-Synthetic-Marker"
    lines = []
    handler = logging.Handler()
    handler.emit = lambda rec: lines.append(rec.getMessage())
    logger = logging.getLogger("cloudbridge.audit")
    logger.addHandler(handler)
    try:
        sync(h, "calendar", [{"calendars": CALS, "events": [
            {**event(1, "2026-12-01T09:00:00Z", "2026-12-01T10:00:00Z"), "title": secret, "location": secret}]}])
        h.client.get("/api/v1/m/calendar/events?from=2026-11-01T00:00:00Z&to=2027-01-01T00:00:00Z", headers=h.dev)
        h.client.post("/api/v1/connector/m/calendar/clear", headers=h.conn)
    finally:
        logger.removeHandler(handler)
    assert any('"module_sync"' in x and '"kind":"calendar"' in x for x in lines)
    assert any('"module_clear"' in x for x in lines)
    assert not any(secret in x for x in lines)


# ---- state + refresh ----------------------------------------------------------------------------------------------
def heartbeat(hub, modules):
    r = hub.client.post("/api/v1/connector/heartbeat", headers=hub.conn,
                        json={"version": "t", "photos_authorized": True, "library_available": True, "modules": modules})
    assert r.status_code == 200


def test_state_reports_connector_counts_and_window(h):
    st = h.client.get("/api/v1/m/calendar/state", headers=h.dev).json()
    assert st == {"module": "calendar", "enabled": True,
                  "connector": {"online": False, "available": False, "authorized": False,
                                "reason": "connector_offline"},
                  "last_sync_at": None, "counts": {"calendars": 0, "events": 0}, "window": None}
    heartbeat(h, {"calendar": {"available": False, "authorized": False, "reason": "not_enabled_on_mac"}})
    st = h.client.get("/api/v1/m/calendar/state", headers=h.dev).json()
    assert st["connector"] == {"online": True, "available": False, "authorized": False, "reason": "not_enabled_on_mac"}
    heartbeat(h, {"calendar": {"available": True, "authorized": True}})
    sync(h, "calendar", [{"window_start": "2026-08-29T00:00:00Z", "window_end": "2027-11-27T00:00:00Z",
                          "calendars": CALS, "events": [event(1, "2026-12-01T09:00:00Z", "2026-12-01T10:00:00Z")]}])
    st = h.client.get("/api/v1/m/calendar/state", headers=h.dev).json()
    assert st["connector"]["available"] is True
    assert st["counts"] == {"calendars": 2, "events": 1}
    assert st["window"] == {"start": "2026-08-29T00:00:00Z", "end": "2027-11-27T00:00:00Z"}
    assert st["last_sync_at"] == h.db.kv_get("module_sync:calendar")
    # /status already reports the same last_sync_at for the module
    status = h.client.get("/api/v1/status", headers=h.dev).json()
    assert status["modules"]["calendar"]["last_sync_at"] == st["last_sync_at"]
    assert status["modules"]["calendar"]["available"] is True


def test_status_never_shows_a_module_disabled_on_the_hub(tmp_path):
    hub = hub_with(tmp_path, enabled="contacts")
    _, dev = hub.pair("device")
    _, hub.conn = hub.pair("connector")
    heartbeat(hub, {"calendar": {"available": True, "authorized": True},
                    "contacts": {"available": True, "authorized": True}})
    m = hub.client.get("/api/v1/status", headers=dev).json()["modules"]
    assert m["calendar"] == {"available": False, "authorized": False, "reason": "module_disabled", "version": None,
                             "source": "none", "last_sync_at": None}
    assert m["reminders"]["available"] is False and m["reminders"]["reason"] == "module_disabled"
    assert m["contacts"]["available"] is True and m["contacts"]["source"] == "live"
    hub.client.close()
    hub.db.close()


def test_status_keeps_a_cached_module_available_while_the_mac_is_offline(h):
    m = h.client.get("/api/v1/status", headers=h.dev).json()["modules"]
    assert m["calendar"]["available"] is False and m["calendar"]["source"] == "none"   # nothing synced yet
    heartbeat(h, {"calendar": {"available": True, "authorized": True}})
    sync(h, "calendar", [{"window_start": "2026-08-29T00:00:00Z", "window_end": "2027-11-27T00:00:00Z",
                          "calendars": CALS, "events": []}])
    assert h.client.get("/api/v1/status", headers=h.dev).json()["modules"]["calendar"]["source"] == "live"
    h.db.kv_set("connector_last_heartbeat", "0")                                       # the Mac goes offline
    m = h.client.get("/api/v1/status", headers=h.dev).json()["modules"]
    assert m["calendar"]["available"] is True and m["calendar"]["source"] == "cache"
    assert m["calendar"]["reason"] == "connector_offline"
    assert m["calendar"]["last_sync_at"] == h.db.kv_get("module_sync:calendar")
    assert m["reminders"]["available"] is False and m["reminders"]["source"] == "none"  # never synced
    assert h.client.get("/api/v1/m/calendar/calendars", headers=h.dev).status_code == 200  # served from the cache
    assert h.client.post("/api/v1/connector/m/calendar/clear", headers=h.conn).status_code == 200
    m = h.client.get("/api/v1/status", headers=h.dev).json()["modules"]
    assert m["calendar"]["available"] is False and m["calendar"]["source"] == "none"   # cleared: tile goes away


def test_refresh_creates_one_task_per_minute_and_reaches_the_connector(h):
    r = h.client.post("/api/v1/m/reminders/refresh", headers=h.dev)
    assert r.status_code == 503 and r.json()["error"]["code"] == "connector_offline"
    heartbeat(h, {"reminders": {"available": False, "authorized": False, "reason": "not_enabled_on_mac"}})
    assert h.client.post("/api/v1/m/reminders/refresh", headers=h.dev).status_code == 503
    heartbeat(h, {"reminders": {"available": True, "authorized": True}})
    r1 = h.client.post("/api/v1/m/reminders/refresh", headers=h.dev)
    r2 = h.client.post("/api/v1/m/reminders/refresh", headers=h.dev)
    assert r1.status_code == 202 and r1.json()["kind"] == "reminders.refresh"
    assert r1.json()["task_id"] == r2.json()["task_id"]
    jobs = h.client.get("/api/v1/connector/jobs?wait=0", headers=h.conn).json()["jobs"]
    task = [j for j in jobs if j.get("kind") == "reminders.refresh"]
    assert len(task) == 1 and task[0]["payload"] == {} and task[0]["asset_ids"] == []
    r = h.client.post(f"/api/v1/connector/tasks/{task[0]['task_id']}/complete", headers=h.conn,
                      json={"ok": True, "result": {"synced": True}})
    assert r.json()["state"] == "done"
    assert h.client.get(f"/api/v1/tasks/{task[0]['task_id']}", headers=h.dev).json()["state"] == "done"


# ---- calendar reads -----------------------------------------------------------------------------------------------
@pytest.fixture
def cal(h):
    evs = [
        event("a", "2026-12-01T09:00:00Z", "2026-12-01T10:00:00Z"),
        event("b", "2026-11-30T22:00:00Z", "2026-12-02T08:00:00Z", cal=CAL_H),            # multi-day, overlaps
        {**event("c", "2026-12-03T00:00:00Z", "2026-12-04T00:00:00Z"), "all_day": True},    # floating all-day
        event("d", "2026-12-05T12:00:00Z", "2026-12-05T12:00:00Z"),                         # zero-length
        event("e", "2027-03-01T09:00:00Z", "2027-03-01T10:00:00+01:00", recurring=True),   # normalised end
    ]
    sync(h, "calendar", [{"calendars": CALS, "events": evs}])
    return h


def _ev_ids(r):
    return [e["title"] for e in r.json()["events"]]


def test_calendars_list(cal):
    out = cal.client.get("/api/v1/m/calendar/calendars", headers=cal.dev).json()["calendars"]
    assert [(c["title"], c["event_count"], c["writable"], c["color"]) for c in out] == [
        ("Work", 4, True, "#1E88E5"), ("Home", 1, False, None)]  # ordered by source: iCloud < On My Mac


def test_events_range_overlap_rules(cal):
    get = lambda q: cal.client.get(f"/api/v1/m/calendar/events?{q}", headers=cal.dev)
    assert _ev_ids(get("from=2026-12-01T00:00:00Z&to=2026-12-02T00:00:00Z")) == ["Event b", "Event a"]
    assert _ev_ids(get("from=2026-12-02T08:00:00Z&to=2026-12-03T00:00:00Z")) == []          # ends exactly at from
    assert _ev_ids(get("from=2026-12-05T12:00:00Z&to=2026-12-06T00:00:00Z")) == ["Event d"]  # zero-length at from
    assert _ev_ids(get("from=2026-12-01T00:00:00Z&to=2026-12-31T00:00:00Z&calendar_id=" + CAL_H)) == ["Event b"]
    e = get("from=2027-02-01T00:00:00Z&to=2027-04-01T00:00:00Z").json()["events"][0]
    assert e["end_at"] == "2027-03-01T09:00:00Z" and e["recurring"] is True and e["all_day"] is False
    allday = get("from=2026-12-03T00:00:00Z&to=2026-12-04T00:00:00Z").json()["events"][0]
    assert allday["all_day"] is True and allday["start_at"] == "2026-12-03T00:00:00Z"
    r = get("from=2026-11-01T00:00:00Z&to=2027-12-01T00:00:00Z&limit=2")
    assert len(r.json()["events"]) == 2 and r.json()["truncated"] is True


@pytest.mark.parametrize("q", ["", "from=2026-12-01T00:00:00Z", "from=bad&to=2026-12-02T00:00:00Z",
                               "from=2026-12-02T00:00:00Z&to=2026-12-01T00:00:00Z",
                               "from=2026-01-01T00:00:00Z&to=2027-03-01T00:00:00Z",
                               "from=2026-12-01T00:00:00Z&to=2026-12-02T00:00:00Z&limit=0",
                               "from=2026-12-01T00:00:00Z&to=2026-12-02T00:00:00Z&calendar_id=nope"])
def test_events_bad_queries(cal, q):
    assert cal.client.get(f"/api/v1/m/calendar/events?{q}", headers=cal.dev).status_code in (400, 422)


def test_event_detail(cal):
    eid = oid("ev", "a")
    r = cal.client.get(f"/api/v1/m/calendar/events/{eid}", headers=cal.dev)
    assert r.status_code == 200 and r.json()["title"] == "Event a" and r.json()["attendee_count"] == 0
    assert cal.client.get(f"/api/v1/m/calendar/events/{oid('ev', 'zz')}", headers=cal.dev).status_code == 404
    assert cal.client.get("/api/v1/m/calendar/events/not-an-id", headers=cal.dev).status_code == 400


# ---- reminders ----------------------------------------------------------------------------------------------------
L1, L2 = oid("list", 1), oid("list", 2)


def rem(i, lst=L1, **kw):
    return {"id": oid("r", i), "list_id": lst, "title": f"R{i}", **kw}


@pytest.fixture
def rems(h):
    items = [rem(1, due_at="2026-12-03T09:00:00Z"), rem(2), rem(3, due_at="2026-12-01T00:00:00Z", due_all_day=True,
                                                               priority=1),
             rem(4, completed=True, completed_at="2026-11-20T10:00:00Z"),
             rem(5, completed=True, completed_at="2026-11-25T10:00:00Z"), rem(6, lst=L2, notes="synthetic")]
    sync(h, "reminders", [{"lists": [{"id": L1, "title": "Groceries", "color": "#ff0000"},
                                     {"id": L2, "title": "Errands"}], "reminders": items}])
    return h


def test_reminder_lists_with_counts(rems):
    out = rems.client.get("/api/v1/m/reminders/lists", headers=rems.dev).json()["lists"]
    assert [(x["title"], x["open_count"], x["completed_count"]) for x in out] == [("Errands", 1, 0),
                                                                                 ("Groceries", 3, 2)]


def test_reminder_ordering_and_status(rems):
    get = lambda q: [x["title"] for x in rems.client.get(f"/api/v1/m/reminders/items?{q}",
                                                         headers=rems.dev).json()["items"]]
    assert get(f"list_id={L1}") == ["R3", "R1", "R2"]                    # by due date, undated last
    assert get(f"list_id={L1}&status=completed") == ["R5", "R4"]         # most recently completed first
    assert get(f"list_id={L1}&status=all") == ["R3", "R1", "R2", "R5", "R4"]
    assert get("status=open") == ["R3", "R1", "R2", "R6"]
    assert rems.client.get("/api/v1/m/reminders/items?status=bogus", headers=rems.dev).status_code in (400, 422)


def test_reminder_pagination(rems):
    seen, cursor = [], None
    while True:
        q = f"status=all&limit=2" + (f"&cursor={cursor}" if cursor else "")
        body = rems.client.get(f"/api/v1/m/reminders/items?{q}", headers=rems.dev).json()
        seen += [x["title"] for x in body["items"]]
        cursor = body["next_cursor"]
        if not cursor:
            break
    assert seen == ["R3", "R1", "R2", "R6", "R5", "R4"]
    for bad in ("%%%", "bm9wZQ", "x" * 600):
        assert rems.client.get(f"/api/v1/m/reminders/items?cursor={bad}", headers=rems.dev).status_code == 400


def test_reminder_detail(rems):
    r = rems.client.get(f"/api/v1/m/reminders/items/{oid('r', 3)}", headers=rems.dev).json()
    assert r["due_all_day"] is True and r["priority"] == 1 and r["completed"] is False
    assert rems.client.get(f"/api/v1/m/reminders/items/{oid('r', 99)}", headers=rems.dev).status_code == 404


# ---- contacts -----------------------------------------------------------------------------------------------------
G1, G2 = oid("g", 1), oid("g", 2)


@pytest.fixture
def people(h):
    cs = [
        {"id": oid("c", 1), "given_name": "Élodie", "family_name": "Zola", "phones": [{"label": "mobile",
                                                                                      "value": "+39 333 123 4567"}],
         "group_ids": [G1]},
        {"id": oid("c", 2), "given_name": "Ada", "family_name": "Lovelace", "emails": [{"label": "work",
                                                                                     "value": "ada@example.org"}],
         "birthday": "1815-12-10", "group_ids": [G1, G2]},
        {"id": oid("c", 3), "kind": "organization", "organization": "Acme Synthetic Ltd"},
        {"id": oid("c", 4), "emails": [{"label": "home", "value": "nobody@example.net"}]},
        {"id": oid("c", 5), "given_name": "Ödön", "family_name": "Ábel", "birthday": "--04-01"},
        {"id": oid("c", 6), "given_name": "9lives", "addresses": [{"label": "home", "city": "Testville"}]},
    ]
    sync(h, "contacts", [{"groups": [{"id": G1, "name": "Family"}, {"id": G2, "name": "Work"}], "contacts": cs[:3]},
                         {"contacts": cs[3:]}])
    return h


def _names(r):
    return [x["display_name"] for x in r.json()["items"]]


def test_contacts_sorted_with_sections_and_fallback_names(people):
    r = people.client.get("/api/v1/m/contacts/contacts", headers=people.dev)
    items = r.json()["items"]
    assert [(x["display_name"], x["section"]) for x in items] == [
        ("9lives", "#"), ("Ödön Ábel", "A"), ("Acme Synthetic Ltd", "A"), ("Ada Lovelace", "L"),
        ("nobody@example.net", "N"), ("Élodie Zola", "Z")]
    ada = items[3]
    assert ada["primary_email"] == "ada@example.org" and ada["primary_phone"] is None


def test_contacts_search_is_accent_insensitive_and_matches_phone_digits(people):
    get = lambda q: _names(people.client.get(f"/api/v1/m/contacts/contacts?q={q}", headers=people.dev))
    assert get("elodie") == ["Élodie Zola"]
    assert get("ZOLA") == ["Élodie Zola"]
    assert get("ada lov") == ["Ada Lovelace"]
    assert get("3331234") == ["Élodie Zola"]
    assert get("example") == ["Ada Lovelace", "nobody@example.net"]
    assert get("100%25") == []      # LIKE wildcards are escaped
    assert get("_") == []
    assert people.client.get("/api/v1/m/contacts/contacts?q=" + "x" * 101, headers=people.dev).status_code in (400, 422)


def test_contacts_groups_and_membership_replacement(people):
    groups = people.client.get("/api/v1/m/contacts/groups", headers=people.dev).json()["groups"]
    assert [(g["name"], g["member_count"]) for g in groups] == [("Family", 2), ("Work", 1)]
    assert _names(people.client.get(f"/api/v1/m/contacts/contacts?group_id={G2}", headers=people.dev)) == \
        ["Ada Lovelace"]
    # New sync: Ada leaves Work, Élodie is deleted on the Mac.
    sync(people, "contacts", [{"groups": [{"id": G1, "name": "Family"}, {"id": G2, "name": "Work"}],
                               "contacts": [{"id": oid("c", 2), "given_name": "Ada", "family_name": "Lovelace",
                                             "group_ids": [G1]}]}])
    groups = people.client.get("/api/v1/m/contacts/groups", headers=people.dev).json()["groups"]
    assert [(g["name"], g["member_count"]) for g in groups] == [("Family", 1), ("Work", 0)]
    assert people.db.one("SELECT COUNT(*) FROM contacts_members")[0] == 1


def test_contacts_keyset_pagination(people):
    seen, cursor = [], None
    for _ in range(10):
        q = "limit=4" + (f"&cursor={cursor}" if cursor else "")
        body = people.client.get(f"/api/v1/m/contacts/contacts?{q}", headers=people.dev).json()
        seen += [x["display_name"] for x in body["items"]]
        cursor = body["next_cursor"]
        if not cursor:
            break
    assert len(seen) == 6 and len(set(seen)) == 6


def test_contact_detail(people):
    r = people.client.get(f"/api/v1/m/contacts/contacts/{oid('c', 2)}", headers=people.dev).json()
    assert r["display_name"] == "Ada Lovelace" and r["birthday"] == "1815-12-10"
    assert r["emails"] == [{"label": "work", "value": "ada@example.org"}]
    assert r["group_ids"] == [G1, G2]
    r = people.client.get(f"/api/v1/m/contacts/contacts/{oid('c', 6)}", headers=people.dev).json()
    assert r["addresses"][0]["city"] == "Testville" and r["addresses"][0]["street"] is None
    assert people.client.get(f"/api/v1/m/contacts/contacts/{oid('c', 99)}", headers=people.dev).status_code == 404


@pytest.mark.parametrize("bad", [{"birthday": "1815-13-10"}, {"birthday": "10/12/1815"},
                                 {"group_ids": ["Family"]}, {"phones": [{"value": "1"}] * 11},
                                 {"given_name": "x" * 257}, {"kind": "robot"}])
def test_contact_validation(h, bad):
    r = h.client.post("/api/v1/connector/m/contacts/sync", headers=h.conn,
                      json={"sync_id": secrets.token_hex(16), "seq": 0,
                            "contacts": [{"id": oid("c", 1), **bad}]})
    assert r.status_code == 422


def test_fold():
    assert fold("Élodie ÖDÖN ß") == "elodie odon ss"


# ---- platform invariants ------------------------------------------------------------------------------------------
def test_apple_tables_hold_no_asset_ids_and_survive_a_hide(h):
    """The modules add no asset-referencing column (so they need no tombstone trigger or purge hook), the coverage
    invariant still holds with them installed, and a hide leaves no copy of the id in any of their tables."""
    sync(h, "calendar", [{"calendars": CALS, "events": [event(1, "2026-12-01T09:00:00Z", "2026-12-01T10:00:00Z")]}])
    sync(h, "contacts", [{"contacts": [{"id": oid("c", 1), "given_name": "Ada"}]}])
    sync(h, "reminders", [{"lists": [{"id": L1, "title": "L"}], "reminders": [rem(1)]}])
    h.client.post("/api/v1/connector/index", headers=h.conn, json={"assets": synth_assets(2)})
    target = asset_id(1)
    with h.db.lock:
        cols = asset_columns(h.db.conn)
        assert not [c for c in cols if c[0].split("_")[0] in ("calendar", "contacts", "reminders")]
        assert coverage_violations(h.db.conn, h.app.state.visibility.purge_hooks) == []
    r = h.client.post("/api/v1/connector/visibility/delta", headers=h.conn,
                      json={"hidden_add": [target], "hidden_remove": [], "generation": 1})
    assert r.status_code == 200
    with h.db.lock:
        assert text_columns_containing(h.db.conn, target) == {}
    # module data untouched by the hide
    assert h.db.one("SELECT COUNT(*) FROM calendar_events")[0] == 1


def test_register_apple_modules_is_idempotent_and_selective():
    reg = ModuleRegistry()
    register_apple_modules(reg, only=["calendar"])
    register_apple_modules(reg, only=["calendar"])
    assert reg.ids() == ["calendar"]
    m = reg.get("calendar")
    assert m.visual is False and m.task_actions == frozenset({"refresh"}) and m.purge == ()
    assert reg.task_kinds() == ["calendar.refresh"]
    json.dumps(sorted(REGISTRY.task_kinds()))  # sanity: kinds are plain strings
