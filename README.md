# CloudBridge

[![CI](https://github.com/ft-dev-org/cloudbridge-oss/actions/workflows/ci.yml/badge.svg)](https://github.com/ft-dev-org/cloudbridge-oss/actions/workflows/ci.yml)
[![Licence: AGPL-3.0-only](https://img.shields.io/badge/licence-AGPL--3.0--only-blue.svg)](LICENSE)

Your Apple Photos library, and optionally your calendars, contacts and reminders, on an Android phone. Everything is
served from a small hub on your own network. No Apple ID on the phone, and CloudBridge adds no cloud service; remote
access goes through your own VPN.

## What it is

CloudBridge has three parts that you run yourself:

- **A Mac connector** (Swift) runs in your macOS user session. It reads your Photos library through Apple's documented
  PhotoKit framework, and, only if you turn them on, your calendars, reminders and contacts through EventKit and
  Contacts.framework. It never asks for an Apple ID, never reads the Photos database files directly, and uses no
  private Apple APIs.
- **A hub** (Python, FastAPI, SQLite) runs in Docker on a Linux machine on your network. It keeps an index,
  thumbnails and bounded caches, and it is the only endpoint the phone and the Mac talk to.
- **An Android app** (Kotlin, Jetpack Compose) browses the library, backs your camera roll up into Apple Photos, and
  shows the optional modules. It is designed for foldables and large screens as well as ordinary phones.

All traffic is HTTPS, pinned to a private certificate authority that your hub creates during setup. Nothing is sent
to the project or any third party: there is no telemetry, analytics or crash reporting.

## Who it is for

- People who keep their photos in Apple Photos on a Mac and carry an Android phone, often alongside an iPhone or iPad.
- Self-hosters who already run Docker at home and want their data to stay on their own hardware.
- Contributors interested in privacy-preserving sync, foldable UX on Android, or documented Apple frameworks.

CloudBridge is not an iCloud client. It works with the Photos library on your Mac, not with iCloud.com.

## Features in 0.4.1

**Photos**

- Paged grid with month headers, a timeline scrubber and a year/month picker. Filters for favourites, videos,
  screenshots, selfies, RAW, Live Photos and recent items.
- Albums, folders, shared albums and Apple's smart albums, with the folder hierarchy kept.
- Zoomable viewer with an info panel (camera, lens, exposure, place names as text), Live Photos, video playback, and
  multi-select.
- Metadata search (dates, places, camera details the hub knows about). Offline place names are optional: the hub
  operator installs the GeoNames data files.
- Sharing of originals, with an option to strip location data first.

**Camera backup into Apple Photos**

- The phone uploads new photos and videos, or everything already on it if you choose, in resumable, hash-verified
  chunks. The hub verifies each file, the Mac imports it through PhotoKit, and the upload counts as done only after
  the new asset has been found again in the library. A file this phone has already uploaded is not sent again.
  Imported files are added to an album named "CloudBridge Imports" that the connector creates in your library.

**Editing on the phone (save as copy)**

- Crop, straighten, rotate, adjustments (exposure, contrast, highlights, shadows, colour and more) and built-in
  filters for photos; trim, rotate and mute for videos.
- The result is saved as a **new file on the phone**. The original and your Apple Photos library are never modified.

**Hidden photos stay hidden**

- Photos in Apple's Hidden album are never indexed. When you hide a photo on any Apple device, the hub deletes
  everything derived from it once the Mac reports the change, and the phone purges its cached copies.
- If the hub cannot confirm the hidden set within the configured window, photo browsing stops until it can (backup
  keeps working). See [Limitations](#limitations).

**Hidden album (optional, off by default)**

- When the hub operator and the Mac both enable it, the release and beta builds of the app can open the Hidden album
  with a strong biometric (fingerprint or class-3 face unlock, never the PIN; Android 11 or later). Content is relayed
  live from the Mac and is never written to disk on the hub or the phone. Screenshots and screen recording are blocked while it is open.

**Calendar, Contacts and Reminders (optional, off by default, read-only)**

- Each module must be enabled on the hub and opted into on the Mac. The phone shows them read-only. Contact photos
  are not shared, and calendar notes are excluded unless you include them.

**Networking and self-hosting**

- The phone and the Mac pick the direct LAN path at home and your VPN away from home, automatically, with identical
  certificate checks on every path.
- `doctor`, `preflight` and a host check script catch unsafe exposure and misconfiguration. Encrypted backups use a
  public key, so the hub can write backups it cannot read. Local metrics are printed on demand and never sent anywhere.
- The Mac connector can be packaged and ad-hoc signed without a paid Apple Developer membership.

### Not included in this release

- **Write-back to Apple Photos** (favourites, albums, edits applied to the library) is disabled in every component:
  there is no setting to turn it on, and the app and connector fix it off at build time. The camera-backup import
  (into the "CloudBridge Imports" album) is the only change CloudBridge makes to your library.
- **Local AI** (semantic search, duplicates) is not part of this source release; see [ROADMAP.md](ROADMAP.md).
- Drive, Notes and Mail are not implemented.

## Quick start

You need a Linux host with Docker Engine and the Compose plugin, a Mac with macOS 14 or later, and an Android phone
with Android 10 or later.

```sh
git clone https://github.com/ft-dev-org/cloudbridge-oss.git cloudbridge
cd cloudbridge/deploy
cp cloudbridge.env.example .env          # set CB_LAN_IP, CB_DATA_PATH, CB_CA_OFFLINE_PATH
sudo install -d -m 700 -o 1000 -g 1000 /srv/cloudbridge/data /srv/cloudbridge/ca-offline
./check-host.sh --preflight
docker compose build
docker compose --profile init run --rm cloudbridge-init-tls
docker compose up -d
docker compose exec cloudbridge-hub cloudbridge-hub doctor
docker compose exec cloudbridge-hub cloudbridge-hub pair --role connector --name "Mac"
```

Then build and pair the Mac connector, and build and pair the Android app:

- [Hub with Docker (arm64 and amd64)](docs/install/hub-docker.md)
- [Mac connector](docs/install/macos-connector.md)
- [Android app](docs/install/android.md)

Each release attaches a signed Android APK; verify its signature as described in [docs/signing.md](docs/signing.md).
The hub and the Mac connector are built from source, and no container images are published yet. Nightly CI keeps
unsigned test APKs as workflow artifacts ([docs/release-channels.md](docs/release-channels.md)).
Contributors can start with the [developer quick start](docs/quickstart.md), which needs no Apple device.

## Architecture summary

```mermaid
flowchart LR
  A[Android app<br/>role: device] -- HTTPS, pinned private CA --> H[Hub<br/>FastAPI + SQLite in Docker]
  M[Mac connector<br/>role: connector] -- HTTPS, pinned private CA<br/>dials out only --> H
  M -. PhotoKit / EventKit / Contacts .-> L[(Apple data on the Mac)]
```

The phone and the Mac never talk to each other directly. The Mac only dials out; it opens no port. With
`deploy/compose.yaml`, the hub is published only on the private LAN address you configure. Details:
[docs/architecture.md](docs/architecture.md). Module interfaces: [docs/modules.md](docs/modules.md).

| Path | Component | Language |
|---|---|---|
| `hub/` | Hub server and admin CLI | Python 3.12, FastAPI, SQLite |
| `deploy/` | Generic, `.env`-driven Compose deployment and host checks | YAML, shell |
| `android/` | Android app | Kotlin, Jetpack Compose |
| `bridge/` | Mac connector | Swift, PhotoKit, EventKit, Contacts, Network.framework |

## Security model

- **One private CA per installation**, with critical name constraints that limit it to your hub's own addresses and
  names. Its key stays in a separate offline directory and is never mounted into the running hub.
- **Pinning everywhere.** Every client pins that CA at pairing and trusts nothing else for the hub. There is no
  plaintext listener and no fallback.
- **Pairing** uses a single-use code valid for 120 seconds. Tokens are random, stored only as hashes on the hub,
  encrypted with a non-exportable Android Keystore key on the phone, kept in the Keychain on the Mac, and revocable.
- **Read-only toward Apple data.** The serving and sync path never writes to the Photos library except the camera
  backup import into the "CloudBridge Imports" album; write-back cannot be enabled in this release. The connector
  also has opt-in developer commands (`cloudbridge-connector privacy-test …`) that create and hide only synthetic test
  assets in a dedicated test album and never touch other items.
- **Deny by default.** Photo routes answer `423` until a fresh hidden-set sweep has been confirmed; relaxing the
  policy needs a biometric signature from the phone.
- **No content in logs.** Hub and connector logs never contain file names, locations, identifiers or tokens.
- **LAN first.** Run outside a container, the hub refuses public or wildcard listen addresses. In Docker, the host
  publish address decides the exposure: `deploy/compose.yaml` publishes only the private LAN address you configure,
  and `check-host.sh --preflight` and `doctor` check it. A plain `docker run -p` of the image publishes on all
  interfaces, so use the compose file. Use a VPN for remote access.

Read the [threat model](docs/threat-model.md) for the guarantees and their limits, and [SECURITY.md](SECURITY.md) to
report a vulnerability privately.

## Limitations

- **Detection window for hidden photos.** A photo hidden on another Apple device is detected only after your Mac
  receives the change. Until then it may remain visible for up to your policy window (15 minutes by default; 24 hours
  or 7 days if you relax it).
- **The Mac must be on** to fetch previews and originals that the hub has not cached, to import backups and to confirm
  the hidden set. Uploading backups to the hub keeps working while it is off.
- **One hub, one library.** A hub serves the library of the Mac connector paired with it.
- **amd64 hubs are not yet verified on native hardware.** The hub image builds for linux/amd64 from hash-pinned
  wheels. Under QEMU emulation 647 of 653 hub tests pass; the other 6 are latency benchmarks and heartbeat-window
  tests that the roughly 15x slower emulation exceeds. CI runs a non-blocking native amd64 job. Please report results
  from real amd64 hosts.
- **Hidden album requirements.** Off by default: it must be turned on on the hub and on the Mac. It is in the release
  and beta builds of the app only (never in debug builds) and needs Android 11 or later and an enrolled strong
  (class-3) biometric.
- **Developer environment** (`make dev-up`): synthetic data only; no videos, Live Photos or place names; only full
  hidden-set sweeps are simulated, not incremental changes; testing the Hidden album needs the beta build.
- **Mac connector permissions.** An ad-hoc signed connector asks for Photos permission again after each rebuild.
- **Version numbers.** In this release the Mac connector still reports its own version as `0.3.0`.
- **Public Beta.** Several features are covered mainly by automated tests and limited device testing. Expect rough
  edges and report them.

## Project status

**Public Beta (0.4.x).** The wire contract is `/api/v1`; we aim to keep changes within it backward-compatible, and a
formal stability and deprecation policy comes with 1.0. See [CHANGELOG.md](CHANGELOG.md) for what changed and
[ROADMAP.md](ROADMAP.md) for direction and open areas. "CloudBridge" is a working name and may change before 1.0,
pending a trademark review.

## Links

- [Contributing](CONTRIBUTING.md) and [development setup](DEVELOPMENT.md)
- [Governance](GOVERNANCE.md) and [Code of Conduct](CODE_OF_CONDUCT.md)
- [Security policy](SECURITY.md) and [threat model](docs/threat-model.md)
- [Architecture](docs/architecture.md), [modules](docs/modules.md), [API summary](docs/api.md)
- [Testing with synthetic data](docs/testing.md), [troubleshooting](docs/troubleshooting.md)
- [Developer quick start](docs/quickstart.md) and [Module SDK](docs/sdk/README.md)
- [Release process](docs/release-process.md) and [release channels](docs/release-channels.md)
- [Third-party notices](THIRD_PARTY_NOTICES.md) (also in the app: Settings › About › Open-source licences)
- [Feature voting](docs/community/feature-voting.md) and [contributor recognition](docs/community/recognition.md)

## Licence

CloudBridge is licensed under the GNU Affero General Public License v3.0 only (`AGPL-3.0-only`): see
[LICENSE](LICENSE) and [NOTICE](NOTICE). If you run a modified hub and let others use it over a network, section 13
requires you to offer them the source of your version.

CloudBridge is not affiliated with or endorsed by Apple or Google. Apple, iCloud, Photos and macOS are trademarks of
Apple Inc. Android is a trademark of Google LLC.
