---
title: "Docs: device test matrix for the Android app (phones, foldables, tablets)"
labels: ["documentation", "android", "foldable", "good first issue", "help wanted", "difficulty: beginner", "priority: high"]
milestone: "0.4.x Public Beta hardening"
area: Android
difficulty: beginner
---

## Context

Most features have been exercised by automated tests and on few devices. A shared matrix tells users what is known to
work and shows contributors where testing is missing.

## Acceptance criteria

- [ ] `docs/device-matrix.md` with columns: device model, Android version, vendor skin, app version, and pass/fail for
      pairing (QR), browse, viewer and video, backup in background, editor save, Hidden album, module screens, fold/unfold.
- [ ] Instructions for testing with a synthetic library only.
- [ ] Linked from the README and `docs/install/android.md`.

## Pointers

- `docs/testing.md`, `docs/install/android.md`
