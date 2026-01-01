# Release signing

CloudBridge releases are signed with a **project release key** held by the project maintainer. It is a dedicated
identity created only for this project: no personal or company key is ever used, and no private key is ever stored in
this repository, in CI secrets of forks, or in issue trackers.

| Item | Value |
|---|---|
| Key type | RSA 4096, PKCS12 keystore, alias `cloudbridge-release` |
| Signature schemes | APK Signature Scheme v2 + v3 (v1 not needed: minSdk 29) |
| Certificate SHA-256 | `BE:13:07:80:18:B1:C7:D9:9C:D3:E8:4D:BD:AF:2F:84:F4:50:B1:2C:31:09:E9:9B:B3:93:63:8E:58:EE:63:12` |
| Certificate SHA-256 (as apksigner prints it) | `be13078018b1c7d99cd3e84dbdaf2f84f450b12c3109e99bb393638e58ee6312` |
| Certificate subject | `CN=CloudBridge Release Signing, OU=Releases, O=CloudBridge Project` |
| Certificate algorithm | RSA 4096, sha256WithRSA |
| Certificate validity | 2026-11-29 to 2056-11-21 |
| Holder | Project maintainer (see GOVERNANCE.md) |

Verify any official APK before installing it:

```sh
apksigner verify --print-certs CloudBridge-0.4.1.apk
shasum -a 256 -c SHA256SUMS                                  # matches the checksums in the GitHub release
```

In the `apksigner` output, the line `Signer #1 certificate SHA-256 digest:` must show exactly
`be13078018b1c7d99cd3e84dbdaf2f84f450b12c3109e99bb393638e58ee6312`. apksigner prints the digest in lowercase without
colons; it is the same value as the colon-separated fingerprint in the table above. Any other value means the APK was
not signed with the project release key: do not install it.

## Building and signing your own version (contributors)

You never need the project key. Debug builds are signed with the Android SDK's debug key automatically:

```sh
cd android && ./gradlew assembleDebug
```

For your own release builds create your own key (any name, never commit it) and point Gradle to it through a
properties file outside the repository; see DEVELOPMENT.md ("Signing your own build"). An APK signed with your key
installs side by side only if you also change the `applicationId`; Android refuses to update an app signed with a
different key, which protects users of the official builds.

## Creating the project key (maintainer, once)

```sh
tools/release-key/create-release-key.sh        # keytool prompts for the passphrase; nothing is echoed
```

The script writes to `~/.cloudbridge-release-signing/` (mode 700), refuses to run inside a Git working tree and prints
the public certificate fingerprint, which is then published in the table above and in every release note.

## Storage

- **Primary:** the PKCS12 file on the maintainer's release machine, full-disk encryption on, mode 600, never synced
  by a cloud-drive client.
- **Passphrase:** a long random passphrase stored only in the maintainer's password manager.
- **Signing happens locally** on the release machine. CI builds unsigned release APKs; the maintainer downloads,
  verifies (reproducible build hash where available) and signs. The key is never uploaded to CI.

## Encrypted backup and recovery

Make two encrypted backups before the first signed release and after any rotation:

```sh
age -p -o cloudbridge-release.p12.age ~/.cloudbridge-release-signing/cloudbridge-release.p12   # passphrase-encrypted
```

(or `gpg --symmetric --cipher-algo AES256`). Store the two copies on separate offline media in separate physical
locations. Keep the backup passphrase in the password manager, distinct from the keystore passphrase.

**Recovery test** once a year: decrypt a backup on an offline machine, run
`keytool -list -storetype PKCS12 -keystore <file>` and compare the fingerprint, then delete the decrypted copy.

Losing the key without a backup means official builds can no longer update existing installations (users would have
to uninstall). That is why the backups and the yearly test are mandatory.

## Access

- One holder: the project maintainer. A second trusted maintainer may hold a sealed backup copy (and the backup
  passphrase in their own password manager) for continuity; record who holds what in a private maintainer note, not
  here.
- Every signing event is recorded in the release notes: version, APK SHA-256, certificate SHA-256, date.

## Rotation and compromise

- **Planned rotation** uses APK Signature Scheme v3 key rotation, so existing installs keep updating:
  ```sh
  apksigner rotate --out lineage.bin \
    --old-signer --ks old.p12 --ks-key-alias cloudbridge-release \
    --new-signer --ks new.p12 --ks-key-alias cloudbridge-release-2
  apksigner sign --ks new.p12 --next-signer ... --lineage lineage.bin app-release-unsigned.apk
  ```
  Publish the new fingerprint and the lineage in the release notes.
- **Suspected compromise:** stop signing, rotate immediately as above, publish a security advisory (SECURITY.md) with
  the old and new fingerprints, and revoke any distribution-store credentials that used the old key.
