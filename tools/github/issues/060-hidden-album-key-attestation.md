---
title: "Hidden album: verify the biometric-only key with Android key attestation"
labels: ["security", "android", "backend", "help wanted", "difficulty: advanced", "status: needs design", "priority: high"]
milestone: "1.0"
area: Security
difficulty: advanced
---

## Context

The hub accepts the Hidden album public key at pairing but cannot verify that it is a non-exportable Keystore key
requiring a strong biometric per use and invalidated by new enrolments. It trusts the app. Android key attestation
would let the hub check these properties.

## Acceptance criteria

- [ ] Design: the app sends the attestation certificate chain at pairing; the hub validates it offline against pinned
      Google attestation roots and checks `userAuthType`, `authTimeout`, `invalidatedByBiometricEnrollment`,
      non-exportability and security level; behaviour for devices without attestation is stated.
- [ ] No network calls from the hub (revocation list handling documented).
- [ ] Threat model updated; tests with synthetic attestation chains.
- [ ] Security review by two reviewers.

## Pointers

- `android/feature/private/` (`PrivateGalleryKey.kt`), `hub/cloudbridge_hub/private_keys.py`, `docs/threat-model.md`
