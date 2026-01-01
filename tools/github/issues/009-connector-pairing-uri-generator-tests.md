---
title: "Connector: generator-based tests for PairingURI parsing and trust evaluation"
labels: ["macos", "security", "difficulty: intermediate", "priority: medium"]
milestone: "0.4.x Public Beta hardening"
area: Mac connector
difficulty: intermediate
---

## Context

`PairingURI.parse` and the pinned trust evaluation in `HubClient` decide which hub the connector trusts. They have
example tests (`TrustEvaluationTests.swift`) but no randomised coverage.

## Acceptance criteria

- [ ] XCTest cases that generate random and mutated pairing URIs with a seeded generator (no new dependency).
- [ ] Properties: malformed input is rejected without crashing; the CA fingerprint must be exactly 64 hex characters;
      a parsed URI round-trips.
- [ ] Mismatched CA fingerprints are always refused before the pairing code is sent.

## Pointers

- `bridge/Sources/BridgeCore/PairingURI.swift`, `HubClient.swift`
- `bridge/Tests/BridgeCoreTests/TrustEvaluationTests.swift`
