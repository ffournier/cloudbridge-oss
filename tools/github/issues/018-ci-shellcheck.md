---
title: "CI: shellcheck for deployment and build scripts"
labels: ["ci", "self-hosting", "good first issue", "difficulty: beginner", "priority: low"]
milestone: "0.4.x Public Beta hardening"
area: CI
difficulty: beginner
---

## Context

Shell scripts run on users' machines (`deploy/check-host.sh`, `deploy/macos/package-connector.sh`,
`bridge/scripts/*.sh`), but nothing lints them.

## Acceptance criteria

- [ ] A CI job runs `shellcheck` (from the runner's package manager or a digest-pinned image) on every `*.sh`.
- [ ] Existing warnings fixed or suppressed inline with a short reason.
- [ ] Documented in `DEVELOPMENT.md`.

## Pointers

- `deploy/check-host.sh`, `deploy/macos/package-connector.sh`, `bridge/scripts/`, `tools/github/bootstrap.sh`
