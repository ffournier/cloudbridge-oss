---
title: "Research: what a Notes module could do within the project rules"
labels: ["module-proposal", "macos", "difficulty: advanced", "status: needs design", "priority: low"]
milestone: "0.6"
area: Modules
difficulty: advanced
---

## Context

Apple provides no documented framework for Notes data. The only public surface is the Notes app's scripting
dictionary (Apple Events, needing an Automation permission), and locked notes are not readable. The project rules
forbid private APIs, direct database access and Apple credentials.

## Acceptance criteria

- [ ] A written report: what the scripting interface exposes, performance on large note sets (synthetic), attachment
      handling, change detection, permission prompts, and stability across macOS versions.
- [ ] A clear recommendation: feasible read-only module, or not feasible.
- [ ] No implementation in this issue; tests and experiments only with synthetic notes in a separate user account.

## Pointers

- `docs/modules.md` (status table), `docs/testing.md`
