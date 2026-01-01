---
title: "Hub: add ruff and bandit to CI"
labels: ["backend", "ci", "difficulty: intermediate", "priority: medium"]
milestone: "0.4.x Public Beta hardening"
area: Hub
difficulty: intermediate
---

## Context

The hub has no linter or static security check in CI. CodeQL covers Python, but fast local linting helps
contributors.

## Acceptance criteria

- [ ] `ruff` and `bandit` pinned with hashes in `hub/requirements-dev.txt` (or a separate lint requirements file).
- [ ] Configuration in `hub/pyproject.toml`; existing findings either fixed or suppressed inline with a reason.
- [ ] A CI step runs both; documented in `DEVELOPMENT.md`.

## Pointers

- `hub/pyproject.toml`, `hub/requirements-dev.txt`, `.github/workflows/ci.yml`
