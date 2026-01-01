---
title: "Android: generic module destination registry (not only Apple modules)"
labels: ["android", "enhancement", "difficulty: intermediate", "priority: medium"]
milestone: "0.6"
area: Modules
difficulty: intermediate
---

## Context

Adding a module screen today means editing the `Destination` enum (`Shortcuts.kt`) and the Apple-specific
`AppleModuleDestinations.kt` (route, icon, hard-coded label). New non-Apple modules (Drive, AI) would copy the pattern.

## Acceptance criteria

- [ ] A small `ModuleEntry` contract in `:core:modulekit` (id, label resource, icon, composable entry point,
      shows in navigation bar or dashboard only, needs pinned shortcut support).
- [ ] Calendar, Contacts and Reminders migrated to it without behaviour change; deep-link keys unchanged.
- [ ] Unknown modules reported by the hub still appear only in the "this version cannot open them yet" line.
- [ ] `docs/modules.md` and `docs/sdk/` updated.

## Pointers

- `android/app/src/main/kotlin/app/cloudbridge/android/AppleModuleDestinations.kt`, `Shortcuts.kt`,
  `android/core/modulekit/`
