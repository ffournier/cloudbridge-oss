---
title: "Synthetic screenshot generator for docs and store listings"
labels: ["android", "documentation", "help wanted", "enhancement", "difficulty: intermediate", "priority: medium"]
milestone: "0.5"
area: Android
difficulty: intermediate
---

## Context

The README and future store listings need screenshots, and the project rule is that they come only from synthetic
data. Generating them from code makes this repeatable and safe.

## Acceptance criteria

- [ ] A Gradle task renders key screens (grid, viewer, three-pane inner screen, tabletop, backup, module screens) with
      fake repositories and generated images, at cover-screen and inner-screen sizes, light and dark.
- [ ] Output written to `docs/screenshots/` with stripped metadata; the README placeholders replaced.
- [ ] Any screenshot-testing library is pinned and licence-compatible (AGPL-3.0-only).
- [ ] No network access during generation.

## Pointers

- `docs/screenshots/README.md`, `docs/testing.md`, `android/core/adaptive/` (window sizes)
