---
title: "Prepare F-Droid metadata and check inclusion criteria"
labels: ["android", "help wanted", "enhancement", "difficulty: intermediate", "priority: medium"]
milestone: "0.5"
area: Android
difficulty: intermediate
---

## Context

F-Droid fits the project's audience. Before submitting, the app needs metadata and a check that every dependency is
free software and no proprietary services are included.

## Acceptance criteria

- [ ] Fastlane-style metadata under `android/fastlane/metadata/android/en-US/` (title, short and full description,
      changelogs per `versionCode`), honest and without marketing claims.
- [ ] Dependency review: every library free software; no Google Play Services; anti-features (if any) identified.
- [ ] Notes on the build recipe (Gradle tasks, no signing in the recipe).
- [ ] Submission itself is a separate maintainer step.

## Pointers

- `android/gradle/libs.versions.toml`, `THIRD_PARTY_NOTICES.md`, reproducible builds issue
