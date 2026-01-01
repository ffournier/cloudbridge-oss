---
title: "Docs: hub on arm64 single-board computers (sizing, storage, limits)"
labels: ["documentation", "self-hosting", "good first issue", "difficulty: beginner", "priority: low"]
milestone: "0.5"
area: Self-hosting
difficulty: beginner
---

## Context

arm64 is the verified hub platform, so small arm64 boards are a natural fit, but default cache limits assume a large
disk and 2 GiB of container memory.

## Acceptance criteria

- [ ] A section with recommended limits for small disks (`CB_*_LIMIT_BYTES`, `CB_MIN_FREE_DISK_BYTES`) and memory.
- [ ] Advice on external SSDs versus SD cards, and on encrypting the data directory.
- [ ] Measured indexing time for a synthetic library of known size (for example with the load test).

## Pointers

- `deploy/cloudbridge.env.example`, `hub/loadtest/loadtest.py`
