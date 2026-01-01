---
title: "Dev env: Live Photos and edited versions through the mock connector"
labels: ["backend", "enhancement", "help wanted", "difficulty: advanced", "priority: medium"]
milestone: "0.5"
area: Dev environment
difficulty: advanced
---

## Context

The mock connector does not report the `library` module, so requests for Live Photo video components and edited
versions return `503 connector_unsupported` on the dev hub. Contributors cannot test the Live Photo viewer or the
"original vs edited" paths without a Mac.

## Acceptance criteria

- [ ] The synthetic library marks some photos as Live Photos (paired with a short synthetic video component; depends
      on the synthetic videos issue or uses a minimal placeholder clip) and some as edited.
- [ ] The mock connector advertises and answers the same `library` jobs as the real connector, following the
      existing wire contract in `docs/api.md` without changing the hub.
- [ ] The Android viewer plays the Live Photo motion and can switch between edited and original against the dev hub.
- [ ] Tests cover both job types end to end.

## Pointers

- `tools/devenv/mock_connector.py`, `bridge/Sources/BridgeCore/` (reference behaviour of the real connector),
  `docs/modules.md`
