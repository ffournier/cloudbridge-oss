---
title: "Connector: menu bar status item (paired, online, last sync, path)"
labels: ["macos", "help wanted", "enhancement", "difficulty: intermediate", "priority: low"]
milestone: "0.5"
area: Mac connector
difficulty: intermediate
---

## Context

The connector runs as a background app driven by a command-line interface (`cloudbridge-connector status`, `module
list`, …). Users have no visible sign that it is running or connected.

## Acceptance criteria

- [ ] An optional menu bar item (off by default, enabled with a CLI switch) shows: paired or not, hub reachable,
      direct or VPN path, last index time, enabled modules.
- [ ] Read-only: no settings that weaken security can be changed from the menu (scope `all`, write-back).
- [ ] Shows no photo content, file names or identifiers; works with named instances.
- [ ] Unit tests for the state model; documented in `docs/install/macos-connector.md`.

## Pointers

- `bridge/Sources/CloudBridgeConnector/main.swift`, `bridge/Sources/BridgeCore/Connector.swift`, `NetworkPath.swift`
