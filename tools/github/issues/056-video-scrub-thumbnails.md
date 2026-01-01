---
title: "Viewer: frame thumbnails while scrubbing videos"
labels: ["android", "backend", "macos", "enhancement", "difficulty: advanced", "priority: low"]
milestone: "0.6"
area: Photos
difficulty: advanced
---

## Context

Scrubbing a video shows times only, because the hub has no route for frame thumbnails.

## Acceptance criteria

- [ ] A read-only `library` task action (connector) that renders a small strip of frames with AVFoundation, cached on
      the hub under the module's limits and covered by the purge hooks.
- [ ] A visual device route serving the strip; `404` for tombstoned assets.
- [ ] The viewer shows frames while scrubbing, falling back to times when unavailable.
- [ ] Tests on all three layers with synthetic videos.

## Pointers

- `hub/cloudbridge_hub/modules/library.py`, `bridge/Sources/BridgeCore/Modules/LibraryProvider.swift`,
  `android/feature/photos/` (video controls)
