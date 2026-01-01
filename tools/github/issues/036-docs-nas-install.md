---
title: "Docs: running the hub on NAS devices with Docker"
labels: ["documentation", "self-hosting", "help wanted", "difficulty: beginner", "priority: medium"]
milestone: "0.5"
area: Self-hosting
difficulty: beginner
---

## Context

Many self-hosters run Docker on a NAS. These systems differ in Compose versions, volume ownership, UI-driven port
publishing and default network modes.

## Acceptance criteria

- [ ] `docs/install/nas.md` with generic guidance: uid/gid mapping (`CB_UID`/`CB_GID`), publishing on the LAN address
      only, where to keep the CA key directory, memory limits, and running `check-host.sh`.
- [ ] Notes per NAS family contributed by people who tested them (no vendor endorsements).
- [ ] Warnings about UI options that publish on all interfaces.

## Pointers

- `deploy/compose.yaml`, `deploy/cloudbridge.env.example`, `docs/install/hub-docker.md`
