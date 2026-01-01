# SPDX-FileCopyrightText: 2026 CloudBridge contributors
# SPDX-License-Identifier: AGPL-3.0-only

"""Offline place names (docs/api-reference.md section 3a): reverse geocoding and place-name lookup without any network.

The data is a GeoNames extract that the hub operator installs; it is not bundled with CloudBridge (CC BY 4.0,
https://www.geonames.org; attribution in NOTICE, setup in docs/install/hub-docker.md). The hub never calls a
geocoding service, and coordinates never leave it.

Files, in the directory `CB_PLACES_DIR` (default: `cloudbridge_hub/data/geonames` inside the package):
- one GeoNames cities table, tab-separated, 19 columns (`cities15000.txt` is preferred; `cities5000.txt`,
  `cities1000.txt` and `cities500.txt` are also accepted, first found wins). Only feature class `P` rows are used;
- optional `admin1CodesASCII.txt` (`CC.code<TAB>name<TAB>asciiname<TAB>geonameid`) for region names;
- optional `countryInfo.txt` (`#` comments; ISO code in column 0, country name in column 4).

Without the cities table the gazetteer is absent: `place` is null and place terms match nothing. Nothing here logs a
coordinate, a name or a search term.
"""

from __future__ import annotations

import math
import os
import threading
from dataclasses import dataclass
from pathlib import Path

CITY_FILES = ("cities15000.txt", "cities5000.txt", "cities1000.txt", "cities500.txt")
DEFAULT_DIR = Path(__file__).resolve().parent / "data" / "geonames"
EARTH_KM = 6371.0088
KM_PER_DEG_LAT = 111.195
MAX_NEAREST_KM = 50.0
MAX_NAME_MATCHES = 200


@dataclass(frozen=True)
class Place:
    name: str
    lat: float
    lon: float
    country_code: str
    admin1_code: str
    population: int


def haversine_km(lat1: float, lon1: float, lat2: float, lon2: float) -> float:
    p1, p2 = math.radians(lat1), math.radians(lat2)
    dp, dl = p2 - p1, math.radians(lon2 - lon1)
    a = math.sin(dp / 2) ** 2 + math.cos(p1) * math.cos(p2) * math.sin(dl / 2) ** 2
    return 2 * EARTH_KM * math.asin(min(1.0, math.sqrt(a)))


def search_radius_km(population: int) -> float:
    """How far from a place's centre an asset still counts as "in" it for search (docs/api-reference.md section 9)."""
    if population >= 1_000_000:
        return 25.0
    if population >= 100_000:
        return 15.0
    if population >= 10_000:
        return 8.0
    return 5.0


def _norm(name: str) -> str:
    return " ".join(name.casefold().split())


