---
title: "Android: restore grid scroll depth after process death"
labels: ["android", "foldable", "enhancement", "difficulty: intermediate", "priority: low"]
milestone: "0.5"
area: Android
difficulty: intermediate
---

## Context

Grid depth is kept across fold/unfold, but after process death the viewer restores only the selected asset if it is
not in the first loaded page, and the grid returns to the top.

## Acceptance criteria

- [ ] After process death the grid reopens near the previous position (anchor by `created_at` cursor, not by index).
- [ ] Works with filters and albums; respects visibility expiry (no flash of content when `423`).
- [ ] Test with the paging harness; no asset ids written to saved state beyond what is already allowed.

## Pointers

- `android/feature/photos/`, `android/core/data/` (paging, remote keys), `hub` timeline cursors (`start_at`, `after`)
