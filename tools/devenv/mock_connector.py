# SPDX-FileCopyrightText: 2026 CloudBridge contributors
# SPDX-License-Identifier: AGPL-3.0-only

"""CloudBridge mock connector: speaks the real Mac connector protocol (hub API sections 1, 5, 5a-5c, 11) and
serves the synthetic library of synthetic_dataset.py. No Mac, no Apple device, no real data.

What it does, like bridge/Sources/BridgeCore/Connector.swift:
- pairs as role `connector` with a one-time code (`cloudbridge-hub pair --role connector`), pinning the hub CA from
  the pairing URI's `ca=` fingerprint, and keeps its token in a 0600 state file;
- heartbeats every 20 s (Photos authorized, library available, modules calendar/contacts/reminders available);
- runs the visibility sweep first (the hidden synthetic items' ordinary ids become tombstones, which opens the 423
  gate), then every 5 minutes and whenever the hub answers `sweep_required`;
- uploads the index in batches of <= 1000 assets, then albums and memberships, then its cursor token;
- uploads thumbnails for /connector/thumbs/missing;
- answers jobs: fetch_preview / fetch_original (content PUT), import_upload (device backups become new synthetic
  assets), private.list/thumb/preview/original (Hidden album relay, every item flagged synthetic), and module tasks
  `<module>.refresh`;
- syncs calendar, reminders and contacts in ordered chunks.

Standard library only (plus synthetic_dataset.py next to it).

    python3 mock_connector.py run --hub https://127.0.0.1:18650 \
        --pairing-uri 'cloudbridge://pair?v=1&host=127.0.0.1&port=18650&code=...&ca=...' --state ./state

`--pairing-file FILE` reads the URI from the output of `cloudbridge-hub pair` instead (the dev compose bootstrap);
`CB_MOCK_PAIRING_URI` is read when neither is given. Tokens are never printed.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import secrets
import ssl
import sys
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from datetime import date, datetime, timezone
from pathlib import Path
from typing import Callable

sys.path.insert(0, str(Path(__file__).resolve().parent))
import synthetic_dataset as sd  # noqa: E402

VERSION = "mock-0.1.0"
MODULES = ("calendar", "contacts", "reminders")
HEX32 = re.compile(r"[0-9a-f]{32}")
PAIR_URI_RE = re.compile(r"cloudbridge://pair\?\S+")


def log(msg: str) -> None:
    print(f"{datetime.now(timezone.utc).strftime('%H:%M:%S')} mock-connector: {msg}", flush=True)


# ---- transport --------------------------------------------------------------------------------------------------------
class HubError(Exception):
    def __init__(self, method: str, path: str, status: int, body: bytes):
        super().__init__(f"{method} {path.split('?')[0]} -> HTTP {status} {body[:160]!r}")
        self.status, self.body = status, body


Transport = Callable[..., tuple[int, dict, bytes]]


class HttpTransport:
    """HTTPS to the hub, trusting only the pinned CA (no system roots, no insecure fallback after pairing)."""

    def __init__(self, base: str, ca_pem: str | None):
        self.base = base.rstrip("/")
        if ca_pem:
            self.ctx = ssl.create_default_context(cadata=ca_pem)
        else:  # only used for GET /api/v1/ca before pinning; the PEM is then checked against the fingerprint
            self.ctx = ssl.create_default_context()
            self.ctx.check_hostname = False
            self.ctx.verify_mode = ssl.CERT_NONE
        self.ctx.minimum_version = ssl.TLSVersion.TLSv1_2

    def __call__(self, method: str, path: str, body: bytes | None = None, headers: dict | None = None,
                 timeout: float = 60) -> tuple[int, dict, bytes]:
        req = urllib.request.Request(self.base + path, data=body, method=method, headers=dict(headers or {}))
        try:
            with urllib.request.urlopen(req, context=self.ctx, timeout=timeout) as r:
                return r.status, {k.lower(): v for k, v in r.headers.items()}, r.read()
        except urllib.error.HTTPError as e:
            return e.code, {k.lower(): v for k, v in e.headers.items()}, e.read()


def parse_pairing(text: str) -> dict:
    """Pairing URI (or `cloudbridge-hub pair` output containing it) -> {code, ca, host, port}."""
    m = PAIR_URI_RE.search(text or "")
    if not m:
        raise ValueError("no cloudbridge://pair URI found")
    q = urllib.parse.parse_qs(urllib.parse.urlsplit(m.group(0)).query)
    out = {k: q[k][0] for k in ("code", "ca", "host", "port") if k in q}
    if not out.get("code") or not re.fullmatch(r"[0-9a-f]{64}", out.get("ca", "")):
        raise ValueError("pairing URI lacks code or ca")
    return out


def ca_der_sha256(pem: str) -> str:
    return hashlib.sha256(ssl.PEM_cert_to_DER_cert(pem)).hexdigest()


# ---- the connector ----------------------------------------------------------------------------------------------------
class MockConnector:
    def __init__(self, library: sd.SyntheticLibrary, transport: Transport, token: str | None = None,
                 state_dir: Path | None = None):
        self.lib = library
        self.t = transport
        self.token = token
        self.state_dir = state_dir
        self.imports: dict[str, dict] = {}  # asset id -> {"photo", "mime", "path"|"data"}
        self.stats = {"jobs": 0, "thumbs": 0, "tasks": 0, "private": 0, "imports": 0, "sweeps": 0}
        self._sweep_needed = threading.Event()
        self._sweep_needed.set()
        self._lock = threading.Lock()
        self._load_imports()

    # -- plumbing --
    def req(self, method: str, path: str, body: bytes | None = None, headers: dict | None = None,
            expect: tuple[int, ...] = (200, 201), timeout: float = 60) -> tuple[int, dict, bytes]:
        h = dict(headers or {})
        if self.token:
            h["Authorization"] = f"Bearer {self.token}"
        st, hdrs, data = self.t(method, path, body, h, timeout=timeout)
        if expect and st not in expect:
            raise HubError(method, path, st, data)
        return st, hdrs, data

    def json(self, method: str, path: str, obj=None, expect=(200, 201), timeout: float = 60):
        body = json.dumps(obj, separators=(",", ":")).encode() if obj is not None else None
        _, _, data = self.req(method, path, body, {"Content-Type": "application/json"} if body is not None else None,
                              expect, timeout)
        return json.loads(data) if data else None

    def put(self, path: str, data: bytes, ctype: str, headers: dict | None = None, expect=(200, 201)):
        return self.req("PUT", path, data, {"Content-Type": ctype, **(headers or {})}, expect)

    # -- pairing --
    def pair(self, code: str, name: str = "mock-connector") -> dict:
        body = self.json("POST", "/api/v1/pair", {"code": code, "client_name": name, "platform": "macos",
                                                  "app_version": VERSION}, expect=(201,))
        if body.get("role") != "connector":
            raise RuntimeError("the pairing code was not created for role connector")
        self.token = body["token"]
        return {"client_id": body["client_id"], "token": body["token"]}

    # -- heartbeat / visibility --
    def heartbeat(self) -> dict:
        mods = {m: {"available": True, "authorized": True, "reason": None, "version": "1"} for m in MODULES}
        r = self.json("POST", "/api/v1/connector/heartbeat",
                      {"version": VERSION, "photos_authorized": True, "library_available": True, "modules": mods})
        if r.get("sweep_required"):
            self._sweep_needed.set()
        return r

    def sweep(self) -> dict:
        """One authoritative final sweep: the hidden synthetic items' ordinary ids (docs/api-reference.md section 5b)."""
        ids = self.lib.hidden_ordinary_ids()
        sweep_id, gen = secrets.token_hex(16), int(time.time() * 1000)
        chunks = [ids[i:i + 5000] for i in range(0, len(ids), 5000)] or [[]]
        res = {}
        for seq, part in enumerate(chunks):
            res = self.json("POST", "/api/v1/connector/visibility/sweep",
                            {"sweep_id": sweep_id, "seq": seq, "hidden_ids": part, "final": seq == len(chunks) - 1,
                             "generation": gen})
        self._sweep_needed.clear()
        self.stats["sweeps"] += 1
        return res

    # -- index --
    def index(self, force: bool = False) -> int:
        token = self.lib.token()
        state = self.json("GET", "/api/v1/connector/index/state")
        if not force and state.get("cursor_token") == token and state.get("assets", 0) >= len(self.lib.visible):
            return 0
        sent = 0
        for batch in self.lib.index_batches(1000):
            self.json("POST", "/api/v1/connector/index", {"assets": batch})
            sent += len(batch)
        albums, members = self.lib.albums()
        self.json("POST", "/api/v1/connector/index", {"albums": albums})
        chunk: dict[str, list[str]] = {}
        size = 0
        for aid, ids in members.items():
            chunk[aid], size = ids, size + len(ids)
            if size >= 20_000:
                self.json("POST", "/api/v1/connector/index", {"album_members": chunk})
                chunk, size = {}, 0
        if chunk:
            self.json("POST", "/api/v1/connector/index", {"album_members": chunk})
        imported = [rec["photo"].index_record() | rec.get("extra", {}) for rec in self.imports.values()]
        for i in range(0, len(imported), 1000):
            self.json("POST", "/api/v1/connector/index", {"assets": imported[i:i + 1000]})
        self.json("POST", "/api/v1/connector/index", {"cursor_token": token})
        return sent

    def upload_thumbs(self, limit: int | None = None) -> int:
        done, failed = 0, set()
        while limit is None or done < limit:
            ids = self.json("GET", "/api/v1/connector/thumbs/missing?limit=500")["ids"]
            todo = [i for i in ids if i not in failed]
            if not todo:
                break
            for aid in todo:
                photo = self._photo(aid)
                if photo is None:
                    failed.add(aid)
                    continue
                st, _, _ = self.put(f"/api/v1/connector/assets/{aid}/thumb", self.lib.thumb(photo), "image/jpeg",
                                    expect=())
                if st == 200:
                    done += 1
                else:
                    failed.add(aid)
                if limit is not None and done >= limit:
                    break
        self.stats["thumbs"] += done
        return done

    # -- modules --
    def sync_module(self, module: str) -> dict:
        chunks = self.lib.module_chunks(module)
        sync_id = secrets.token_hex(16)
        out = {}
        for seq, c in enumerate(chunks):
            out = self.json("POST", f"/api/v1/connector/m/{module}/sync",
                            {"sync_id": sync_id, "seq": seq, "final": seq == len(chunks) - 1, **c})
        return out

    def sync_modules(self) -> dict:
        res = {}
        for m in MODULES:
            try:
                res[m] = self.sync_module(m)
            except HubError as e:  # 409 module_disabled when the hub does not enable it
                res[m] = {"ok": False, "status": e.status}
        return res

    # -- jobs --
    def poll_jobs(self, wait: int = 25) -> list[dict]:
        return self.json("GET", f"/api/v1/connector/jobs?wait={wait}", timeout=wait + 30)["jobs"]

    def process_jobs(self, wait: int = 0) -> int:
        jobs = self.poll_jobs(wait)
        for j in jobs:
            self.handle(j)
        return len(jobs)

    def handle(self, job: dict) -> None:
        kind = job.get("kind", "")
        try:
            if kind.startswith("private."):
                self._private(job)
            elif job.get("task_id"):
                self._task(job)
            elif kind in ("fetch_preview", "fetch_original"):
                self._fetch(job)
            elif kind == "import_upload":
                self._import(job)
            else:
                self.json("POST", f"/api/v1/connector/jobs/{job['job_id']}/complete",
                          {"ok": False, "error": "unknown_kind"})
            self.stats["jobs"] += 1
        except HubError as e:
            log(f"job {kind}: HTTP {e.status}")

    def _photo(self, aid: str) -> sd.Photo | None:
        rec = self.imports.get(aid)
        return rec["photo"] if rec else self.lib.by_id(aid)

    def _fetch(self, job: dict) -> None:
        aid, jid = job.get("asset_id") or "", job["job_id"]
        photo = self._photo(aid)
        if photo is None:
            self.json("POST", f"/api/v1/connector/jobs/{jid}/complete", {"ok": False, "error": "asset_not_found"})
            return
        if job["kind"] == "fetch_preview":
            data, ctype, name = self.lib.preview(photo), "image/jpeg", "preview.jpg"
        elif aid in self.imports:
            data, ctype, name = self._import_bytes(aid), self.imports[aid]["mime"], photo.filename
        else:
            data, ctype, name = self.lib.original(photo), "image/jpeg", photo.filename
        self.put(f"/api/v1/connector/jobs/{jid}/content", data, ctype,
                 {"X-Content-SHA256": hashlib.sha256(data).hexdigest(), "X-Filename": name})

    def _private(self, job: dict) -> None:
        jid = job["job_id"]
        if not HEX32.fullmatch(jid or ""):
            return
        path = f"/api/v1/connector/private/{jid}"
        kind = job["kind"]
        self.stats["private"] += 1
        if kind == "private.list":
            body = self.lib.private_list(int(job.get("offset") or 0), int(job.get("limit") or 200))
            self.put(f"{path}/content", json.dumps(body).encode(), "application/json")
            return
        photo = self.lib.by_private_id(job.get("private_id") or "")
        if photo is None:  # serves only its own synthetic hidden items
            self.json("POST", f"{path}/fail", {"error": "not_found"})
            return
        if kind == "private.thumb":
            self.put(f"{path}/content", self.lib.thumb(photo, 384), "image/jpeg")
        elif kind == "private.preview":
            self.put(f"{path}/content", self.lib.preview(photo), "image/jpeg")
        elif kind == "private.original":
            data = self.lib.original(photo)
            start, length = int(job.get("range_start") or 0), int(job.get("range_length") or 0)
            self.put(f"{path}/content", data[start:start + length] if start < len(data) else b"", "image/jpeg",
                     {"X-Private-Total": str(len(data))})
        else:
            self.json("POST", f"{path}/fail", {"error": "unknown_kind"})

    def _task(self, job: dict) -> None:
        tid, kind = job["task_id"], job.get("kind", "")
        module, _, action = kind.partition(".")
        self.stats["tasks"] += 1
        if module in MODULES and action == "refresh":
            try:
                self.sync_module(module)
                body = {"ok": True, "result": None, "error": None}
            except HubError:
                body = {"ok": False, "result": None, "error": "sync_failed"}
        else:  # library.fetch_live / fetch_variant: the synthetic library has no Live Photos or edits
            body = {"ok": False, "result": None, "error": "unsupported"}
        self.json("POST", f"/api/v1/connector/tasks/{tid}/complete", body)

    # -- device backups (import_upload) --
    def _import(self, job: dict) -> None:
        jid, uid = job["job_id"], job.get("upload_id") or ""
        st, hdrs, data = self.req("GET", f"/api/v1/connector/uploads/{uid}/content", expect=())
        if st != 200:
            self.json("POST", f"/api/v1/connector/jobs/{jid}/complete", {"ok": False, "error": f"http_{st}"})
            return
        sha = hashlib.sha256(data).hexdigest()
        local = f"SYNTH-UPLOAD-{sha[:24]}/L0/001"
        mime = (hdrs.get("content-type") or "application/octet-stream").split(";")[0]
        captured = hdrs.get("x-captured-at") or datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
        n = 900_000 + len(self.imports) + 1
        photo = sd.Photo(n=n, local_identifier=local, id=sd.ordinary_id(local), private_id=sd.private_id(local),
                         created_at=captured, kind="landscape", width=2048, height=1536, favorite=False,
                         subtypes=(), hidden=False, exif={}, location=None, filename=f"UPLOAD_{n}.JPG",
                         seed=self.lib.seed)
        rec = {"photo": photo, "mime": mime if mime.startswith(("image/", "video/")) else "application/octet-stream",
               "extra": {"media_type": "video" if mime.startswith("video/") else "image", "file_size": len(data)}}
        self._store_import(photo.id, rec, data)
        self.json("POST", "/api/v1/connector/index", {"assets": [photo.index_record() | rec["extra"]]})
        thumb = sd.render(photo, 256, 192, label="UPLOAD").to_jpeg(80)
        self.put(f"/api/v1/connector/assets/{photo.id}/thumb", thumb, "image/jpeg")
        self.json("POST", f"/api/v1/connector/jobs/{jid}/complete",
                  {"ok": True, "photos_asset_id": photo.id, "error": None})
        self.stats["imports"] += 1

    def _store_import(self, aid: str, rec: dict, data: bytes) -> None:
        if self.state_dir:
            d = self.state_dir / "imports"
            d.mkdir(mode=0o700, parents=True, exist_ok=True)
            (d / f"{aid}.bin").write_bytes(data)
            p = rec["photo"]
            meta = {"local": p.local_identifier, "n": p.n, "created_at": p.created_at, "mime": rec["mime"],
                    "extra": rec["extra"]}
            (d / f"{aid}.json").write_text(json.dumps(meta))
        else:
            rec["data"] = data
        self.imports[aid] = rec

    def _import_bytes(self, aid: str) -> bytes:
        rec = self.imports[aid]
        return rec["data"] if "data" in rec else (self.state_dir / "imports" / f"{aid}.bin").read_bytes()

    def _load_imports(self) -> None:
        d = self.state_dir / "imports" if self.state_dir else None
        if not d or not d.is_dir():
            return
        for f in sorted(d.glob("*.json")):
            m = json.loads(f.read_text())
            p = sd.Photo(n=m["n"], local_identifier=m["local"], id=sd.ordinary_id(m["local"]),
                         private_id=sd.private_id(m["local"]), created_at=m["created_at"], kind="landscape",
                         width=2048, height=1536, favorite=False, subtypes=(), hidden=False, exif={},
                         location=None, filename=f"UPLOAD_{m['n']}.JPG", seed=self.lib.seed)
            self.imports[p.id] = {"photo": p, "mime": m["mime"], "extra": m["extra"]}

    # -- one full pass (used at start and by the tests) --
    def bootstrap(self, thumbs: bool = True) -> dict:
        self.heartbeat()
        sweep = self.sweep()
        sent = self.index()
        n_thumbs = self.upload_thumbs() if thumbs else 0
        mods = self.sync_modules()
        return {"sweep_verified": sweep.get("verified"), "tombstones": sweep.get("tombstones"), "indexed": sent,
                "thumbs": n_thumbs, "modules": {m: r.get("ok") for m, r in mods.items()}}

    # -- long-running service --
    def run_forever(self) -> None:
        stop = threading.Event()

        def every(seconds: float, fn, name: str):
            def loop():
                while not stop.is_set():
                    try:
                        fn()
                    except Exception as e:  # noqa: BLE001 - keep the service alive, log the category only
                        log(f"{name}: {type(e).__name__}: {str(e)[:160]}")
                    stop.wait(seconds)
            threading.Thread(target=loop, name=name, daemon=True).start()

        log(f"bootstrap: {json.dumps(self.bootstrap())}")
        last = {"sweep": time.monotonic(), "modules": time.monotonic()}

        def maintenance():
            now = time.monotonic()
            if self._sweep_needed.is_set() or now - last["sweep"] >= 300:
                self.sweep()
                last["sweep"] = now
            self.index()
            self.upload_thumbs()
            if now - last["modules"] >= 600:
                self.sync_modules()
                last["modules"] = now

        every(20, self.heartbeat, "heartbeat")
        every(15, maintenance, "maintenance")
        log("serving jobs (long poll)")
        while True:
            try:
                jobs = self.poll_jobs(25)
                for j in jobs:  # private relay jobs are short; answer them in parallel like the real connector
                    threading.Thread(target=self.handle, args=(j,), daemon=True).start()
            except Exception as e:  # noqa: BLE001
                log(f"jobs: {type(e).__name__}: {str(e)[:160]}")
                time.sleep(2)


