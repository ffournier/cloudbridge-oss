---
title: "Dev env: simulate hide and unhide transitions"
labels: ["backend", "privacy", "enhancement", "help wanted", "difficulty: intermediate", "priority: medium"]
milestone: "0.5"
area: Dev environment
difficulty: intermediate
---

## Context

The mock connector only performs full visibility sweeps. Real connectors also report incremental changes when a
photo is hidden or unhidden on any Apple device, which triggers purging on the hub and the phone. That path is
privacy-critical and should be testable without a Mac.

## Acceptance criteria

- [ ] A mock connector command (for example `make dev-hide ID=…` / `dev-unhide`, or a timed scenario) sends the same
      change notifications as the real connector.
- [ ] Tests assert that a newly hidden synthetic asset disappears from listings, albums, search and caches, returns
      404, and that unhiding makes it visible again only after the next confirmed sweep, matching the threat model.
- [ ] The Android app purges the cached copy when connected to the dev hub (manual check documented in
      `deploy/dev/README.md`).
- [ ] No change to the hub's visibility logic is required; if one seems to be, open a separate security issue first.

## Pointers

- `tools/devenv/mock_connector.py`, `docs/threat-model.md`, `hub/tests/test_devenv_mock_connector.py`
