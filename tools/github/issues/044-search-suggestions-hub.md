---
title: "Search: camera and place suggestions served by the hub"
labels: ["backend", "android", "enhancement", "difficulty: intermediate", "priority: low"]
milestone: "0.5"
area: Photos
difficulty: intermediate
---

## Context

Search suggestions for cameras and places come only from details the phone has already seen, so a fresh install
suggests almost nothing.

## Acceptance criteria

- [ ] A visual, device-role route returns the top N camera models and place names present in the index (counts
      optional), filtered with `not_tombstoned`.
- [ ] The phone merges them with local suggestions; nothing is persisted that the purge logic does not cover.
- [ ] Query and results never logged; tests include a hidden asset whose camera must not appear if it was the only one.

## Pointers

- `hub/cloudbridge_hub/modules/library.py`, search in `hub/cloudbridge_hub/app.py`, `android/feature/search/`,
  `android/core/data/` (`PhotoSearch`)
