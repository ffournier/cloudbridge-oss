# Contributing to CloudBridge

Thank you for considering a contribution. CloudBridge handles people's private photos, calendars and contacts, so
the bar for every change is **correctness and privacy first, features second**.

Before you start, please read:

- [DEVELOPMENT.md](DEVELOPMENT.md): how to build and test each component without any private infrastructure;
- [docs/architecture.md](docs/architecture.md) and [docs/threat-model.md](docs/threat-model.md);
- [docs/modules.md](docs/modules.md) if you want to add or change a module;
- [GOVERNANCE.md](GOVERNANCE.md) for how decisions are made, and the [Code of Conduct](CODE_OF_CONDUCT.md).

Security vulnerabilities are **never** reported in public issues: see [SECURITY.md](SECURITY.md).

## Ground rules

1. **Keep every security invariant** in the threat model. If a change touches hidden-photo handling, the Hidden
   album, pairing, TLS, tokens, purging, module tables or logging, say so in the pull request and explain why the
   invariants still hold.
2. **Synthetic data only.** Tests, fixtures, screenshots, logs, issue reports and pull requests must never contain real
   photos, real file names, locations, calendar entries, contacts, asset identifiers or tokens. See
   [docs/testing.md](docs/testing.md).
3. **Documented Apple frameworks only.** No private APIs, no direct access to the Photos database files, no Apple
   credentials of any kind (including app-specific passwords). The serving and sync path never writes to the Photos
   library except the camera backup import, and never writes to Calendar, Reminders or Contacts. The connector's
   opt-in developer commands (`cloudbridge-connector privacy-test …`) create and hide only synthetic test assets in a
   dedicated test album and never touch other items.
4. **Write-back stays off.** Write actions to Apple Photos are refused at registration time in the hub and cannot be
   declared by connector providers. Do not add switches around this; proposals go through a module proposal issue and
   the security review described in [GOVERNANCE.md](GOVERNANCE.md).
5. **No network services beyond the hub.** No telemetry, analytics, crash reporting, remote configuration or
   third-party APIs in any component.
6. **Pin what you add.** Python packages go into `hub/requirements*.txt` with exact versions and SHA-256 hashes (for
   both linux/aarch64 and linux/x86_64 where wheels differ). Android versions go into
   `android/gradle/libs.versions.toml`. GitHub Actions are pinned by full commit SHA.
7. **Licence headers.** Every source file carries `SPDX-FileCopyrightText` and `SPDX-License-Identifier:
   AGPL-3.0-only` lines; CI checks them.

## Developer Certificate of Origin (DCO)

