---
title: "Docs: schedule encrypted hub backups with a systemd timer or cron"
labels: ["documentation", "self-hosting", "good first issue", "difficulty: beginner", "priority: medium"]
milestone: "0.5"
area: Self-hosting
difficulty: beginner
---

## Context

Encrypted backups exist (`backup-keygen`, `docker compose --profile backup run --rm cloudbridge-backup`), but making them
regular is left to the operator, and `doctor` warns when the newest backup is older than 7 days.

## Acceptance criteria

- [ ] Example systemd service + timer and an equivalent cron line, running the backup profile daily.
- [ ] A monthly restore drill example with `backup-verify`.
- [ ] Retention guidance with `prune-backups`, including the note that hiding a photo never reaches old archives.

## Pointers

- `deploy/compose.yaml` (profile `backup`), `docs/install/hub-docker.md`