# ---- state + CLI --------------------------------------------------------------------------------------------------------
def load_state(path: Path) -> dict | None:
    try:
        return json.loads(path.read_text())
    except (FileNotFoundError, ValueError):
        return None


def save_state(path: Path, state: dict) -> None:
    path.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "w") as f:
        json.dump(state, f)


def connect(hub: str, state_dir: Path, pairing_text: str | None) -> tuple[HttpTransport, str]:
    """Returns (pinned transport, token): the saved pairing if it still works, else a new pairing."""
    sf = state_dir / "connector.json"
    st = load_state(sf)
    if st and st.get("hub") == hub:
        t = HttpTransport(hub, st["ca_pem"])
        code, _, _ = t("GET", "/api/v1/me", headers={"Authorization": f"Bearer {st['token']}"})
        if code == 200:
            log("using the saved pairing")
            return t, st["token"]
        log(f"saved pairing refused (HTTP {code}); pairing again")
    if not pairing_text:
        raise SystemExit("not paired: give --pairing-uri, --pairing-file or CB_MOCK_PAIRING_URI")
    p = parse_pairing(pairing_text)
    status, _, pem = HttpTransport(hub, None)("GET", "/api/v1/ca")
    if status != 200 or ca_der_sha256(pem.decode()) != p["ca"]:
        raise SystemExit("the hub CA does not match the pairing URI's ca= fingerprint; refusing to pair")
    t = HttpTransport(hub, pem.decode())
    mc = MockConnector(sd.SyntheticLibrary(photos=0, hidden=0), t)
    res = mc.pair(p["code"])
    save_state(sf, {"hub": hub, "ca_pem": pem.decode(), "token": res["token"], "client_id": res["client_id"]})
    log(f"paired as connector (client {res['client_id'][:8]}...)")
    return t, res["token"]


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description="CloudBridge mock connector (synthetic library)")
    sub = ap.add_subparsers(dest="cmd", required=True)
    r = sub.add_parser("run", help="pair if needed, bootstrap the synthetic library, then serve jobs")
    r.add_argument("--hub", default=os.environ.get("CB_MOCK_HUB", "https://127.0.0.1:8640"))
    r.add_argument("--state", default=os.environ.get("CB_MOCK_STATE", "./mock-connector-state"))
    r.add_argument("--pairing-uri", default=None)
    r.add_argument("--pairing-file", default=os.environ.get("CB_MOCK_PAIRING_FILE"))
    r.add_argument("--wait-pairing-s", type=int, default=60, help="wait this long for --pairing-file to appear")
    r.add_argument("--seed", type=int, default=int(os.environ.get("CB_MOCK_SEED", sd.DEFAULT_SEED)))
    r.add_argument("--photos", type=int, default=int(os.environ.get("CB_MOCK_PHOTOS", sd.DEFAULT_PHOTOS)))
    r.add_argument("--hidden", type=int, default=int(os.environ.get("CB_MOCK_HIDDEN", sd.DEFAULT_HIDDEN)))
    r.add_argument("--once", action="store_true", help="bootstrap and exit (no job loop)")
    args = ap.parse_args(argv)

    state_dir = Path(args.state)
    pairing = args.pairing_uri or os.environ.get("CB_MOCK_PAIRING_URI")
    if not pairing and args.pairing_file:
        f = Path(args.pairing_file)
        deadline = time.monotonic() + args.wait_pairing_s
        while not f.exists() and time.monotonic() < deadline:
            time.sleep(1)
        pairing = f.read_text() if f.exists() else None
    transport, token = connect(args.hub, state_dir, pairing)
    lib = sd.SyntheticLibrary(seed=args.seed, photos=args.photos, hidden=args.hidden, modules_anchor=date.today())
    mc = MockConnector(lib, transport, token=token, state_dir=state_dir)
    if args.once:
        print(json.dumps(mc.bootstrap(), sort_keys=True))
        return 0
    mc.run_forever()
    return 0


if __name__ == "__main__":
    sys.exit(main())
