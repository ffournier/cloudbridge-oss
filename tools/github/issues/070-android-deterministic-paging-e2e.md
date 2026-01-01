---
title: "Make the Android end-to-end paging tests deterministic under CPU load"
labels: ["android", "ci", "help wanted", "bug", "difficulty: advanced", "priority: high"]
milestone: "0.4.x Public Beta hardening"
area: Android
difficulty: advanced
---

## Context

`AssetPagingEndToEndTest` drives the real Room runtime, the production Pager configuration and the remote mediator
through `GridHarness`, which emulates the grid. The harness decides that the end of a list has been reached when the
load states report the end and the presented list stays the same over a few short pauses. On a heavily loaded machine
the hand-over between Paging generations can take longer than those pauses, so a test can stop early (for example
`filterSwitch_listsAreIndependent_andTheFirstResumesFromItsCursor` seeing 1,200 of 1,234 items) or see a different
number of hub requests. This happens on 0.4.0 and 0.4.1 alike; under normal load the class passes.

A first attempt that also compared the presented size with Room's row count made other tests in the class time out
under load, so the fix needs care.

## Acceptance criteria

- [ ] The end-of-list and anchor checks in `GridHarness` no longer depend on wall-clock pauses (for example by
      waiting on Paging generation or invalidation events, or a virtual clock), without weakening any assertion.
- [ ] The whole class passes 20 consecutive runs while the machine is under artificial CPU load (document the command).
- [ ] No production code change unless a real defect is found; if one is, open a separate bug with the evidence.

## Pointers

- `android/core/data/src/test/kotlin/app/cloudbridge/android/core/data/photos/PagingHarness.kt`
- `android/core/data/src/test/kotlin/app/cloudbridge/android/core/data/photos/AssetPagingEndToEndTest.kt`
- `android/core/data/src/main/kotlin/app/cloudbridge/android/core/data/photos/AssetPaging.kt`
