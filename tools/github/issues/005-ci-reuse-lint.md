---
title: "CI: run `reuse lint` with a hash-pinned environment"
labels: ["ci", "help wanted", "difficulty: intermediate", "priority: medium"]
milestone: "0.4.x Public Beta hardening"
area: CI
difficulty: intermediate
---

## Context

The repository is REUSE 3.3 compliant (SPDX headers, `REUSE.toml`, `LICENSES/`), and the hygiene job checks SPDX
headers with `tools/ci/scanners.py`. The official `reuse lint` is not run in CI because its environment is not pinned.

## Acceptance criteria

- [ ] A `tools/ci/requirements-reuse.txt` with exact versions and hashes for `reuse` and its dependencies.
- [ ] A CI job installs it with `--require-hashes` and runs `reuse lint`.
- [ ] The job passes on `main` and fails when a file without a licence header is added.

## Pointers

- `REUSE.toml`, `LICENSES/`, `.github/workflows/ci.yml` (job `hygiene`)
