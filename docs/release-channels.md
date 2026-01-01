# Release channels: Stable, Beta, Nightly

| | **Stable** | **Beta** | **Nightly** |
|---|---|---|---|
| For | Everyday use | Testers who want upcoming changes early | Contributors and CI verification |
| Built from | a `vX.Y.Z` tag on `release/x.y` | a `vX.Y.Z-beta.N` tag on `release/x.y` (or `develop` before freeze) | `main` only, automatically, only on days with commits |
| Version | SemVer `0.4.1` | `0.5.0-beta.1` | `0.0.0-nightly.YYYYMMDD+<sha>` |
| Android application id | `app.cloudbridge.android` | `app.cloudbridge.android.beta` | `app.cloudbridge.android.nightly` (not yet a separate build type; see issue 065. Today nightly APKs are the `debug` and unsigned `release` builds) |
| Android signing | project release key | project release key | unsigned release APK, or the CI runner's debug key |
| Hub | built locally from the tag | built locally from the tag | built by CI; a multi-arch image `ghcr.io/ft-dev-org/cloudbridge-oss/hub:nightly` and `:nightly-YYYYMMDD` is pushed only after the maintainers enable it (see [Hub images](#hub-images)) |
| Mac connector | ad-hoc signed zip + `SHA256SUMS` | same | not built |
| Support | security fixes for the latest 0.4.z ([SECURITY.md](../SECURITY.md)) | bug reports welcome; no fixes promised | none; may be broken |
| Data | upgrade path tested | may need a re-pair or a fresh install between betas; the changelog says so | assume it can damage a test hub's data |

## Versioning

- SemVer 2.0.0 for stable releases; pre-releases use `-beta.N` (and `-rc.N` before a stable release when useful).
- The Android `versionCode` always increases across all channels; beta builds share the stable release's `versionCode`
  numbering but use another application id, so they never compete.
- Nightly versions sort below every real release (`0.0.0-…`) on purpose, so nothing mistakes a nightly for a release.
  The build metadata after `+` is the commit.

## Signing

Stable and beta APKs are signed with the maintainer-held **project release-signing key**; a `SHA256SUMS` file is
published with each release.
Custody, fingerprints and verification steps are in [signing.md](signing.md); the general process is in
[release-process.md](release-process.md). Nightly artefacts are **never** signed with the project key: they are
unsigned or debug-signed and only checksummed in the workflow run.

Contributors sign their own builds with their own keys ([DEVELOPMENT.md](../DEVELOPMENT.md#signing-your-own-builds)).

## Side-by-side installs (Android)

Different application ids let channels coexist on one phone:

- `app.cloudbridge.android` (stable), `app.cloudbridge.android.beta` (beta), `app.cloudbridge.android.debug` (your
  debug builds), and later `app.cloudbridge.android.nightly`.
- Each install pairs separately with its own token and keys, and keeps its own cache and backup queue. Do not enable
  camera backup in two installs at the same time against the same hub: each installed app uploads its own copy; the
  Mac imports an identical file only once (import ledger).
- The Hidden album is only in the release and beta build types, never in debug builds.

## Hub images

Self-hosters build stable and beta hubs locally from the tag (`docker compose build`). **No hub image is published
yet.** The nightly workflow pushes an image to GHCR only when the repository variable `PUBLISH_NIGHTLY_IMAGE` is
`true`. The maintainers enable it once the image's licence obligations are met: a published image conveys the Debian
base packages and numpy's bundled libgfortran, which need a corresponding-source offer and these notices alongside
the image ([THIRD_PARTY_NOTICES.md](../THIRD_PARTY_NOTICES.md), items R2 and R4).

When it is published, the nightly image is for testing only; never point a phone with real data at a nightly hub.
Use a separate data directory, CA and pairing for
any nightly or beta hub.

Run the nightly image through `deploy/compose.yaml` (set `CB_IMAGE` to the nightly image in `.env` and start it with
`docker compose up -d --no-build`), not with a plain `docker run -p`. Inside a container the hub listens on all
addresses of the container, so the host publish address decides the exposure: a plain `docker run -p 8640:8640` publishes it on every host interface, while the compose file
publishes only your private `CB_LAN_IP`, which `check-host.sh --preflight` and `doctor` check. Outside a container
the hub itself refuses public and wildcard listen addresses.

## Upgrade and rollback

- **Upgrade (stable → newer stable):** back up (`backup-create` or `backup-db`), run `preflight` with the new image, tag
  the old image `previous`, `docker compose up -d`. Phones and the Mac keep their pairing.
- **Stable → beta:** use a **separate** hub (own data directory and CA) or accept that rolling back may need the
  pre-migration backup. Install the beta app next to the stable app.
- **Rollback (hub):** schema changes are additive, so an older hub opens a newer database; retag `previous` and
  `docker compose up -d --no-build`. Read the release notes: some releases require a setting to be reverted first. If
  data was damaged, restore the automatic `pre-migrate-…db` copy or an encrypted backup.
- **Rollback (Android):** Android does not allow installing a lower `versionCode` over a higher one. Uninstall (local data
  and pairing are deleted), install the older APK, and pair again.
