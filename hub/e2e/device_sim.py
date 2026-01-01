# SPDX-FileCopyrightText: 2026 CloudBridge contributors
# SPDX-License-Identifier: AGPL-3.0-only

"""CloudBridge end-to-end device simulator (runs on the hub host; synthetic images only).

Acts as a paired Android device against the live hub, in phases, so the operator can take the Mac connector offline
and back between phases:

  pair <cloudbridge://pair?...>   pair as a device; stores the token in $STATE (0600) — never printed
  browse                          status, first page, deep page via cursor, one thumbnail, albums
  offline-upload                  (connector must be OFFLINE) synthetic JPEG with EXIF, resumable upload with an
                                  injected wrong-offset 409, complete → import_queued; also checks that browsing
                                  still works and previews return 503 connector_offline
  await-import                    (connector back ONLINE) waits for asset_confirmed
  verify                          duplicate prevention (re-POST same sha256) and original-quality check
                                  (download the imported original via the hub and compare SHA-256 byte for byte)

Output: one JSON object per phase on stdout. No tokens, filenames of real photos or locations are printed.
"""
from __future__ import annotations

import base64
import hashlib
import io
import json
import os
import ssl
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from datetime import datetime, timezone

STATE = os.environ.get("STATE", "/state/device.json")


def save_state(s: dict) -> None:
    fd = os.open(STATE, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "w") as f:
        json.dump(s, f)


def load_state() -> dict:
    with open(STATE) as f:
        return json.load(f)


def out(phase: str, **kw) -> None:
    print(json.dumps({"phase": phase, **kw}, sort_keys=True))


class Hub:
    def __init__(self, base: str, ca_pem: str, token: str | None = None):
        self.base = base.rstrip("/")
        self.ctx = ssl.create_default_context(cadata=ca_pem)
        self.ctx.minimum_version = ssl.TLSVersion.TLSv1_2
        self.token = token

    def req(self, method: str, path: str, body: bytes | None = None, headers: dict | None = None,
            expect: tuple[int, ...] = (200, 201)) -> tuple[int, dict, bytes]:
        h = dict(headers or {})
        if self.token:
            h["Authorization"] = f"Bearer {self.token}"
        r = urllib.request.Request(self.base + path, data=body, method=method, headers=h)
        try:
            with urllib.request.urlopen(r, context=self.ctx, timeout=60) as resp:
                status, hdrs, data = resp.status, dict(resp.headers), resp.read()
        except urllib.error.HTTPError as e:
            status, hdrs, data = e.code, dict(e.headers), e.read()
        if expect and status not in expect:
            raise RuntimeError(f"{method} {path.split('?')[0]} -> {status} {data[:200]!r}")
        return status, hdrs, data

    def json(self, method: str, path: str, obj=None, expect=(200, 201)):
        body = json.dumps(obj).encode() if obj is not None else None
        st, _, data = self.req(method, path, body, {"Content-Type": "application/json"} if body else None, expect)
        return st, (json.loads(data) if data else None)


def hub_from_state() -> tuple[Hub, dict]:
    s = load_state()
    return Hub(s["base"], s["ca_pem"], s["token"]), s


