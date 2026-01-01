---
title: "Hub: `doctor` reports whether offline place names are configured and readable"
labels: ["backend", "self-hosting", "enhancement", "difficulty: beginner", "priority: low"]
milestone: "0.4.x Public Beta hardening"
area: Hub
difficulty: beginner
---

## Context

Place names and place search need the GeoNames files mounted read-only and `CB_PLACES_DIR` set. When they are missing,
search silently finds no places, which is confusing.

## Acceptance criteria

- [ ] `doctor` adds an INFO line when `CB_PLACES_DIR` is unset (feature off) and a WARN when it is set but the
      expected files are missing or unreadable.
- [ ] No file contents are read beyond what is needed to check presence; no network access.
- [ ] Test in `hub/tests/test_selfhost.py` using the fixture in `hub/tests/fixtures/geonames/`.

## Pointers

- `hub/cloudbridge_hub/doctor.py`, `hub/cloudbridge_hub/places.py`
