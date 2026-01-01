---
title: "Contract: define `GET /api/v1/uploads?since=` and use it instead of per-upload polling"
labels: ["backend", "android", "enhancement", "difficulty: intermediate", "priority: low"]
milestone: "0.5"
area: Hub
difficulty: intermediate
---

## Context

The app polls each upload individually until `asset_confirmed`, because the response shape of `GET /api/v1/uploads`
with `since` is not fixed in the contract.

## Acceptance criteria

- [ ] The response shape (items, states, cursor) is specified in the API reference and covered by hub tests.
- [ ] The app uses one batched poll per run when the hub advertises the feature in `api_features`, and falls back
      otherwise.
- [ ] No upload or file names in responses or logs.

## Pointers

- `hub/cloudbridge_hub/app.py` (`/api/v1/uploads`), `android/core/sync/`, `android/core/network/` (`HubApi`)
