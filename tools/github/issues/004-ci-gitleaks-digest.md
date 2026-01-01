---
title: "CI: reviewed gitleaks allowlist for synthetic test fixtures"
labels: ["ci", "security", "difficulty: intermediate", "priority: medium"]
milestone: "0.4.x Public Beta hardening"
area: CI
difficulty: intermediate
---

## Context

`gitleaks.yml` runs a digest-pinned gitleaks image over the full history. Test suites contain throwaway certificates
and synthetic tokens that may trigger findings, and there is no reviewed allowlist yet.

## Acceptance criteria

- [ ] A `.gitleaks.toml` allowlists only specific synthetic test files or patterns, each with a comment explaining why.
- [ ] The full-history scan passes on `main`; a deliberately planted fake secret on a test branch fails it.
- [ ] Changes to `.gitleaks.toml` are listed as security-sensitive in `CONTRIBUTING.md` and `CODEOWNERS`.

## Pointers

- `.github/workflows/gitleaks.yml`
- Test certificates and tokens under `hub/tests/`, `bridge/Tests/`, `android/**/src/test/`