CloudBridge uses the [Developer Certificate of Origin 1.1](https://developercertificate.org/) instead of a
Contributor Licence Agreement. The reasoning is in
[docs/governance/GOVERNANCE-DCO-vs-CLA.md](docs/governance/GOVERNANCE-DCO-vs-CLA.md).

By adding a `Signed-off-by` line to a commit you certify that you wrote the change, or otherwise have the right to
submit it under the project's licence (AGPL-3.0-only). Use your real name or a consistent, identifiable pseudonym
and an email address you can be reached at.

```sh
git commit -s -m "hub: reject empty search terms"
# adds: Signed-off-by: Your Name <you@example.com>
```

Forgot it? Amend the last commit with `git commit --amend -s --no-edit`, or sign off a whole branch with
`git rebase --signoff develop`, then force-push **your own** branch. Every commit in a pull request must be signed off;
a DCO check enforces this.

## Branch model

| Branch | Purpose | Who merges |
|---|---|---|
| `main` | Latest released state plus documentation fixes. Protected: no direct pushes, no force-push, linear history | Maintainers |
| `develop` | Integration branch for the next minor release. Pull requests target `develop` by default | Maintainers |
| `release/x.y` | Stabilisation of release `x.y`: only fixes, version bumps and release notes. Patch releases `x.y.z` are tagged here | Maintainers |
| `feature/<topic>`, `fix/<topic>` | Your work, in your fork | You |

Security fixes may be prepared privately (see [SECURITY.md](SECURITY.md)) and merged into the affected
`release/x.y` and `develop` at disclosure time.

## Pull request flow

1. **Open or find an issue first** for anything bigger than a small fix, so we can agree on the approach. New
   modules start with a *Module proposal* issue.
2. **Fork, branch from `develop`**, keep the change focused (one logical change per pull request).
3. **Write tests** for the behaviour you add or fix. Pull requests without tests are not merged unless they only touch
   documentation.
4. **Run the checks locally** (see [DEVELOPMENT.md](DEVELOPMENT.md)): hub tests, Android unit tests and lint, connector
   tests.
5. **Open the pull request** against `develop`, fill in the template completely: test evidence, the security
   checklist and the privacy checklist.
6. **CI must be green**: repository hygiene (secrets, binaries, image metadata, SPDX), hub tests (arm64; the native amd64
   job reports without blocking until amd64 is confirmed on real hardware), Android unit tests, lint and an unsigned release build, connector build and
   tests, CodeQL, dependency review and the DCO check.
7. **Review** (below). Address comments with new commits; the maintainer squashes or rebases on merge.

## Review rules

- **Every external pull request needs a technical review by a maintainer** of the area it touches (see
  `.github/CODEOWNERS`).
- **Security-sensitive paths additionally need a security review** by a maintainer who did not author the change.
  Security-sensitive means anything under or affecting:
  - pairing, tokens, TLS and CA handling (`hub/cloudbridge_hub/security.py`, `tlsutil.py`, `netpolicy.py`,
    `android/core/network`, `android/core/security`, `bridge/Sources/BridgeCore/HubClient.swift`,
    `Credentials.swift`, `PairingURI.swift`, `DirectRelay.swift`);
  - visibility enforcement, tombstones and purging (`visibility.py`, `db.py` triggers, `maintenance.py`,
    `android/core/data` purge code, `VisibilityMonitor.swift`);
  - the Hidden album (`private_*.py`, `android/feature/private`, `bridge/Sources/BridgeCore/Private*.swift`);
  - the module platform and module tables (`hub/cloudbridge_hub/modules/`, `ModuleProvider.swift`,
    `android/core/modulekit`);
  - encrypted backups (`backupcrypt.py`, `backups.py`), deployment defaults (`deploy/compose.yaml`,
    `deploy/dev/compose.yaml` and the rest of `deploy/`, `hub/Dockerfile`) and CI workflows (`.github/`).
- A maintainer never approves their own pull request. While the project has a single maintainer, security-sensitive
  changes from that maintainer stay open for at least 72 hours for community review before merging, and the pull
  request says so.
- Reviewers check: tests cover the change, invariants hold, no content reaches logs, new tables storing asset ids have
  tombstone triggers and purge hooks, and nothing new talks to the network.

## Area-specific rules

**Hub (`hub/`)**

- A route that returns anything derived from a photo is a visual route and stays behind the visibility gate.
- Every new table or column that stores an asset id needs a tombstone trigger and a purge path;
  `tests/test_invariants.py` fails otherwise. Asset ids live only in columns named `asset_id` or `<name>_asset_id`,
  never inside JSON.
- Schema changes are additive and ship with a migration and tests that open an older database.
- Audit lines use the allow-listed keys only.

**Android (`android/`)**

- All network access goes through the single pinned client in `:core:network`. Never create another HTTP client or
  trust manager.
- Anything that caches photo data must be covered by the purge logic in `:core:data` and by the offline expiry rules.
- `:feature:private` must never depend on `:core:data` or `:core:sync` (an isolation test enforces this).
- Screens that show content set the secure-window flags used elsewhere in the app.

**Mac connector (`bridge/`)**

- Providers declare read actions only. Apple identifiers never leave the Mac: the hub sees opaque ids.
- Never run feature work against your own Photos library; use the synthetic tooling in [docs/testing.md](docs/testing.md).

## Translations, accessibility and documentation

These are as valuable as code. Look for issues labelled `translation`, `accessibility` and `documentation`. Please
keep user-facing text short, plain and free of marketing language.

What every label means, how to claim an issue, and how inactive items are handled (nothing is closed automatically):
[docs/community/labels-and-triage.md](docs/community/labels-and-triage.md).

## Questions

Use GitHub Discussions (see [docs/community/discussions.md](docs/community/discussions.md)). Issues are for actionable
bugs and agreed work items.
