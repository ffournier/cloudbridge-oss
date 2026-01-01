# Install the Mac connector

The connector runs on the Mac that holds your Photos library, in your logged-in user session. It only dials out to
the hub. Requirements: macOS 14 or later and the Xcode command-line tools (Swift 5.9 or later). No Apple ID is ever
requested, and no paid Apple Developer membership is needed.

## Build

Option A, build and run on this Mac:

```sh
bridge/scripts/build-connector-app.sh                     # builds "CloudBridge Connector.app"
bridge/scripts/build-connector-app.sh --install-login-item   # same, plus a per-user LaunchAgent
```

The script prints where it placed the app (set `CLOUDBRIDGE_BUILD_DIR` to choose). Without a code-signing identity the
app is signed ad hoc and macOS asks for Photos access again after every rebuild; set `CLOUDBRIDGE_SIGN_ID` to the name
of a local, self-signed code-signing identity from Keychain Access to keep the permission.

Option B, a distributable ad-hoc signed zip:

```sh
deploy/macos/package-connector.sh      # -> dist/connector/CloudBridge-Connector-<ver>-macos-<arch>-adhoc.zip + .sha256
shasum -a 256 -c dist/connector/CloudBridge-Connector-*.zip.sha256
```

Unzip and move the app to `/Applications`. A zip you downloaded is quarantined: on macOS 15 and later open it once,
then use **System Settings → Privacy & Security → Open Anyway**; on macOS 14, Control-click → **Open**. Only do this
for builds whose checksum you verified.

## Pair and start

```sh
# on the hub host
docker compose exec cloudbridge-hub cloudbridge-hub pair --role connector --name "Mac"

# on the Mac, with the link the hub printed
APP="/Applications/CloudBridge Connector.app"     # or the build location
"$APP/Contents/MacOS/cloudbridge-connector" pair 'cloudbridge://pair?v=1&host=192.0.2.10&…' --name "Mac"
open "$APP"
```

Grant access to Photos when macOS asks. The first run indexes the library and generates thumbnails, which takes a while
for large libraries.

## Useful commands

| Command | What it does |
|---|---|
| `cloudbridge-connector status` | Pairing state and hub address |
| `cloudbridge-connector module list` | Which read-only modules are enabled on this Mac |
| `cloudbridge-connector module enable calendar` (`contacts`, `reminders`) | Opt a module in; macOS asks for permission. The hub must also enable it |
| `cloudbridge-connector module disable <id>` | Opt out; the hub copy is cleared within seconds |
| `cloudbridge-connector module calendar include-notes on\|off` | Include event notes (off by default) |
| `cloudbridge-connector module calendar exclude "<calendar title>"` | Never share that calendar |
| `cloudbridge-connector private-gallery status` | Hidden album scope on this Mac (`off` by default) |
| `cloudbridge-connector private-gallery scope synthetic` | Allow only CloudBridge-generated test images in the Hidden album |
| `cloudbridge-connector write-back status` | Shows that write-back is disabled (it cannot be enabled in this release) |
| `cloudbridge-connector unpair` | Forget the token and the pinned CA |

Scope `all` for the Hidden album exposes your real hidden photos to your paired phone. It needs an explicit
acknowledgement flag; read the section "Hidden album (optional)" in [architecture.md](../architecture.md) and the
[threat model](../threat-model.md) first.

## Running more than one connector

`build-connector-app.sh --instance NAME` builds a separate app with its own bundle id, Keychain item, settings and
LaunchAgent. Use this for a test instance paired with a development hub, so it can never touch your main pairing.

## Permissions and privacy

- Photos (read, and add for camera-backup imports); Calendars, Reminders and Contacts only after you enable those
  modules. Every usage description is in the app's Info.plist.
- Camera backups are imported into an album named "CloudBridge Imports", which the connector creates in your library
  on the first import.
- The token is kept in the Keychain. The connector never touches the Photos database files directly. Its serving and
  sync path never modifies, hides or deletes existing items; the only write is the backup import. The opt-in developer
  commands `cloudbridge-connector privacy-test …` create and hide only synthetic test assets in a dedicated test album
  and never touch other items.
