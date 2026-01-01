---
title: "Hub: retention and verification for off-host backup targets"
labels: ["backend", "self-hosting", "privacy", "enhancement", "difficulty: intermediate", "priority: medium"]
milestone: "0.5"
area: Self-hosting
difficulty: intermediate
---

## Context

`prune-backups --older-than N` expires archives in the data volume's `backups/`, but archives written to
`CB_BACKUP_TARGET_PATH` (a NAS mount, an external disk) need manual retention. Old archives keep photos that were
hidden later, so retention matters for privacy.

## Acceptance criteria

- [ ] `prune-backups` can act on the configured target path (opt-in flag), only on files matching
      `cloudbridge-*.cbbk`, never following symlinks.
- [ ] The backup profile can verify the new archive's structure after writing (without the secret key: header,
      manifest signature or size checks only).
- [ ] `doctor` reports the age of the newest archive on the target when it is mounted.
- [ ] Tests with a temporary target directory.

## Pointers

- `hub/cloudbridge_hub/backups.py`, `backupcrypt.py`, `cli.py`, `doctor.py`; `deploy/compose.yaml` (profile `backup`)
