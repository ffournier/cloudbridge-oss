---
title: "Accessibility: audit and fix the photo grid with TalkBack, Switch Access and large fonts"
labels: ["accessibility", "android", "help wanted", "difficulty: intermediate", "priority: high"]
milestone: "0.5"
area: Accessibility
difficulty: intermediate
---

## Context

The grid is the main screen. It uses Paging 3, pinch-to-change columns, multi-select and month headers, and a
timeline scrubber. None of this has had a structured accessibility audit.

## Acceptance criteria

- [ ] Each cell has a meaningful content description (media type, date; never file names or places unless the user
      enabled them), and selection state is announced.
- [ ] Column changes and multi-select are reachable without pinch or long-press gestures (accessibility actions).
- [ ] Month headers are headings; the scrubber and year/month picker are operable with TalkBack.
- [ ] Layout works at 200 % font scale on cover and inner screens.
- [ ] Findings and fixes listed in the pull request; Compose UI tests for semantics where practical.

## Pointers

- `android/feature/photos/`, `android/core/designsystem/`, `android/core/adaptive/`