def synthetic_jpeg(label: str) -> bytes:
    from PIL import Image, ImageDraw
    img = Image.new("RGB", (2400, 1800))
    d = ImageDraw.Draw(img)
    for y in range(0, 1800, 6):
        d.rectangle([0, y, 2400, y + 6], fill=(20 + y // 12, 60 + y // 20, 140))
    d.text((80, 860), label, fill=(255, 255, 255))
    exif = Image.Exif()
    now = datetime.now().strftime("%Y:%m:%d %H:%M:%S")
    exif[0x0132] = now                       # DateTime
    exif[0x010F] = "CloudBridge"             # Make
    exif[0x0110] = "Synthetic E2E"           # Model
    ifd = exif.get_ifd(0x8769)
    ifd[0x9003] = now                        # DateTimeOriginal
    buf = io.BytesIO()
    img.save(buf, "JPEG", quality=92, exif=exif.tobytes())
    return buf.getvalue()


def cmd_pair(uri: str) -> None:
    q = dict(urllib.parse.parse_qsl(urllib.parse.urlparse(uri).query))
    base = f"https://{q['host']}:{q['port']}"
    # Bootstrap: fetch the CA without verification, then require its DER SHA-256 to equal the pinned value.
    raw = ssl.create_default_context()
    raw.check_hostname = False
    raw.verify_mode = ssl.CERT_NONE
    with urllib.request.urlopen(base + "/api/v1/ca", context=raw, timeout=15) as r:
        pem = r.read().decode()
    der = ssl.PEM_cert_to_DER_cert(pem)
    if hashlib.sha256(der).hexdigest() != q["ca"].lower():
        raise SystemExit("CA fingerprint mismatch")
    hub = Hub(base, pem)
    _, rep = hub.json("POST", "/api/v1/pair", {"code": q["code"], "client_name": "e2e-sim",
                                               "platform": "android", "app_version": "e2e"})
    save_state({"base": base, "ca_pem": pem, "token": rep["token"], "client_id": rep["client_id"]})
    out("pair", ok=True, role=rep["role"], client_id=rep["client_id"])


def cmd_browse() -> None:
    hub, _ = hub_from_state()
    _, st = hub.json("GET", "/api/v1/status")
    t0 = time.time()
    _, p1 = hub.json("GET", "/api/v1/assets?limit=200")
    first_ms = int((time.time() - t0) * 1000)
    cur, pages, deep_ms = p1["next_cursor"], 1, []
    while cur and pages < 50:
        t = time.time()
        _, p = hub.json("GET", "/api/v1/assets?limit=200&cursor=" + urllib.parse.quote(cur))
        deep_ms.append(int((time.time() - t) * 1000))
        cur, pages = p["next_cursor"], pages + 1
    aid = p1["items"][0]["id"]
    stt, hdrs, thumb = hub.req("GET", f"/api/v1/assets/{aid}/thumb")
    _, albums = hub.json("GET", "/api/v1/albums")
    out("browse", connector_online=st["connector"]["online"], library_assets=st["library"]["assets"],
        thumbs_available=st["library"]["thumbs_available"], first_page_items=len(p1["items"]), first_page_ms=first_ms,
        pages_walked=pages, deep_page_ms_p50=sorted(deep_ms)[len(deep_ms) // 2] if deep_ms else None,
        thumb_is_jpeg=thumb[:3] == b"\xff\xd8\xff", thumb_bytes=len(thumb),
        album_kinds=sorted({a["kind"] for a in albums["albums"]}), albums=len(albums["albums"]))


def cmd_offline_upload() -> None:
    hub, s = hub_from_state()
    _, st = hub.json("GET", "/api/v1/status")
    offline = not st["connector"]["online"]
    # Browsing while the Mac is offline
    _, p1 = hub.json("GET", "/api/v1/assets?limit=50")
    aid = p1["items"][0]["id"]
    tst, _, thumb = hub.req("GET", f"/api/v1/assets/{aid}/thumb")
    pst, _, _ = hub.req("GET", f"/api/v1/assets/{aid}/preview", expect=())
    # Synthetic photo, uploaded in 2 chunks with an injected wrong offset
    label = "CloudBridge E2E synthetic " + datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    data = synthetic_jpeg(label)
    sha = hashlib.sha256(data).hexdigest()
    _, up = hub.json("POST", "/api/v1/uploads", {
        "sha256": sha, "size": len(data), "filename": "cloudbridge-e2e.jpg", "mime": "image/jpeg",
        "captured_at": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"), "media_type": "image",
        "device_media_id": "e2e-" + sha[:12]})
    uid, half = up["upload_id"], len(data) // 2
    c1 = data[:half]
    hub.req("PUT", f"/api/v1/uploads/{uid}/chunk?offset=0", c1,
            {"Content-Type": "application/octet-stream", "X-Chunk-SHA256": hashlib.sha256(c1).hexdigest()})
    c2 = data[half:]
    wst, _, wbody = hub.req("PUT", f"/api/v1/uploads/{uid}/chunk?offset=0", c2,
                            {"Content-Type": "application/octet-stream",
                             "X-Chunk-SHA256": hashlib.sha256(c2).hexdigest()}, expect=(409,))
    resume_at = json.loads(wbody).get("received_bytes") if wbody else None
    hub.req("PUT", f"/api/v1/uploads/{uid}/chunk?offset={resume_at}", c2,
            {"Content-Type": "application/octet-stream", "X-Chunk-SHA256": hashlib.sha256(c2).hexdigest()})
    _, comp = hub.json("POST", f"/api/v1/uploads/{uid}/complete")
    _, after = hub.json("GET", f"/api/v1/uploads/{uid}")
    s.update(upload_id=uid, sha256=sha, size=len(data))
    save_state(s)
    out("offline-upload", connector_offline=offline, browse_ok=len(p1["items"]) > 0, thumb_status=tst,
        thumb_is_jpeg=thumb[:3] == b"\xff\xd8\xff", preview_status_while_offline=pst,
        wrong_offset_status=wst, resumed_at=resume_at, half=half, state_after_complete=after["state"],
        sha256=sha, size=len(data))


def cmd_await_import(timeout_s: int = 600) -> None:
    hub, s = hub_from_state()
    t0, state = time.time(), None
    while time.time() - t0 < timeout_s:
        _, u = hub.json("GET", f"/api/v1/uploads/{s['upload_id']}")
        state = u["state"]
        if state in ("asset_confirmed", "failed"):
            break
        time.sleep(3)
    s["photos_asset_id"] = u.get("photos_asset_id")
    save_state(s)
    out("await-import", state=state, seconds=int(time.time() - t0), photos_asset_id=u.get("photos_asset_id"),
        error=u.get("error"))


def cmd_verify() -> None:
    hub, s = hub_from_state()
    # Duplicate prevention: same sha256 again
    st, dup = hub.json("POST", "/api/v1/uploads", {
        "sha256": s["sha256"], "size": s["size"], "filename": "cloudbridge-e2e.jpg", "mime": "image/jpeg",
        "captured_at": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"), "media_type": "image",
        "device_media_id": "e2e-dup"})
    # Original quality: download the imported asset's original through hub + connector
    aid, t0 = s["photos_asset_id"], time.time()
    data = b""
    while time.time() - t0 < 300:
        code, hdrs, body = hub.req("GET", f"/api/v1/assets/{aid}/original", expect=(200, 202, 404, 503))
        if code == 200:
            data = body
            break
        time.sleep(3)
    got = hashlib.sha256(data).hexdigest() if data else None
    out("verify", duplicate_status=st, duplicate_same_upload=dup["upload_id"] == s["upload_id"],
        duplicate_state=dup["state"], original_http=code, original_bytes=len(data),
        original_sha256_matches=(got == s["sha256"]), uploaded_sha256=s["sha256"], downloaded_sha256=got)


if __name__ == "__main__":
    cmd = sys.argv[1]
    {"pair": lambda: cmd_pair(sys.argv[2]), "browse": cmd_browse, "offline-upload": cmd_offline_upload,
     "await-import": cmd_await_import, "verify": cmd_verify}[cmd]()
