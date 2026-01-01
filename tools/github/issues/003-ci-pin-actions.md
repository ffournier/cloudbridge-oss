---
title: "CI: fail the build when a workflow uses an action that is not pinned to a full SHA"
labels: ["ci", "security", "good first issue", "difficulty: beginner", "priority: high"]
milestone: "0.4.x Public Beta hardening"
area: CI
difficulty: beginner
---

## Context

Every third-party action in `.github/workflows/` is pinned to a full 40-character commit SHA with a version comment.
Nothing stops a future pull request from adding `uses: owner/action@v1`.

## Acceptance criteria

- [ ] A small script (Python standard library or shell) checks every `uses:` line in `.github/workflows/*.yml`: local
      actions (`./…`) and `docker://…@sha256:` images are allowed; everything else must be `owner/repo[/path]@<40 hex>`
      followed by a `# vX.Y.Z` comment.
- [ ] Runs in the `hygiene` job of `ci.yml`; a test fixture shows it rejects a tag reference.
- [ ] Documented in `CONTRIBUTING.md` ("Pin what you add").

## Pointers

- `.github/workflows/*.yml`, `.github/dependabot.yml` (keeps pins current)
