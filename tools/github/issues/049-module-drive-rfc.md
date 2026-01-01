---
title: "[Module proposal] Drive: read-only access to a user-granted folder on the Mac"
labels: ["module-proposal", "macos", "backend", "android", "help wanted", "difficulty: advanced", "status: needs design", "priority: medium"]
milestone: "0.6"
area: Modules
difficulty: advanced
---

## Context

A Drive module would let the phone browse files from a folder the user grants on the Mac (for example their iCloud
Drive folder as synced by macOS), using `FileManager` and `NSFileCoordinator`. The module id `drive` is reserved; no
code exists.

## Acceptance criteria (design, not implementation)

- [ ] A design document following the *Module proposal* template and `docs/modules.md`: folder grant (security-scoped
      bookmark), what is synced (tree and metadata) versus fetched on demand, hub tables `drive_*`, cache limits, purge
      on revoke or folder removal.
- [ ] Handling of placeholder (not downloaded) files without triggering mass downloads.
- [ ] Privacy: file names are personal data; logging, search and retention rules stated.
- [ ] Read-only first version scoped; uploads explicitly out of scope until write-back has a reviewed design.
- [ ] Reviewed by a maintainer and a security reviewer before any implementation issue is opened.

## Pointers

- `docs/modules.md`, `hub/cloudbridge_hub/modules/apple.py`, `bridge/Sources/BridgeCore/AppleModules/`
