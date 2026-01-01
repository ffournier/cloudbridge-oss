# Changelog

All notable changes to this project are documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and this project adheres to
[Semantic Versioning](https://semver.org/spec/v2.0.0.html). Component versions: hub `0.4.0`, Android app `0.4.1`
(versionCode 11), Mac connector built from the same tag (it reports its own version string, `0.3.0`). The wire contract is `/api/v1`.

## [Unreleased]

## [0.4.1] - 2026-11-29

First public release (Public Beta). It contains everything listed under 0.4.0. Compared with 0.4.0 only the Android
app changed; the hub and the Mac connector are unchanged.

Release APKs are signed with the project release key, certificate SHA-256
`BE:13:07:80:18:B1:C7:D9:9C:D3:E8:4D:BD:AF:2F:84:F4:50:B1:2C:31:09:E9:9B:B3:93:63:8E:58:EE:63:12`. How to verify an APK
is described in [docs/signing.md](docs/signing.md).

### Added

- **"Today" button on the photo grid:** appears after scrolling more than 10 rows or while a month jump is active,
  and returns to the newest photos. A long scroll restarts the list from the newest photos instead of scrolling
  through placeholders; a month jump is cleared.

### Fixed

- The grid's scroll anchor ignores items reported before the new list's first page has loaded, so a stale position
  from the previous list is never restored.

## [0.4.0] - 2026-11-29

Not published separately: 0.4.0 is published as part of 0.4.1, the first public release (Public Beta). Versions
before 0.4.0 were developed privately and were never published; their history is summarised here rather than released
separately.

### Added

- **Hub (FastAPI, SQLite):** pairing with single-use codes, a private CA with critical name constraints (offline CA
  key), token hashing and revocation; asset index with keyset paging and timeline navigation (start date, previous and
  next cursors); albums, folders, shared and smart albums; thumbnail storage and bounded preview/original caches;
  resumable, hash-verified backup uploads; connector job queue with long-poll.
- **Hub viewer extensions:** detail fields (camera, lens, exposure), Live Photo paired videos, alternative versions,
  smart album types, and offline place names from GeoNames data installed by the operator.
- **Metadata search** (`GET /api/v1/search`): camera, file, album, place, keyword and year terms, with structured
  filters; search terms are never logged.
- **Module platform:** `HubModule` registry with namespaced routes, per-module schema migrations, an idempotent
  connector task queue, purge hooks for module tables, and an invariant test over the live schema.
- **Read-only Calendar, Reminders and Contacts modules**, off by default on the hub (`CB_MODULES_ENABLED`) and opt-in on
  the Mac (`cloudbridge-connector module enable …`), with Android feature screens.
- **Hidden album (Private gallery v2):** live relay from the Mac with short step-up sessions, opened only with a
  biometric-only Android Keystore key registered at pairing; scope gate (`off`, `synthetic`, `all`) on both hub and Mac,
  where the stricter one wins; nothing persisted on the hub or the phone. Off by default.
- **Visibility enforcement:** hidden-asset tombstones with database triggers, a revocation feed, full and delta
  sweeps from the connector, a `423` gate for visual routes, and step-up signatures to relax the policy.
- **Self-hosting:** generic `.env`-driven `deploy/compose.yaml`, `deploy/check-host.sh`, `doctor`, `preflight`,
  automatic pre-migration backups, encrypted backups to a public key (`backup-keygen`, `backup-create`,
  `backup-verify`, `restore`), local metrics in Prometheus text format, DNS names in certificates.
- **Mac connector:** PhotoKit indexing with opaque ids, thumbnails, preview/original fetches including on-demand
  downloads, verified import of phone backups, hidden-set sweeps and change observer, separate named instances,
  a reliable login item, and packaging as an ad-hoc signed app without a paid developer membership.
- **Network path selection** on Android and macOS: direct LAN when reachable, otherwise the default route (typically
  a VPN), with identical pinning on every path.
- **Android app:** pairing by QR or manual entry with fingerprint confirmation; adaptive layouts for foldables
  (single pane on the cover screen, three panes on the inner screen, tabletop viewer) and large screens; paged grid
  with filters, month headers, timeline scrubber and year/month picker; viewer with info panel, Live Photos, video
  controls, multi-select and share variants with optional location stripping; metadata search; camera backup with
  scope choice (everything, only new, from a date); app lock; licences screen.
- **Android editor:** recipe-based photo editing (geometry, adjustments, built-in CC0 looks) with a CPU reference
  renderer and an optional GPU preview; video trim, rotate and mute; "Save as copy" to the phone gallery only.
- **Room database v2** with exported schemas and a lossless v1 to v2 migration.
- **Release engineering:** SPDX headers on every source file (REUSE 3.3), a third-party licence inventory, and a
  repository hygiene scanner (secrets, binaries, image metadata, SPDX) in CI.

### Changed

- The Hidden album key is biometric-only (never the device PIN) and is registered only at pairing. Phones paired
  before this change must pair again to use the Hidden album.
- Connector busy failures are relayed as retryable `503 busy` with `Retry-After`, and concurrent Hidden album jobs are
  queued instead of rejected.
- Gallery paging no longer stalls or jumps on large libraries.
- Screenshot protection covers every dialog and bottom sheet, and every screen that shows content.

### Security

- Write-back to Apple Photos is disabled at compile time in hub, connector and app: write actions cannot be
  registered or declared.
- Fixes from independent security and code reviews of the Hidden album, the editor and the visibility enforcement.

### Known limitations

- amd64 hubs: the image builds for linux/amd64 from hash-pinned wheels. Under QEMU emulation 647 of 653 hub tests
  pass; the other 6 are latency benchmarks and heartbeat-window tests that the ~15x slower emulation exceeds. amd64
  has not yet been verified on native hardware; CI runs a non-blocking native amd64 job. Please report results
  from real amd64 hosts.
- The experimental local AI sidecar is not in this repository yet and is not part of this release. The hub's
  optional `ai` module client is off by default (`CB_AI_ENABLED`) and does nothing without the sidecar.
- See the Limitations section of the [README](README.md) and [docs/threat-model.md](docs/threat-model.md).

[Unreleased]: https://github.com/ft-dev-org/cloudbridge-oss/compare/v0.4.1...HEAD
[0.4.1]: https://github.com/ft-dev-org/cloudbridge-oss/releases/tag/v0.4.1
[0.4.0]: https://github.com/ft-dev-org/cloudbridge-oss/releases/tag/v0.4.1
