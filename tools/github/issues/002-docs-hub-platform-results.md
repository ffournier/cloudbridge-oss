---
title: "Docs: collect hub install results by platform (amd64, arm64 boards, NAS)"
labels: ["documentation", "self-hosting", "good first issue", "help wanted", "difficulty: beginner", "priority: medium"]
milestone: "0.4.x Public Beta hardening"
area: Self-hosting
difficulty: beginner
---

## Context

The project has verified the hub on linux/arm64 only. Users installing on other hardware can help everyone by
recording what worked.

## Acceptance criteria

- [ ] A "Tested platforms" table in `docs/install/hub-docker.md`: CPU architecture, OS and version, Docker and Compose
      versions, result of `doctor`, notes.
- [ ] At least one amd64 entry from a real install (no hostnames, addresses or personal details).
- [ ] A short note on how to add a new row via a pull request.

## Pointers

- `docs/install/hub-docker.md` ("Architecture support")
- `deploy/check-host.sh`, `cloudbridge-hub doctor`
