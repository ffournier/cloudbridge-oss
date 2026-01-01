---
title: "Contacts: opt-in contact photos (design and privacy review first)"
labels: ["privacy", "macos", "backend", "android", "enhancement", "difficulty: advanced", "status: needs design", "priority: low"]
milestone: "0.6"
area: Modules
difficulty: advanced
---

## Context

The Contacts module syncs contacts and groups without photos. Contact photos are personal images of third parties; the
module design says such data must be opt-in.

## Acceptance criteria

- [ ] A design note: separate Mac opt-in, size limits, storage on the hub (table `contacts_*` or task content), purge on
      opt-out and on module disable, no use by any search or AI feature.
- [ ] Reviewed by a maintainer and a security reviewer before implementation.
- [ ] Implementation with tests on all three layers using synthetic contacts.

## Pointers

- `hub/cloudbridge_hub/modules/contacts.py`, `bridge/Sources/BridgeCore/AppleModules/ContactsProvider.swift`,
  `android/feature/contacts/`
