---
title: "Android: incremental MediaStore discovery with a date_added watermark"
labels: ["android", "enhancement", "difficulty: intermediate", "priority: medium"]
milestone: "0.5"
area: Android
difficulty: intermediate
---

## Context

Backup discovery re-queries MediaStore from the configured cutoff on every run. It is correct, but O(library) when
"Everything already on this phone" is chosen (the recommended default).

## Acceptance criteria

- [ ] A persisted watermark (`date_added` plus `GENERATION_ADDED` where available) limits routine queries to new items.
- [ ] A periodic full rescan still runs (for example daily) to catch edge cases; changing sources or scope resets it.
- [ ] Dedup and change tracking (`DATE_MODIFIED`, `GENERATION_MODIFIED`) keep working; unit tests cover clock changes
      and restored media.

## Pointers

- `android/core/sync/` (MediaStore discovery, queue), `android/core/data/` (settings)
