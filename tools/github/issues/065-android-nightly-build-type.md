---
title: "Android: `nightly` build type with its own application id"
labels: ["android", "ci", "enhancement", "difficulty: intermediate", "priority: low"]
milestone: "0.5"
area: Android
difficulty: intermediate
---

## Context

`docs/release-channels.md` plans `app.cloudbridge.android.nightly` so nightly builds install next to stable, beta and
debug. Today the nightly workflow uploads the `debug` and unsigned `release` APKs.

## Acceptance criteria

- [ ] A `nightly` build type (`applicationIdSuffix = ".nightly"`, `versionNameSuffix` with date and short SHA from Gradle
      properties set by CI), distinct launcher label and icon tint.
- [ ] Hidden album policy for nightly decided and documented (default: excluded, like debug).
- [ ] `.github/workflows/nightly.yml` builds it instead of debug/release; never signed with the project key.
- [ ] Unit tests and lint run for the new build type.

## Pointers

- `android/app/build.gradle.kts` (build types `debug`, `release`, `beta`), `.github/workflows/nightly.yml`
