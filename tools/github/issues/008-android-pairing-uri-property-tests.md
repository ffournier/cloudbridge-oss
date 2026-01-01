---
title: "Android: generator-based tests for the pairing link parser"
labels: ["android", "security", "help wanted", "difficulty: intermediate", "priority: medium"]
milestone: "0.4.x Public Beta hardening"
area: Android
difficulty: intermediate
---

## Context

`PairingUriParser` in `:core:network` parses `cloudbridge://pair?…` links from QR codes and pasted text, which are
untrusted. Existing tests are example-based.

## Acceptance criteria

- [ ] A JVM test that generates thousands of random and mutated links (bad percent-encoding, duplicate parameters,
      huge values, Unicode hosts, wrong fingerprint lengths) with a fixed seed.
- [ ] Properties: never throws an unexpected exception; accepts only well-formed links; a parsed host is classified by
      `HostClassifier` exactly as the manual-entry path would.
- [ ] No new third-party dependency unless pinned and licence-compatible.

## Pointers

- `android/core/network/src/main/kotlin/app/cloudbridge/android/core/network/PairingUri.kt`, `HostClassifier`
- `android/core/network/src/test/kotlin/app/cloudbridge/android/core/network/PairingUriParserTest.kt`
