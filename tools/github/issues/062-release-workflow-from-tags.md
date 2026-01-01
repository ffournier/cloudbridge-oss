---
title: "Release workflow: build artefacts from tags with SHA256SUMS"
labels: ["ci", "security", "help wanted", "difficulty: advanced", "priority: high"]
milestone: "1.0"
area: CI
difficulty: advanced
---

## Context

`docs/release-process.md` describes artefacts built from tags with a `SHA256SUMS` file, and `docs/release-channels.md`
describes the channels. Today releases are built manually.

## Acceptance criteria

- [ ] A tag-triggered workflow builds the unsigned release APK and the connector zip, generates `SHA256SUMS`, and
      attaches them to a draft release; actions pinned by SHA; minimal permissions.
- [ ] Signing happens outside CI by a maintainer holding the project key (as in `docs/signing.md`) unless a reviewed
      design moves it into CI.
- [ ] Build provenance attestation evaluated and documented.

## Pointers

- `docs/release-process.md`, `docs/release-channels.md`, `.github/workflows/nightly.yml`
