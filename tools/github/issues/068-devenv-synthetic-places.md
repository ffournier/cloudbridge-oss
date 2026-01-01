---
title: "Dev env: synthetic geographic metadata and place names"
labels: ["backend", "enhancement", "good first issue", "help wanted", "difficulty: beginner", "priority: low"]
milestone: "0.5"
area: Dev environment
difficulty: beginner
---

## Context

Place names in the info panel and place search need the GeoNames data files, which the dev stack does not mount.
Contributors working on search or the info panel therefore see no places.

## Acceptance criteria

- [ ] The generator assigns deterministic synthetic coordinates to a share of photos (a few well-known public
      locations is fine; never real personal data).
- [ ] The dev stack can optionally use a tiny bundled place-name fixture (a handful of cities, licence-compatible,
      with attribution) instead of the full GeoNames download.
- [ ] Place search and the info panel show names against the dev hub; location stripping on share still works.
- [ ] `deploy/dev/README.md` documents the option.

## Pointers

- `tools/devenv/synthetic_dataset.py`, `deploy/dev/compose.yaml`, `docs/install/hub-docker.md` (GeoNames section)
