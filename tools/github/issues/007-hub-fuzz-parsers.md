---
title: "Hub: property-based fuzzing of request parsers with Hypothesis"
labels: ["backend", "security", "help wanted", "difficulty: advanced", "priority: high"]
milestone: "0.4.x Public Beta hardening"
area: Hub
difficulty: advanced
---

## Context

The hub validates untrusted input from both clients: the pairing body, index batches, visibility sweeps and deltas,
upload chunk headers, module sync chunks and Hidden album range headers. These are unit-tested but not fuzzed.

## Acceptance criteria

- [ ] `hypothesis` added to `hub/requirements-dev.txt` with exact version and hashes (both architectures).
- [ ] Property tests for at least: `POST /api/v1/pair`, `POST /api/v1/connector/index`, `…/visibility/sweep`,
      `…/visibility/delta`, `PUT /api/v1/uploads/{id}/chunk` headers, `parse_private_range`, Apple module `/sync` chunks.
- [ ] Properties: never a 5xx, never an id echoed in an error message, never a row written on rejected input.
- [ ] Runs in CI within a bounded time (profile with a fixed example count).

## Pointers

- `hub/cloudbridge_hub/app.py`, `hub/cloudbridge_hub/modules/apple.py`, `hub/tests/conftest.py`
- Security-sensitive: needs a security review (CONTRIBUTING.md).
