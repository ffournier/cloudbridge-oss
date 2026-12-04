<!--
SPDX-FileCopyrightText: 2026 CloudBridge contributors
SPDX-License-Identifier: AGPL-3.0-only
-->

# Dependency maintenance policy

Dependabot opens update pull requests. They pass through CI and branch protection like every other PR. This page sets
out which updates can merge with little attention and which always need a maintainer.

Configuration: `.github/dependabot.yml` (grouping) and `.github/workflows/dependabot-automerge.yml` (auto-merge policy).

## Rules

1. **Nothing skips a check.** Every Dependabot PR must pass every required check on `main`: repository hygiene,
   gitleaks, DCO, hub tests, hub image build, Android unit tests, lint and release build, Mac connector, CodeQL for
   Python, Java/Kotlin and Swift, and dependency review (vulnerabilities and licences). Failing security checks are
   fixed, never disabled, to get an update merged.
2. **Auto-merge is limited to low-risk patch updates.** The workflow queues a PR for GitHub auto-merge only when all
   of these hold:
   - Dependabot opened it from this repository, and its commits are verified as Dependabot's.
   - The ecosystem is Gradle or pip.
   - Every updated dependency is a semver patch version.
   - No dependency is on the security-sensitive list below.
   - The package's maintainers did not change in that release.

   GitHub then merges only after every required check and the required review have passed.
3. **Maintainer review is always required** for:
   - major and minor updates;
   - GitHub Actions, Docker base images and Swift packages;
   - security-sensitive dependencies:
     - TLS and networking: OkHttp, the OkHttp adapters for Coil and Media3, h11, idna;
     - database and storage: Room, SQLite, DataStore, WorkManager;
     - cryptography and authentication: `cryptography`, cffi, pycparser, androidx.biometric;
     - pairing and camera: ZXing, `qrcode`, CameraX;
     - I/O under the TLS stack: Okio;
     - request parsing and serving: FastAPI, Starlette, Uvicorn, Pydantic, AnyIO;
     - the build toolchain: AGP, Kotlin, KSP, the Gradle wrapper.
4. **Grouping reduces noise.** Each ecosystem gets one PR for all its ordinary patch updates. Minor AndroidX updates
   (sensitive ones excluded), minor kotlinx updates, and GitHub Actions minor and patch updates each get one grouped
   PR. Majors and sensitive dependencies always get their own PR.

## What a maintainer checks on a reviewed update

- **TLS pinning:** `CaPinningTest`, `PairingStepUpTest` and `HubClientFactory` behaviour unchanged. No new trust
  manager, hostname verifier or client outside `core/network`.
- **Hidden album and privacy isolation:** `HiddenAlbumPackagingTest` passes. The hub's visibility and tombstone
  invariant tests (`tests/test_invariants.py`) pass.
- **Database integrity:** Room schema exports unchanged, or covered by a migration and a migration test.
- **Licences:** the dependency-review licence allow-list passes. `THIRD_PARTY_NOTICES.md` and the in-app licences
  screen are updated when a dependency is added or changes licence.
- **Python hashes:** wheel hashes for both x86_64 and aarch64 are present.

## Repository settings this policy relies on (founder decisions)

The workflow only enables auto-merge. Whether merges then happen without a person depends on settings that only the
founder changes:

| Setting | Current | Effect |
|---|---|---|
| Settings → General → "Allow auto-merge" | off | While off, eligible PRs are labelled `automerge: eligible` and wait for a maintainer |
| Branch protection: required code-owner review | on | A code owner (the founder) must still approve each PR. Approving an eligible PR merges it as soon as the checks pass |
| Actions → "Allow GitHub Actions to create and approve pull requests", plus the repository variable `DEPENDABOT_AUTO_APPROVE=true` | off | Lets the workflow approve eligible PRs. This does not satisfy code-owner review while that stays on |

Fully unattended merging would also need code-owner review relaxed for dependency manifests. That weakens a
protection, so it is not configured here. Only the founder can decide it.
