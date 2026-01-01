---
title: "Connector: report the release version (app 0.4.1 release, connector still says 0.3.0)"
labels: ["macos", "bug", "good first issue", "difficulty: beginner", "priority: medium"]
milestone: "0.4.x Public Beta hardening"
area: Mac connector
difficulty: beginner
---

## Context

`Connector.version` in `bridge/Sources/BridgeCore/Connector.swift` is `"0.3.0"` in this release, while the Android app
is 0.4.1 and the hub says `0.4.0`. The value is sent as `app_version` at pairing and shown by `cloudbridge-connector status`.

## Acceptance criteria

- [ ] `Connector.version` matches the repository release version.
- [ ] The app bundle's `CFBundleShortVersionString` (written by `bridge/scripts/build-connector-app.sh`) and the zip name
      from `deploy/macos/package-connector.sh` use the same value.
- [ ] A unit test or CI check fails if the three components disagree (for example a small script comparing
      `hub/pyproject.toml`, `android/app/build.gradle.kts` and `Connector.swift`).
- [ ] `docs/release-process.md` note about the mismatch removed.

## Pointers

- `bridge/Sources/BridgeCore/Connector.swift`, `bridge/scripts/build-connector-app.sh`, `deploy/macos/package-connector.sh`
