# CloudBridge contributor dev environment

A hub that serves a fully **synthetic** library to the Android app. You don't need a Mac, an Apple device or a
CloudBridge server. The macOS connector is replaced by a mock (`tools/devenv/mock_connector.py`) that speaks the same
protocol (`docs/api-reference.md`) and serves data generated from a seed (`tools/devenv/synthetic_dataset.py`).

**Dev only.** This stack is not hardened for real data and must never be published beyond loopback.

## Prerequisites

- Docker Engine with Compose v2 (`docker compose version`).
- `make` (or run the `docker compose` commands shown below directly).
- For the app: Android Studio or JDK 17 plus the Android SDK (`docs/install/android.md`), and `adb`.

## Start, stop, reset

```sh
make dev-up      # build the hub image, start hub + mock connector
make dev-logs    # follow the mock connector (Ctrl-C to stop following)
make dev-status  # containers + `cloudbridge-hub status`
make dev-down    # stop; volumes are kept (same CA, data and pairings next time)
make dev-reset   # stop and delete all volumes: fresh CA, empty hub, every client must pair again
```

Without make:

```sh
docker compose -f deploy/dev/compose.yaml -p cloudbridge-dev up -d --build
docker compose -f deploy/dev/compose.yaml -p cloudbridge-dev logs -f mock-connector
docker compose -f deploy/dev/compose.yaml -p cloudbridge-dev down -v      # reset
```

On a healthy start the mock connector logs:

```
mock-connector: paired as connector (client 1a2b3c4d...)
mock-connector: bootstrap: {"sweep_verified": true, "tombstones": 6, "indexed": 500, "thumbs": 500, "modules": {"calendar": true, "contacts": true, "reminders": true}}
mock-connector: serving jobs (long poll)
```

The hub listens on `https://127.0.0.1:18650`, on loopback only.

## Settings (environment variables)

| Variable | Default | Meaning |
|---|---|---|
| `CB_DEV_PORT` | `18650` | Host port (loopback). It is also the hub's own port and the `port=` in pairing URIs |
| `CB_DEV_PHOTOS` | `500` | Synthetic photos, up to 50000 (paging tests) |
| `CB_DEV_HIDDEN` | `6` | Synthetic hidden items (Hidden album) |
| `CB_DEV_SEED` | `1` | Dataset seed. The same seed always gives the same library |
| `CB_DEV_PUBLIC_HOST` | `127.0.0.1` | `host=` in pairing URIs and the certificate's IP SAN. Changing it needs `make dev-reset` (new CA) |
| `CB_DEV_IMAGE` | `cloudbridge-hub-devenv:local` | Tag of the locally built hub image |

Example: `CB_DEV_PHOTOS=20000 make dev-up`. The first 500 photos of a seed are the same at every size, so growing the
library only adds photos. Thumbnails are made in pure Python, at about 20–50 per second, so 50000 photos take a while
to get thumbnails. The grid shows the index straight away, and the thumbnails fill in as they are uploaded.

## Pair the Android app

1. Build and install the debug app (`docs/install/android.md`): `cd android && ./gradlew installDebug`.
2. Forward the hub port to the phone or emulator: `adb reverse tcp:18650 tcp:18650`.
   On the phone, `127.0.0.1:18650` now reaches the dev hub over USB or the emulator bridge. The app accepts loopback
   as a private host, and the hub's certificate always carries `127.0.0.1`.
3. `make dev-pair-android` prints a QR code and a `cloudbridge://pair?v=1&host=127.0.0.1&port=18650&code=…&ca=…`
   URI. In the app, scan the QR code or paste the URI. The code works once and expires after 120 s, so run the target
   again if it expires.

The `ca=` value pins this stack's own CA. After `make dev-reset` the CA changes, so the app must pair again.

**Hidden album.** The debug build type contains no Hidden album code (`android/app/build.gradle.kts`,
`hiddenAlbumBuildTypes`). To test it, build the beta type debug-signed:
`./gradlew assembleBeta -Pcloudbridge.allowDebugSignedBeta=true`. It needs a phone with a strong biometric enrolled
(`docs/api-reference.md`, section 5a). The dev hub runs the Private gallery with scope `synthetic`, so the hub relays only items
that the connector flags as synthetic, and the mock serves only its generated hidden items.

## What the synthetic library contains

- **Photos.** By default 500 JPEG images: gradients, shapes and the text "SYNTHETIC #n". They are dated over six years
  up to 2026-11-01 and come in landscape, portrait, square, panorama and screenshot shapes. About 8% are favourites,
  and some are selfies, portraits or HDR. Some have made-up EXIF data (camera "CloudBridge Synthetic Camera") and
  coordinates.
