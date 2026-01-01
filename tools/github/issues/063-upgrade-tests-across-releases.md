---
title: "Hub: automated upgrade and rollback tests across releases"
labels: ["backend", "ci", "difficulty: advanced", "priority: medium"]
milestone: "1.0"
area: Hub
difficulty: advanced
---

## Context

Schema changes are additive and an older hub can open a newer database, but this is verified per release by hand
with synthetic data.

## Acceptance criteria

- [ ] A CI job builds images of the previous release tag and `HEAD`, creates a synthetic database with the old one,
      upgrades, checks integrity and counts, rolls back, and checks again.
- [ ] Module migrations included; the automatic pre-migration backup verified.
- [ ] Runs on release branches and nightly.

## Pointers

- `hub/cloudbridge_hub/db.py`, `preflight.py`, `modules/__init__.py` (`run_migrations`), `hub/tests/test_selfhost.py`
