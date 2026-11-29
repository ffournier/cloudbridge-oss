# Roadmap

This page describes what CloudBridge does today, the themes we want to work on next, and where contributions help
most. It has **no dates and no promises**: milestones describe direction, and their content changes as we learn. The
day-to-day plan lives in the GitHub milestones and the issue tracker.

## Product features by area

Status legend: **Available** = in the 0.4.x release; **Open** = not implemented, open for design and contribution.

| Area | Status | What exists / what is open |
|---|---|---|
| Photos: browse | Available | Grid, filters, albums and folders, smart and shared albums, viewer, Live Photos, video, info panel, timeline navigation, metadata search, sharing with location stripping |
| Photos: camera backup | Available | Resumable, hash-verified uploads, import through PhotoKit, confirmation, deduplication |
| Photos: editing | Available (save as copy) | Phone-side editor, new file on the phone only. Applying edits to Apple Photos is open and requires write-back |
| Photos: write-back (favourites, albums, edits) | Open | Disabled at compile time today. Any proposal needs a module proposal, a journal and a security review |
| Hidden album | Available (off by default) | Biometric-only access, live relay, nothing persisted |
| Calendar | Available (read-only, off by default) | EventKit events in a −90 … +365 day window |
| Reminders | Available (read-only, off by default) | Lists, open reminders, recently completed |
| Contacts | Available (read-only, off by default) | Contacts and groups, without photos |
| Drive, Notes, Mail, Local AI | Open | Not in this release; see [Optional future features](#optional-future-features) |
| Backup of the hub | Available (manual) | Encrypted archives to a public key; scheduling and off-host rotation are open |
| Networking | Available | Direct LAN or VPN path selection on Android and macOS |
| Security | Available | Private CA with name constraints, pinning, revocation, visibility gate, step-up signatures. Key attestation, fuzzing and an external audit are open |
| Self-hosting | Available | `doctor`, `preflight`, host check, local metrics. amd64 builds and passes 647 of 653 hub tests under QEMU emulation; native amd64 verification and published release images are open |
| Android UX | Available | Foldable and large-screen layouts. Translations and an accessibility audit are open |

## Optional future features

These are documented here as possible directions. None of them is implemented in 0.4.1, and none is promised. Each
would be optional and off by default, and would go through a proposal and review first.

| Feature | Idea | Where it is discussed |
|---|---|---|
| Drive | Read-only browsing of a folder the user grants on the Mac | Module proposal issue, [docs/modules.md](docs/modules.md) |
| Notes | Only if a read-only approach fits the "documented APIs, no credentials" rule; research first | Research issue |
| Mail | Same rule; research may conclude it should not be built | Research issue |
| Local AI | Semantic search and duplicates on the hub, CPU profile, no data leaves the hub | Issues labelled `ai` |
| Community module registry | Signed manifests and review tiers for modules outside the main repository; no remote code execution | [docs/plugins/registry.md](docs/plugins/registry.md) (proposal) |
| Encrypted off-host backups | Scheduled encrypted archives with retention on a NAS or external disk (manual encrypted backups already exist) | Issues labelled `self-hosting` |
| Translations | App translations after string scaffolding | Issues labelled `translation` |
| F-Droid | Metadata, reproducible builds, inclusion review | Issues on F-Droid and reproducible builds |
| Nightly app channel | A separate `.nightly` application id so nightlies install next to stable and beta | [docs/release-channels.md](docs/release-channels.md) |

## Milestones

### 0.4.x: Public Beta hardening

Fix what beta users report, without new features.
- Confirm amd64 hubs on real hardware and make the native amd64 CI job blocking.
- Close gaps found by device testing on phones and foldables beyond the ones the project has.
- Static analysis (CodeQL) clean-up and first fuzzing of the parsers.
- Documentation fixes from first-time installers.

### 0.5: Contributor experience and reach

Make CloudBridge easier to build, test, translate and use.
- Translation scaffolding and the first community translations.
- Accessibility audit of the grid, viewer and editor, with fixes.
- A screenshot generator on top of the synthetic developer environment (`make dev-up`), so nobody needs a real
  library to document the app (issue 028).
- Reproducible Android builds and F-Droid metadata preparation.
- Scheduled encrypted backups with rotation to an off-host target.

### 0.6: Module expansion

Grow the module platform carefully.
- Drive module: design review, then a read-only first version.
- Research reports for Notes and Mail within the project's rules.
- Local AI as an opt-in profile, if packaging, licences and review are complete.
- Module SDK clean-ups based on what the new modules needed.

### 1.0: Stable

Commit to stability.
- Stable `/api/v1` contract with a deprecation policy.
- Signed, checksummed releases built by CI from tags, with a documented release key.
- An external security review and the resolution of its findings.
- Final project name after the trademark review.
- Upgrade and rollback paths tested across all 0.x releases.

## Community contribution opportunities

- **Good first issues:** documentation, translations, small UI polish and test additions. Filter by
  `good first issue` and `difficulty: beginner`.
- **Help wanted:** amd64 results on real hardware, accessibility, foldable and tablet testing, F-Droid metadata, synthetic data
  tooling, CI hardening. Filter by `help wanted`.
- **Design work:** module proposals for Drive, Notes or Mail, using the *Module proposal* issue template and
  [docs/modules.md](docs/modules.md).
- **Security:** fuzzing, review of the threat model, key attestation research. Report vulnerabilities privately as in
  [SECURITY.md](SECURITY.md).
- **Testing:** run the hub on your hardware and the app on your device, and tell us what broke, with synthetic data.

## Documented limitations

- Photos hidden on another Apple device remain visible until the Mac reports the change, within the configured
  policy window (15 minutes by default).
- The Mac must be on to fetch uncached previews and originals, import backups, confirm the hidden set and serve the
  Hidden album.
- One hub serves one Mac library.
- The hub is LAN-first and must not be exposed to the internet; remote access needs a VPN.
- The hub cannot verify by itself that the phone's Hidden album key is biometric-only (no key attestation yet).
- Edited copies are 8-bit sRGB JPEGs; HDR and wide gamut are lost. Video editing is limited to trim, rotate and mute.
- The Hidden album needs Android 11 or later and an enrolled strong biometric. It is off by default on the hub and the
  Mac, and is in the release and beta builds of the app only (never in debug builds).
- amd64 hubs: the image builds for linux/amd64 from hash-pinned wheels. Under QEMU emulation 647 of 653 hub tests
  pass; the other 6 are latency benchmarks and heartbeat-window tests that the ~15x slower emulation exceeds. amd64
  has not yet been verified on native hardware; CI runs a non-blocking native amd64 job. Please report results
  from real amd64 hosts.
- Releases attach a signed Android APK only; the hub and the Mac connector are built from source, and no container
  images are published yet. Publishing a hub image first needs the image's
  licence obligations met (Debian base and numpy's libgfortran source offer; [docs/release-channels.md](docs/release-channels.md)).
- Write-back to Apple Photos is disabled in every component; the camera-backup import is the only library change.
- The local AI sidecar is not in this repository yet; the hub's optional `ai` module is off by default.
- The developer environment (`make dev-up`) serves synthetic data only: no videos, Live Photos or place names, only full
  hidden-set sweeps (no incremental changes), and testing the Hidden album needs the beta build.