- **Albums.** Four albums and a folder with two albums inside it. There are also six smart albums: Favorites, Recently
  Added, Screenshots, Selfies, Panoramas and Portrait.
- **Hidden items.** By default 6, each with a red diagonal band and the word HIDDEN. Their ordinary ids reach the hub
  only in the visibility sweep, as tombstones, and never in the index. They are reachable only through the Hidden album
  relay, under their private ids.
- **Calendar.** Three calendars. There is a weekly "Team sync (synthetic)", about 60 one-off events and 10 all-day
  holidays, all within −90 to +365 days of today.
- **Reminders.** Three lists with 45 reminders, some of them completed.
- **Contacts.** 60 people and 1 organisation. They have neutral first names and obviously fake family names, e-mail
  addresses at `example.com`, phone numbers in `+1 555-01xx` and addresses on "Example Street".

No real photo, name, address, e-mail address, phone number, IP address or host name is used.

**What the mock answers:**
- preview and original requests (the device gets `202`, then `200`);
- device backups: an uploaded file becomes a new asset, and its original is the uploaded file;
- module refresh tasks;
- the Hidden album relay (list, thumbnail, preview, original byte ranges).

**Visibility.** The mock sweeps visibility at start, every 5 minutes, and whenever the hub asks. The hub's 423 gate
therefore opens a few seconds after start.

To inspect the dataset without Docker (standard library only):

```sh
python3 tools/devenv/synthetic_dataset.py --photos 500 summary
python3 tools/devenv/synthetic_dataset.py sample --out ./sample --count 4    # a few JPEGs to look at
```

## Run the mock connector outside Docker

Use this against any hub you are allowed to test with. The hub must be reachable at the given URL, and its
certificate must carry that address.

```sh
docker compose -f deploy/dev/compose.yaml -p cloudbridge-dev exec hub \
  cloudbridge-hub pair --role connector --name my-mock --no-qr          # prints the URI
python3 tools/devenv/mock_connector.py run --hub https://127.0.0.1:18650 \
  --pairing-uri 'cloudbridge://pair?...' --state ./mock-state
```

The URI can also come from `--pairing-file <file holding the pair output>` or from `CB_MOCK_PAIRING_URI`. The token is
saved in `./mock-state/connector.json` (mode 0600) and is never printed. `--once` bootstraps the library and exits.

## How the automatic pairing works, and why production is unaffected

The one-shot `pair-connector` service runs the hub's existing admin command, `cloudbridge-hub pair --role connector`.
It runs against this stack's own data volume, as an operator would with `docker exec`. It writes the one-time pairing
URI to the `devshare` volume. The mock reads the URI, fetches `GET /api/v1/ca`, checks that the CA's SHA-256 matches
the URI's `ca=`, and pairs.

- The hub has no code path, flag or route for any of this. The production compose file (`deploy/compose.yaml`)
  mounts neither `tools/devenv` nor these volumes.
- `hub/tests/test_devenv_mock_connector.py::test_dev_bootstrap_is_not_part_of_production` checks both. It also checks
  that the dev hub publishes on `127.0.0.1` only.

## Tests

```sh
make test-connector   # dataset generator + mock connector against an in-process hub
make test-hub         # the whole hub suite (includes the above)
make test-android     # Android unit tests (needs JDK 17 + Android SDK)
```

`test-hub` and `test-connector` build `hub/Dockerfile` as `cloudbridge-hub-test:local`. They install the hash-pinned
test requirements inside a throwaway container and mount the repository read-only.

`test-android` cannot run on ARM64 Linux, because Google's `aapt2` is x86_64-only there. Run it
on an x86_64 Linux host, on macOS or in Android Studio.

## Limitations

- **No videos.** A playable MP4/QuickTime file needs an encoder that this environment does not ship. Every synthetic
  asset is an image, so the Videos filter is empty.
- **No Live Photos or edited versions.** The mock does not report the `library` module. Requests for
  `version=current|original` and for `/live` therefore get the documented `503 connector_unsupported` (or `404
  not_live`).
- **No place names.** The offline GeoNames extract is not mounted, so `place` is null.
- **Thumbnails only.** The mock does not run the EXIF/detail backfill, so `file_size` stays null until an original has
  been fetched once.
- **Sweeps only.** PhotoKit change deltas (`/connector/visibility/delta`) are not simulated, only the authoritative
  sweeps.
- **Writes are not exercised.** Like the real connector, the mock never changes or deletes library data. Backups are
  "imported" into the mock's own state volume.
