---
title: "Prepare a review pack for an external security review"
labels: ["security", "documentation", "difficulty: intermediate", "priority: high"]
milestone: "1.0"
area: Security
difficulty: intermediate
---

## Context

An external review is a 1.0 goal. Reviewers need a compact, current pack: architecture, trust boundaries, invariants,
how to set up a synthetic test environment, and known residual risks.

## Acceptance criteria

- [ ] `docs/security/review-pack.md` linking the threat model, architecture diagrams, invariant tests and a
      step-by-step synthetic test setup.
- [ ] A list of security-sensitive files and the invariants each one upholds.
- [ ] Known residual risks with their current mitigations.

## Pointers

- `docs/threat-model.md`, `docs/architecture.md`, `CONTRIBUTING.md` (security-sensitive paths)
