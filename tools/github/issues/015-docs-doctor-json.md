---
title: "Docs: document `doctor --json` output and exit codes for monitoring scripts"
labels: ["documentation", "backend", "self-hosting", "good first issue", "difficulty: beginner", "priority: low"]
milestone: "0.4.x Public Beta hardening"
area: Self-hosting
difficulty: beginner
---

## Context

`cloudbridge-hub doctor` exits 0/1/2 and supports `--json`, which is handy for cron or monitoring, but the JSON shape
is only visible in the code.

## Acceptance criteria

- [ ] A section in `docs/install/hub-docker.md` (or a new `docs/operations.md`) with an example JSON output using
      documentation addresses, the meaning of each field and the exit codes.
- [ ] A small example shell snippet that alerts locally on exit code 2.
- [ ] A test in `hub/tests/` that pins the top-level JSON keys, so the docs stay correct.

## Pointers

- `hub/cloudbridge_hub/doctor.py`, `hub/tests/test_selfhost.py`
