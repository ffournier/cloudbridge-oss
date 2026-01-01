---
title: "Android: replace the source-location placeholder in the licences screen"
labels: ["android", "documentation", "good first issue", "difficulty: beginner", "priority: high"]
milestone: "0.4.x Public Beta hardening"
area: Android
difficulty: beginner
---

## Context

The licences screen already lists CloudBridge (AGPL-3.0-only) and the GeoNames CC BY 4.0 attribution, but
`SOURCE_LOCATION` still says "Source code: location to be announced with the public release". AGPL section 13 asks
that users of a network service can obtain the corresponding source, and users of the app should find it easily.

## Acceptance criteria

- [ ] `SOURCE_LOCATION` points at the public repository URL (and the release tag of the build, if available from
      `BuildConfig`).
- [ ] The URL is tappable and opens in the browser.
- [ ] `LicencesTest` updated to assert the URL is present and not a placeholder.

## Pointers

- `android/feature/settings/src/main/kotlin/app/cloudbridge/android/feature/settings/SettingsScreen.kt` (`SOURCE_LOCATION`)
- `android/feature/settings/src/test/kotlin/app/cloudbridge/android/feature/settings/LicencesTest.kt`
