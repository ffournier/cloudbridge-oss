---
title: "Android: location stripping for more formats when sharing (HEIC and others)"
labels: ["android", "privacy", "enhancement", "difficulty: intermediate", "priority: medium"]
milestone: "0.5"
area: Android
difficulty: intermediate
---

## Context

"Remove location" on share supports JPEG, PNG, QuickTime/MP4 and formats `ImageDecoder` can decode (re-encoded).
Anything else is refused, which blocks sharing some originals (for example HEIC on devices without a decoder, RAW).

## Acceptance criteria

- [ ] Metadata-level stripping for HEIC/HEIF (without re-encoding) where feasible with a pinned, licence-compatible
      parser or own code.
- [ ] Clear UI message when a format cannot be stripped, with "share preview instead" as an option.
- [ ] Tests with synthetic files containing synthetic GPS tags prove that no location remains.

## Pointers

- `android/core/data/…/LocationStripper*`, `android/feature/photos/` (share variants)
