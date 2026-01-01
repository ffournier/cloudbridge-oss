---
title: "Android: verify and document background backup behaviour per vendor battery manager"
labels: ["android", "documentation", "help wanted", "difficulty: intermediate", "priority: medium"]
milestone: "0.4.x Public Beta hardening"
area: Android
difficulty: intermediate
---

## Context

Camera backup uses WorkManager with content-URI triggers, a periodic safety net and a `dataSync` foreground service.
Vendor battery managers, Android 12+ foreground-start limits and Android 15's daily `dataSync` budget can delay or cut
runs. This is unit-tested but not verified across vendors.

## Acceptance criteria

- [ ] A repeatable test script: synthetic photos added, phone locked, measure time to "On hub" and "Backed up".
- [ ] Results for at least three vendors / Android versions recorded in the device matrix.
- [ ] The Backup and Settings help text updated if a vendor needs a specific setting.

## Pointers

- `android/core/sync/` (workers, `BackupScheduler`, `BackupContinuation`)
- `android/feature/backup/`, `android/feature/settings/`
