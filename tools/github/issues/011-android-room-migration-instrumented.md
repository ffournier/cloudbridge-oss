---
title: "Android: run the Room MigrationTestHelper test on an emulator in CI"
labels: ["android", "ci", "help wanted", "difficulty: advanced", "priority: medium"]
milestone: "0.4.x Public Beta hardening"
area: Android
difficulty: advanced
---

## Context

The Room v1 → v2 migration is tested on the JVM with sqlite-jdbc. An instrumented `MigrationTestHelper` test exists as
an opt-in but is not run anywhere, so the migration has not been verified on Android's SQLite.

## Acceptance criteria

- [ ] A CI job boots an emulator (pinned system image, API 29 and one recent API level) and runs the instrumented
      migration test.
- [ ] Uses the exported schemas in `android/core/data/schemas/`.
- [ ] Job time stays reasonable (cache the system image); documented in `DEVELOPMENT.md`.

## Pointers

- `android/core/data/schemas/`, `core/data/…/db/Migrations.kt`
- Any emulator-runner action must be pinned by SHA.
