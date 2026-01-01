# SPDX-FileCopyrightText: 2026 CloudBridge contributors
# SPDX-License-Identifier: AGPL-3.0-only

"""CloudBridge privacy probe: a simulated paired DEVICE that checks one asset id against every ordinary route.

Runs on the hub host (host network), reusing the device_sim pairing state ($STATE). Synthetic assets only.

  python privacy_probe.py check <asset_id> present|absent   exits 1 on any violation
  python privacy_probe.py visibility                        prints the hub's visibility state
  python privacy_probe.py policy strict|balanced|extended [consent]
  python privacy_probe.py revoked-since <seq>                prints whether ids appear in the revoked feed

A hidden asset must be 404 on detail, thumb, preview and original, absent from every listing page, and present in the
revoked feed. Prints JSON; never prints tokens.
"""
from __future__ import annotations

import json
import sys
import time
import urllib.parse

from device_sim import hub_from_state  # same directory


def page_contains(hub, aid: str, max_pages: int = 700) -> bool | None:
    """True/False after walking the whole listing; None if it could not be verified (locked hub or page limit).
    Callers must treat None as a failure: an unverifiable result is never a pass."""
    cur, pages = None, 0
    while pages < max_pages:
        q = "/api/v1/assets?limit=500" + ("&cursor=" + urllib.parse.quote(cur) if cur else "")
        st, body = hub.json("GET", q, expect=(200, 423))
        if st == 423:
            return None
        if any(i["id"] == aid for i in body["items"]):
            return True
        cur, pages = body.get("next_cursor"), pages + 1
        if not cur:
            return False
    return None


def check(aid: str, expect: str) -> int:
    hub, _ = hub_from_state()
    r = {}
    r["detail"], _, _ = hub.req("GET", f"/api/v1/assets/{aid}", expect=())
    r["thumb"], _, _ = hub.req("GET", f"/api/v1/assets/{aid}/thumb", expect=())
    r["preview"], _, _ = hub.req("GET", f"/api/v1/assets/{aid}/preview", expect=())
    r["original"], _, _ = hub.req("GET", f"/api/v1/assets/{aid}/original", expect=())
    r["listed"] = page_contains(hub, aid)
    # Like a real client, start from the cursor recorded when this device first synced (`init-cursor`); the hub only
    # returns ids revoked after the device's pairing position and answers older positions with reset:true.
    from device_sim import load_state
    cursor = load_state().get("revoke_cursor", 0)
    _, rev = hub.json("GET", f"/api/v1/assets/revoked?since={cursor}&limit=1000", expect=(200,))
    if rev.get("reset"):
        _, rev = hub.json("GET", f"/api/v1/assets/revoked?since={rev.get('next_seq')}&limit=1000", expect=(200,))
    revoked_ids = set(rev.get("ids", []))
    seq = rev.get("next_seq")
    feed_complete = not rev.get("reset", False)
    for _ in range(10000):
        if not rev.get("more"):
            break
        if seq is None:
            feed_complete = False
            break
        _, rev = hub.json("GET", f"/api/v1/assets/revoked?since={seq}&limit=1000", expect=(200,))
        revoked_ids |= set(rev.get("ids", []))
        seq = rev.get("next_seq")
    else:
        feed_complete = False
    r["in_revoked_feed"] = aid in revoked_ids
    r["feed_complete"] = feed_complete
    if expect == "absent":
        ok = (all(r[k] == 404 for k in ("detail", "thumb", "preview", "original"))
              and r["listed"] is False and r["in_revoked_feed"] and feed_complete)
    else:
        ok = (r["detail"] == 200 and r["thumb"] == 200 and r["preview"] in (200, 202)
              and r["original"] in (200, 202) and r["listed"] is True)
    print(json.dumps({"check": expect, "ok": ok, **r}, sort_keys=True))
    return 0 if ok else 1


def wait_for(aid: str, expect: str, timeout: int) -> int:
    t0 = time.time()
    while True:
        hub, _ = hub_from_state()
        st, _, _ = hub.req("GET", f"/api/v1/assets/{aid}", expect=())
        if (expect == "absent" and st == 404) or (expect == "present" and st == 200):
            print(json.dumps({"wait": expect, "seconds": round(time.time() - t0, 1)}))
            return check(aid, expect)
        if time.time() - t0 > timeout:
            print(json.dumps({"wait": expect, "timeout": timeout, "last_status": st}))
            return 1
        time.sleep(1)


if __name__ == "__main__":
    cmd = sys.argv[1]
    if cmd == "check":
        sys.exit(check(sys.argv[2], sys.argv[3]))
    if cmd == "wait":
        sys.exit(wait_for(sys.argv[2], sys.argv[3], int(sys.argv[4]) if len(sys.argv) > 4 else 120))
    hub, _ = hub_from_state()
    if cmd == "visibility":
        print(json.dumps(hub.json("GET", "/api/v1/visibility", expect=(200,))[1], sort_keys=True))
    elif cmd == "policy":
        body = {"policy": sys.argv[2], "extended_consent": len(sys.argv) > 3 and sys.argv[3] == "consent"}
        st, b = hub.json("PUT", "/api/v1/visibility/policy", body, expect=())
        print(json.dumps({"status": st, "body": b}, sort_keys=True))
    elif cmd == "init-cursor":
        # Record the device's starting revocation cursor (the pairing position), as a real client does at first sync.
        from device_sim import load_state, save_state
        s = load_state(); s["revoke_cursor"] = int(sys.argv[2]); save_state(s)
        print(json.dumps({"revoke_cursor": s["revoke_cursor"]}))
    elif cmd == "status423":
        st, _, _ = hub.req("GET", "/api/v1/assets?limit=1", expect=())
        print(json.dumps({"assets_status": st}))
    else:
        sys.exit(f"unknown command {cmd}")
