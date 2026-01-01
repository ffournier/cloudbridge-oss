---
title: "Research: is a Mail module possible without Apple credentials?"
labels: ["module-proposal", "macos", "privacy", "difficulty: advanced", "status: needs design", "priority: low"]
milestone: "0.6"
area: Modules
difficulty: advanced
---

## Context

Mail has no documented data framework. IMAP to an Apple mail account would need an app-specific password, which is an
Apple credential and therefore out of scope. Mail app scripting is the only remaining surface.

## Acceptance criteria

- [ ] A report on the Mail scripting interface: headers and bodies available, performance, attachments, change
      detection, permissions, and privacy implications of syncing mail to the hub.
- [ ] Recommendation, including "do not build" if it cannot meet the rules.
- [ ] Synthetic mailboxes only.

## Pointers

- `docs/modules.md`, `GOVERNANCE.md` (scope)
