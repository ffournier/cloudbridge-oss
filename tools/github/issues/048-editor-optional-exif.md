---
title: "Editor: optionally keep non-location EXIF in saved copies"
labels: ["android", "privacy", "enhancement", "difficulty: intermediate", "priority: low"]
milestone: "0.5"
area: Editing
difficulty: intermediate
---

## Context

"Save as copy" writes a new JPEG without any EXIF (by design: no location, no identifiers). Some users want capture
date and camera details kept so the copy sorts correctly in their gallery.

## Acceptance criteria

- [ ] An opt-in setting copies a strict allow-list of tags (capture date/time and offset, make, model, lens, exposure,
      orientation reset to normal). GPS and maker notes are never copied.
- [ ] Default stays "no EXIF".
- [ ] Tests with synthetic EXIF prove only allow-listed tags survive.

## Pointers

- `android/feature/editor/` (`Images.kt`, `GallerySaver`), `android/core/edit/`
