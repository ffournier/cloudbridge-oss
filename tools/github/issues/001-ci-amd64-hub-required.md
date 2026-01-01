---
title: "CI: confirm the hub on native linux/amd64 and make the amd64 jobs required"
labels: ["ci", "backend", "self-hosting", "help wanted", "difficulty: intermediate", "priority: high"]
milestone: "0.4.x Public Beta hardening"
area: Self-hosting
difficulty: intermediate
---

## Context

The hub image builds for linux/amd64 (every dependency installed from hash-pinned wheels, including the x86_64 hashes
for `cffi`, `cryptography`, `numpy` and `pydantic_core` in `hub/requirements.txt`). Under QEMU emulation 647 of 653
hub tests pass; the other 6 are latency benchmarks and tests bound to the connector heartbeat window, which the
roughly 15x slower emulation exceeds. amd64 has not yet been verified on native hardware: the `hub` and `hub-image` jobs in `.github/workflows/ci.yml` run natively on
`ubuntu-latest` (amd64) with `continue-on-error: true` until they are green. Please report results from real amd64
hosts.

## Acceptance criteria

- [ ] The amd64 `hub` job installs with `--require-hashes` and the full test suite passes on `main`.
- [ ] The amd64 `hub-image` job builds `hub/Dockerfile` natively and the smoke test passes.
- [ ] Any wrong hash is corrected from PyPI metadata for the exact wheel tag pip selects on `python:3.12-slim`.
- [ ] `continue-on-error` is removed for amd64 and both jobs are added to the required status checks.
- [ ] `docs/install/hub-docker.md` architecture table updated to "verified".

## Pointers

- `hub/requirements.txt` (header comment), `hub/requirements-dev.txt`, `hub/Dockerfile`
- `.github/workflows/ci.yml` jobs `hub`, `hub-image`