class Gazetteer:
    def __init__(self, places: list[Place], names: dict[str, list[int]], admin1: dict[str, str],
                 countries: dict[str, str]):
        self.places = places
        self.admin1 = admin1
        self.countries = countries
        self._names = names
        self._grid: dict[tuple[int, int], list[int]] = {}
        for i, p in enumerate(places):
            self._grid.setdefault((math.floor(p.lat), math.floor(p.lon)), []).append(i)

    def __len__(self) -> int:
        return len(self.places)

    # ---- loading ---------------------------------------------------------------------------------------------
    @classmethod
    def load(cls, directory: Path) -> "Gazetteer | None":
        cities = next((directory / f for f in CITY_FILES if (directory / f).is_file()), None)
        if cities is None:
            return None
        places: list[Place] = []
        names: dict[str, list[int]] = {}
        with open(cities, encoding="utf-8") as f:
            for line in f:
                cols = line.rstrip("\n").split("\t")
                if len(cols) < 15 or cols[6] != "P":
                    continue
                try:
                    lat, lon = float(cols[4]), float(cols[5])
                    pop = int(cols[14] or 0)
                except ValueError:
                    continue
                if not (-90 <= lat <= 90 and -180 <= lon <= 180) or not cols[1]:
                    continue
                idx = len(places)
                places.append(Place(cols[1], lat, lon, cols[8][:2].upper(), cols[10], pop))
                keys = {_norm(cols[1]), _norm(cols[2])}
                keys.update(_norm(a) for a in cols[3].split(",") if a)
                for k in keys:
                    if k:
                        names.setdefault(k, []).append(idx)
        for idxs in names.values():  # most populous first, so a capped match keeps the important places
            idxs.sort(key=lambda i: -places[i].population)
        admin1: dict[str, str] = {}
        p = directory / "admin1CodesASCII.txt"
        if p.is_file():
            with open(p, encoding="utf-8") as f:
                for line in f:
                    cols = line.rstrip("\n").split("\t")
                    if len(cols) >= 2 and cols[0]:
                        admin1[cols[0]] = cols[1]
        countries: dict[str, str] = {}
        p = directory / "countryInfo.txt"
        if p.is_file():
            with open(p, encoding="utf-8") as f:
                for line in f:
                    if line.startswith("#"):
                        continue
                    cols = line.rstrip("\n").split("\t")
                    if len(cols) >= 5 and len(cols[0]) == 2:
                        countries[cols[0].upper()] = cols[4]
        return cls(places, names, admin1, countries)

    # ---- queries ---------------------------------------------------------------------------------------------
    def nearest(self, lat: float, lon: float, max_km: float = MAX_NEAREST_KM) -> tuple[Place, float] | None:
        """The nearest place within `max_km`, with its distance, or None."""
        if lat is None or lon is None or not (-90 <= lat <= 90 and -180 <= lon <= 180):
            return None
        lat_cells = math.ceil(max_km / KM_PER_DEG_LAT)
        cos = max(math.cos(math.radians(min(89.9, abs(lat) + lat_cells))), 0.01)
        lon_cells = min(180, math.ceil(max_km / (KM_PER_DEG_LAT * cos)))
        cy, cx = math.floor(lat), math.floor(lon)
        best: tuple[Place, float] | None = None
        seen_x: set[int] = set()
        for dx in range(-lon_cells, lon_cells + 1):
            x = (cx + dx + 180) % 360 - 180  # wrap across the antimeridian
            if x in seen_x:
                continue
            seen_x.add(x)
            for dy in range(-lat_cells, lat_cells + 1):
                for i in self._grid.get((cy + dy, x), ()):
                    p = self.places[i]
                    d = haversine_km(lat, lon, p.lat, p.lon)
                    if d <= max_km and (best is None or d < best[1]):
                        best = (p, d)
        return best

    def describe(self, lat: float | None, lon: float | None) -> dict | None:
        """The docs/api-reference.md section 3a `place` object for a coordinate, or None."""
        if lat is None or lon is None:
            return None
        hit = self.nearest(lat, lon)
        if hit is None:
            return None
        p, d = hit
        return {"name": p.name, "admin1": self.admin1.get(f"{p.country_code}.{p.admin1_code}"),
                "country_code": p.country_code or None, "country": self.countries.get(p.country_code),
                "distance_km": round(d, 1)}

    def find(self, name: str) -> list[Place]:
        """Places whose name (any GeoNames name) equals `name`, case-insensitively; most populous first, capped."""
        return [self.places[i] for i in self._names.get(_norm(name), ())[:MAX_NAME_MATCHES]]

    @staticmethod
    def box(p: Place) -> tuple[float, float, float, float]:
        """(lat_min, lat_max, lon_min, lon_max) of the search radius around a place (clamped at the poles and the
        antimeridian, which only makes a box near them slightly smaller)."""
        r = search_radius_km(p.population)
        dlat = r / KM_PER_DEG_LAT
        dlon = r / (KM_PER_DEG_LAT * max(math.cos(math.radians(p.lat)), 0.01))
        return (max(-90.0, p.lat - dlat), min(90.0, p.lat + dlat), max(-180.0, p.lon - dlon), min(180.0, p.lon + dlon))


_cache: dict[str, "Gazetteer | None"] = {}
_lock = threading.Lock()


def places_dir() -> Path:
    v = os.environ.get("CB_PLACES_DIR")
    return Path(v) if v else DEFAULT_DIR


def get_gazetteer(directory: Path | None = None) -> Gazetteer | None:
    """The process-wide gazetteer for `directory` (default `places_dir()`), loaded once. None without a dataset."""
    d = (directory or places_dir()).resolve()
    key = str(d)
    with _lock:
        if key not in _cache:
            _cache[key] = Gazetteer.load(d)
        return _cache[key]
