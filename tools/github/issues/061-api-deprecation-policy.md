---
title: "API: stability guarantees and deprecation policy for /api/v1"
labels: ["documentation", "backend", "difficulty: intermediate", "priority: high"]
milestone: "1.0"
area: Hub
difficulty: intermediate
---

## Context

Changes inside `/api/v1` are additive and clients use `api_features` from `GET /api/v1/status`. Before 1.0 this needs
to be written down as a policy third-party clients and modules can rely on.

## Acceptance criteria

- [ ] `docs/api-policy.md`: what is stable, how features are advertised, deprecation notice period, how a `/api/v2`
      would coexist, and which routes are experimental.
- [ ] A test that lists every route and fails when one disappears without a deprecation entry.

## Pointers

- `hub/cloudbridge_hub/app.py`, `docs/api.md`, `docs/sdk/`
