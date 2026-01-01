# Developer Quick Start

Goal: a working development setup in minutes. The synthetic development environment (`make dev-up`) needs **no
Apple account, no Mac, no special hardware and no access to any private infrastructure: just Docker on Linux or
macOS.** You run a development hub and a mock connector that serves a synthetic library, pair the Android debug build
with it, and run the test suites. The full reference is [deploy/dev/README.md](../deploy/dev/README.md).

## 1. Clone

```sh
git clone https://github.com/ft-dev-org/cloudbridge-oss.git cloudbridge
cd cloudbridge
```

You need Docker with the Compose plugin and `make` (or run the `docker compose` commands from
[deploy/dev/README.md](../deploy/dev/README.md) directly). For the app: JDK 17 and the Android SDK (platform 35), and
`adb`. For the connector tests only: a Mac with the Xcode command-line tools (optional).

## 2. Start the development hub and the mock connector

```sh
make dev-up       # build the hub image, start the hub and the mock connector
make dev-status   # containers and `cloudbridge-hub status`
make dev-logs     # follow the mock connector
```

This starts:

- a hub on loopback only, at `https://127.0.0.1:${CB_DEV_PORT:-18650}`, with its own throwaway CA;
- a one-shot `pair-connector` service that runs the hub's existing `cloudbridge-hub pair --role connector` command
  against this stack's own data volume (the hub has no development mode or special pairing path);
- `tools/devenv/mock_connector.py`, which pairs with that one-time code and answers like a Mac would (index,
  thumbnails, preview and original fetches, backup imports, module refreshes, the Hidden album relay);
- a synthetic library generated from a seed by `tools/devenv/synthetic_dataset.py`: generated images with synthetic
  EXIF, albums and smart albums, a small hidden set, and synthetic calendar, reminder and contact entries.

Nothing in it comes from a real library. `make dev-down` stops it and keeps its data; `make dev-reset` deletes all of
its volumes (new CA, every client pairs again).

## 3. Pair the Android debug build

```sh
cd android
echo "sdk.dir=/path/to/Android/sdk" > local.properties
./gradlew installDebug
adb reverse tcp:18650 tcp:18650   # the phone or emulator reaches the dev hub at 127.0.0.1:18650
cd .. && make dev-pair-android    # prints a QR code and a cloudbridge://pair?... link
```

Scan the QR code in the app (or paste the link) and confirm the fingerprint. The code works once and expires after
120 seconds; run `make dev-pair-android` again if it expires. If you change `CB_DEV_PORT`, use the same port in
`adb reverse`.

## 4. Run the test suites

| Suite | Command | Needs |
|---|---|---|
| Hub (whole suite, includes the dev environment tests) | `make test-hub` | Docker |
| Dataset generator and mock connector | `make test-connector` | Docker |
| Android unit tests | `make test-android` | JDK 17, Android SDK (x86_64 Linux, macOS or Android Studio) |
| Mac connector | `swift test --package-path bridge` | macOS (optional) |

All suites use generated data only. See [testing.md](testing.md).

## Limitations of the development environment

- **No videos, Live Photos or place names.** Every synthetic asset is an image, the mock does not serve Live Photo or
  edited versions, and no offline place-name data is mounted.
- **Only full hidden-set sweeps are simulated**, not the incremental change deltas a real Mac sends.
- **The Hidden album needs the beta build.** The debug build type contains no Hidden album code; build the beta type
  (see [deploy/dev/README.md](../deploy/dev/README.md)) on a phone with a strong biometric enrolled.

## 5. Next steps

- Pick an issue labelled `good first issue` or `difficulty: beginner`.
- Read [CONTRIBUTING.md](../CONTRIBUTING.md) (DCO sign-off, review rules) and [docs/sdk/](sdk/README.md) if you want to
  build a module.
