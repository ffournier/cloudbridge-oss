# SPDX-FileCopyrightText: 2026 CloudBridge contributors
# SPDX-License-Identifier: AGPL-3.0-only

"""Index load test: >= 110,000 synthetic assets through POST /api/v1/connector/index (batches of 1000), then
p50/p95 latency of GET /api/v1/assets pages and the by-month summary.

Runs in-process (FastAPI TestClient, no TLS) against a throwaway temp data dir. Never point it at /data.

    python loadtest/loadtest.py [--assets 110000]
"""

from __future__ import annotations

import argparse
import hashlib
import os
import random
import statistics
import sys
import tempfile
import time
from datetime import datetime, timedelta, timezone
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from fastapi.testclient import TestClient  # noqa: E402

from cloudbridge_hub.app import create_app  # noqa: E402
from cloudbridge_hub.config import Settings  # noqa: E402
from cloudbridge_hub.db import now_ts  # noqa: E402
from cloudbridge_hub.security import hash_secret  # noqa: E402


def pct(xs: list[float], p: float) -> float:
    xs = sorted(xs)
    k = max(0, min(len(xs) - 1, int(round(p / 100 * (len(xs) - 1)))))
    return xs[k]


def fmt(name: str, xs: list[float]) -> str:
    ms = [x * 1000 for x in xs]
    return (f"| {name} | {len(ms)} | {pct(ms, 50):.2f} | {pct(ms, 95):.2f} | {max(ms):.2f} |")


