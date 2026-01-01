# Install the Android app

No signed APK is published yet; you build the app from source. Requirements: JDK 17, Android SDK (platform 35,
build-tools 35.0.0), a phone with Android 10 (API 29) or later. The Hidden album needs Android 11 or later and an
enrolled strong biometric.

## Build

```sh
cd android
echo "sdk.dir=/path/to/Android/sdk" > local.properties      # git-ignored
./gradlew testDebugUnitTest assembleDebug                   # debug build
./gradlew assembleRelease                                   # release build (unsigned without your key)
```

| Build type | Application id | Hidden album | Signing |
|---|---|---|---|
| `debug` | `app.cloudbridge.android.debug` | Never included | Your SDK debug key |
| `release` | `app.cloudbridge.android` | Included (off until enabled on hub and Mac) | Unsigned unless `android/keystore.properties` points at **your own** key |
| `beta` | `app.cloudbridge.android.beta` | Included | Same as release |

To sign a release build with your own key, see [DEVELOPMENT.md](../../DEVELOPMENT.md#signing-your-own-builds). Official
release signing is described in [release-process.md](../release-process.md).

Install with `adb install app/build/outputs/apk/debug/app-debug.apk` (or the release APK). A build signed with a
different key cannot be installed over an existing install; uninstall first (this deletes local data and the pairing).

## Pair

1. On the hub host: `docker compose exec cloudbridge-hub cloudbridge-hub pair --role device --name "Phone"`.
2. In the app, scan the QR code, or paste the link, or enter host, port, code and fingerprint by hand.
3. Check the address, and confirm the last 8 characters of the CA fingerprint printed by the hub.

The app accepts private, loopback, link-local and carrier-grade NAT addresses, and names ending in `.lan`, `.local`,
`.home.arpa` or `.internal`, without extra questions. Any other address needs an explicit "advanced" confirmation.

For the Hidden album, enrol a fingerprint or class-3 face unlock **before** pairing: its key is created only at
pairing. If you enrol a new biometric later, Android invalidates the key and the album asks you to pair again.

## Camera backup

Open **Backup**, grant media access (and notifications), then choose what to back up: everything already on the phone,
only new items, or items from a date. Uploads continue while the Mac is off; the import into Apple Photos happens when
it is back. Battery optimisation on some devices delays background work; the Settings screen links to the relevant
system page.

## Away from home

Use a VPN that routes the hub's LAN address. The app switches between the direct path and the VPN automatically and
shows which one it uses. If the VPN does not allow apps to bypass it, the app stays on the VPN.

## Unpair

Settings → Unpair deletes the token, the local database, caches and scheduled work. Also revoke the client on the hub
(`cloudbridge-hub clients`, then `revoke <client_id>`).
