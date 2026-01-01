---
title: "Foldables and tablets: polish for tablets, desktop windowing and external displays"
labels: ["foldable", "android", "help wanted", "difficulty: intermediate", "priority: medium"]
milestone: "0.5"
area: Android
difficulty: intermediate
---

## Context

Layouts are driven by `:core:adaptive` (size classes, posture, hinge) and were designed mainly around a book-style
foldable. Tablets, freeform/desktop windows and external displays have had little testing.

## Acceptance criteria

- [ ] Test on at least one tablet and in a resizable freeform window; record results in the device matrix.
- [ ] Fix layout issues found (pane widths, grid density, keyboard and mouse navigation, hover states).
- [ ] Keyboard shortcuts for the viewer (arrows, Esc) and grid selection.

## Pointers

- `android/core/adaptive/`, `android/feature/photos/`, `android/app/` (navigation scaffold)
