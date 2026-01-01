---
title: "Accessibility: viewer and editor controls (touch targets, labels, contrast)"
labels: ["accessibility", "android", "difficulty: intermediate", "priority: medium"]
milestone: "0.5"
area: Accessibility
difficulty: intermediate
---

## Context

The viewer (zoom, info panel, Live Photos, video controls, share) and the editor (sliders, crop handles, filters,
histogram) are gesture-heavy and use a dark "stage" theme.

## Acceptance criteria

- [ ] All icon buttons have labels and at least 48 dp touch targets.
- [ ] Sliders expose value and range to accessibility services; crop and straighten have non-gesture alternatives.
- [ ] Text and icons on the stage theme meet WCAG 2.2 AA contrast.
- [ ] Reduced motion respected for viewer transitions.

## Pointers

- `android/feature/photos/` (viewer, `InfoPanel.kt`), `android/feature/editor/`, `android/core/designsystem/`
