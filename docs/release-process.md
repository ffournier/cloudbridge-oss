# Release process

## Versioning

CloudBridge follows [Semantic Versioning 2.0.0](https://semver.org/).

- **Before 1.0** (`0.y.z`): a minor bump (`0.5.0`) may contain breaking changes, which the changelog calls out with
  upgrade notes. Patch releases (`0.4.1`) contain fixes only.
- **From 1.0**: breaking changes only in a major release.
- One version number for the whole repository: the hub (`hub/pyproject.toml`, `cloudbridge_hub.__version__`), the
  Android app (`versionName`; `versionCode` always increases) and the Mac connector (`Connector.version`) are bumped
  together. (In 0.4.1 the hub reports `0.4.0` and the connector its own version, `0.3.0`; aligning it is an open issue.)
- The wire contract is versioned separately in the URL (`/api/v1`). Inside it, changes are additive; clients detect
  features through `api_features` in `GET /api/v1/status`.
- Pre-releases: `0.5.0-rc.1`. Tags: `v<version>`.

## Milestones

Each release has a GitHub milestone (`0.4.x Public Beta hardening`, `0.5`, `0.6`, `1.0`). Milestones have no dates.
An issue enters a milestone when a maintainer agrees to it; it leaves if nobody is working on it when the release is
cut. See [ROADMAP.md](../ROADMAP.md).

## Branches

1. Development happens on `develop`.
2. Feature freeze: create `release/x.y` from `develop`. Only fixes, version bumps and release notes go there.
3. Release: tag `vx.y.0` on `release/x.y`, merge `release/x.y` into `main` (fast-forward or merge commit as protection
   allows) and back into `develop`.
4. Patch: fix on `release/x.y` (or cherry-pick from `develop`), tag `vx.y.z`, merge forward.

## Release checklist

- [ ] All issues in the milestone closed or moved.
- [ ] CI green on the release branch: hygiene, hub (arm64 and amd64), Android unit tests, lint and unsigned release
      build, connector build and tests, CodeQL, dependency review, secret scan.
- [ ] Schema migrations: additive, tested against a database from the previous release, rollback to the previous hub
      version verified with synthetic data.
- [ ] Security-sensitive changes since the last release listed and reviewed as in [GOVERNANCE.md](../GOVERNANCE.md).
- [ ] `THIRD_PARTY_NOTICES.md` and the in-app licences screen updated if dependencies changed; NOTICE up to date.
- [ ] `CHANGELOG.md`: move `[Unreleased]` to the new version, with upgrade and rollback notes.
- [ ] Version bumped in all three components.
- [ ] Tag signed by the releasing maintainer.

## Artefacts, checksums and signing

Every published artefact is built from the tag, in CI or by a maintainer on clean infrastructure, and listed with its
SHA-256 in a `SHA256SUMS` file attached to the GitHub release.

| Artefact | Built from | Signed with |
|---|---|---|
| Source archive | the tag (GitHub) | — (verify the signed tag) |
| Android APK (`app.cloudbridge.android`) | `./gradlew :app:assembleRelease` | the **project release-signing key** (Android APK Signature Scheme v2+) |
| Mac connector zip | `deploy/macos/package-connector.sh` | ad-hoc code signature (no Apple Developer ID); integrity through `SHA256SUMS` |
| Hub container image | not published yet; self-hosters build locally | — |
| `SHA256SUMS` | generated after the build, published with each release | not signed; the APKs it lists are signed with the project release key ([signing.md](signing.md)). Signing the checksum file is a roadmap item |

**Project key.** Official releases are signed by a dedicated **project release-signing identity**, held by the
maintainers on release duty and independent of any individual's personal keys. Its custody, backup, rotation and the
published fingerprints are documented in [signing.md](signing.md). The APK signing certificate fingerprint is printed
in every release note so users can check it (`apksigner verify --print-certs`).

**Contributors** build and sign their own development builds with their own debug or release keys
([DEVELOPMENT.md](../DEVELOPMENT.md#signing-your-own-builds)). Such builds are never published as official releases,
and a build signed with another key cannot update an official install.

## Verifying a release

```sh
sha256sum -c SHA256SUMS                     # or: shasum -a 256 -c SHA256SUMS on macOS
apksigner verify --print-certs app-release.apk   # compare with the fingerprint in docs/signing.md and the release note
git tag -v v0.4.1                                # signed tag
```

## Reproducibility

The goal is reproducible Android and connector builds (same tag, same toolchain, same bytes apart from the signature).
This is not achieved yet and is tracked as an open issue; until then, verify the checksums and the APK signature.

## After the release

- Publish release notes (Highlights, Upgrade, Rollback, Known issues, Checksums, Signing fingerprints).
- Announce in GitHub Discussions → Announcements.
- Open the next milestone and an `[Unreleased]` section in the changelog.
