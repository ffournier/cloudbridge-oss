---
title: "Reproducible Android release builds"
labels: ["android", "security", "help wanted", "difficulty: advanced", "priority: medium"]
milestone: "0.5"
area: Android
difficulty: advanced
---

## Context

Users and distributors (for example F-Droid) should be able to rebuild the APK from a tag and get the same bytes apart
from the signature.

## Acceptance criteria

- [ ] Two clean builds of the same commit on different machines produce identical unsigned APKs (`diffoscope` clean).
- [ ] Sources of non-determinism fixed (timestamps, file ordering, R8 mapping, baseline profiles, `versionCode` input).
- [ ] A CI job builds twice and compares; documented in `docs/release-process.md`.

## Pointers

- `android/app/build.gradle.kts`, `android/gradle/libs.versions.toml`, `android/gradle/wrapper/`
