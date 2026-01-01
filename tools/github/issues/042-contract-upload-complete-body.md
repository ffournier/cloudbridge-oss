---
title: "Contract: pin the response body of `POST /api/v1/uploads/{id}/complete`"
labels: ["backend", "android", "difficulty: intermediate", "priority: low"]
milestone: "0.5"
area: Hub
difficulty: intermediate
---

## Context

The completion response body is not pinned by the contract; the app falls back to `GET /api/v1/uploads/{id}` when it
cannot parse it. Pinning it removes a round trip and an ambiguity.

## Acceptance criteria

- [ ] The body is documented in the API reference and asserted by a hub test.
- [ ] The Android client parses it directly; the fallback stays for older hubs.
- [ ] Unit tests for both paths.

## Pointers

- `hub/cloudbridge_hub/app.py`, `hub/tests/test_uploads.py`, `android/core/sync/`