def synth(i: int, rnd: random.Random, base: datetime) -> dict:
    ts = base - timedelta(seconds=rnd.randint(0, 10 * 365 * 86400))
    st = []
    if i % 13 == 0:
        st.append("screenshot")
    if i % 4 == 0:
        st.append("live")
    if i % 17 == 0:
        st.append("selfie")
    return {
        "id": hashlib.sha256(f"load-{i}".encode()).hexdigest()[:26].upper(),
        "created_at": ts.strftime("%Y-%m-%dT%H:%M:%SZ"), "media_type": "video" if i % 12 == 0 else "image",
        "subtypes": st, "width": 4032, "height": 3024, "duration_s": 9.0 if i % 12 == 0 else None,
        "favorite": i % 25 == 0, "filename": None, "uti": None, "file_size": None, "exif": None,
        "location": {"lat": rnd.uniform(-60, 60), "lon": rnd.uniform(-180, 180)} if i % 2 == 0 else None,
    }


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--assets", type=int, default=110_000)
    ap.add_argument("--batch", type=int, default=1000)
    ap.add_argument("--page", type=int, default=200)
    args = ap.parse_args()

    tmp = Path(tempfile.mkdtemp(prefix="cb-load-"))
    s = Settings()
    s.data_dir = tmp / "data"
    s.min_free_disk_bytes = 0
    s.rate_general_per_min = 10_000_000
    app = create_app(s)
    db = app.state.db
    c = TestClient(app)

    def pair(role: str) -> dict:
        code = "TAAD" + ("DEV0" if role == "device" else "C0NN") + "00"  # Crockford alphabet only
        db.run("INSERT INTO pair_codes(code_hash,role,name,expires_at) VALUES(?,?,?,?)",
               (hash_secret(code), role, "load", now_ts() + 60))
        r = c.post("/api/v1/pair", json={"code": code, "platform": "android"})
        return {"Authorization": f"Bearer {r.json()['token']}"}

    dev, conn = pair("device"), pair("connector")
    rnd = random.Random(42)
    base = datetime(2026, 11, 25, tzinfo=timezone.utc)

    # ---- index -------------------------------------------------------------------------------------------
    idx_lat = []
    t_all = time.perf_counter()
    ids = []
    for start in range(0, args.assets, args.batch):
        batch = [synth(i, rnd, base) for i in range(start, min(args.assets, start + args.batch))]
        ids += [a["id"] for a in batch]
        t0 = time.perf_counter()
        r = c.post("/api/v1/connector/index", headers=conn, json={"assets": batch, "cursor_token": str(start)})
        idx_lat.append(time.perf_counter() - t0)
        assert r.status_code == 200, r.text
    t_index = time.perf_counter() - t_all
    # Album shape like the real library: one user album, smart albums with >10k members (sent as ~20k ids in one
    # request) and a shared album.
    t0 = time.perf_counter()
    r = c.post("/api/v1/connector/index", headers=conn, json={
        "albums": [{"id": "LOADALBUM", "title": "Load", "kind": "album"},
                   {"id": "SMARTBIG", "title": "Recents-like", "kind": "smart"},
                   {"id": "SMARTMID", "title": "Favorites-like", "kind": "smart"},
                   {"id": "SHARED1", "title": "Shared", "kind": "shared"}],
        "album_members": {"LOADALBUM": rnd.sample(ids, 5000), "SMARTBIG": rnd.sample(ids, 20000),
                          "SMARTMID": rnd.sample(ids, 12000), "SHARED1": rnd.sample(ids, 800)}})
    album_post = time.perf_counter() - t0
    assert r.status_code == 200, r.text
    albums_lat = []
    for _ in range(100):
        t0 = time.perf_counter()
        c.get("/api/v1/albums", headers=dev)
        albums_lat.append(time.perf_counter() - t0)
    total = c.get("/api/v1/connector/index/state", headers=conn).json()["assets"]

    # ---- by-month ----------------------------------------------------------------------------------------
    t0 = time.perf_counter()
    months = c.get("/api/v1/assets/summary/by-month", headers=dev).json()["months"]
    by_month_cold = time.perf_counter() - t0
    by_month_warm = []
    for _ in range(200):
        t0 = time.perf_counter()
        c.get("/api/v1/assets/summary/by-month", headers=dev)
        by_month_warm.append(time.perf_counter() - t0)
    # uncached aggregate cost: invalidate before each call
    by_month_uncached = []
    for i in range(20):
        c.post("/api/v1/connector/index", headers=conn, json={"assets": [], "cursor_token": f"x{i}"})
        t0 = time.perf_counter()
        c.get("/api/v1/assets/summary/by-month", headers=dev)
        by_month_uncached.append(time.perf_counter() - t0)

    # ---- pages -------------------------------------------------------------------------------------------
    first = []
    for _ in range(300):
        t0 = time.perf_counter()
        r = c.get(f"/api/v1/assets?limit={args.page}", headers=dev)
        first.append(time.perf_counter() - t0)
    assert len(r.json()["items"]) == args.page

    def walk(params: str) -> tuple[list[float], int]:
        lat, seen, cursor = [], 0, None
        while True:
            q = f"/api/v1/assets?limit={args.page}{params}" + (f"&cursor={cursor}" if cursor else "")
            t0 = time.perf_counter()
            body = c.get(q, headers=dev).json()
            lat.append(time.perf_counter() - t0)
            seen += len(body["items"])
            cursor = body["next_cursor"]
            if not cursor:
                return lat, seen

    deep, seen = walk("")
    assert seen == total, (seen, total)
    fav, fav_seen = walk("&filter=favorites")
    vids, vid_seen = walk("&filter=videos")
    alb, alb_seen = walk("&album_id=LOADALBUM")
    smart, smart_seen = walk("&album_id=SMARTBIG")
    y = months[len(months) // 2]
    ym, ym_seen = walk(f"&year={y['year']}&month={y['month']}")
    deep_tail = deep[len(deep) // 2:]

    db_size = sum(p.stat().st_size for p in s.data_dir.glob("hub.db*"))
    print(f"assets indexed: {total} in {len(idx_lat)} batches of {args.batch}; total index time {t_index:.1f} s")
    print(f"database size (hub.db + wal + shm): {db_size / 1e6:.1f} MB; months: {len(months)}")
    print()
    print("| Operation | Samples | p50 ms | p95 ms | max ms |")
    print("|---|---|---|---|---|")
    print(fmt(f"POST /connector/index (batch {args.batch})", idx_lat))
    print(fmt(f"GET /assets first page (limit {args.page})", first))
    print(fmt(f"GET /assets every page via cursor, full walk ({len(deep)} pages)", deep))
    print(fmt("GET /assets deepest half of the walk", deep_tail))
    print(fmt(f"GET /assets filter=favorites walk ({fav_seen} items)", fav))
    print(fmt(f"GET /assets filter=videos walk ({vid_seen} items)", vids))
    print(fmt(f"GET /assets album_id walk, user album ({alb_seen} items)", alb))
    print(fmt(f"GET /assets album_id walk, smart album ({smart_seen} items)", smart))
    print(fmt("GET /albums (4 albums, 37.8k memberships)", albums_lat))
    print(f"| POST /connector/index albums + 37.8k member ids (one request) | 1 | {album_post * 1000:.2f} | - | - |")
    print(fmt(f"GET /assets year+month walk ({ym_seen} items)", ym))
    print(fmt("GET /assets/summary/by-month (cached)", by_month_warm))
    print(fmt("GET /assets/summary/by-month (uncached aggregate)", by_month_uncached))
    print(f"| GET /assets/summary/by-month first call after bulk index | 1 | {by_month_cold * 1000:.2f} | - | - |")
    c.close()
    db.close()
    import shutil
    shutil.rmtree(tmp, ignore_errors=True)
    return 0


if __name__ == "__main__":
    sys.exit(main())
