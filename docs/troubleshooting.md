# Troubleshooting

Start with the hub's own check, which makes no network request and writes nothing:

```sh
docker compose exec cloudbridge-hub cloudbridge-hub doctor      # exit 0 ok, 1 warnings, 2 failures; --json available
docker compose exec cloudbridge-hub cloudbridge-hub status
docker compose logs --tail 100 cloudbridge-hub                  # JSON audit lines, no file names or tokens
```

When you ask for help, share the `doctor` output and the error codes you see, never tokens, pairing links with codes,
real file names, photos or locations.

## Hub

| Symptom | Likely cause | What to do |
|---|---|---|
| `serve` exits with status 2 at start | TLS not initialised | Run `docker compose --profile init run --rm cloudbridge-init-tls` once |
| `doctor` FAIL "exposure" | `CB_PUBLIC_HOST`/`CB_LAN_IP` is public, a wildcard or unset | Use a private address or private DNS name; re-run `./check-host.sh --preflight` |
| `doctor` FAIL "permissions" | Data directory not 0700 or not owned by the container user | `sudo chown -R 1000:1000 <data>` and `chmod 700 <data>` (or match `CB_UID`/`CB_GID`) |
| `doctor` FAIL "CA key inside the data volume" | The CA key directory is inside the data path | Move it out, set `CB_CA_OFFLINE_PATH`, keep an encrypted offline copy |
| `doctor` WARN `backup_key` / backups | No `CB_BACKUP_RECIPIENT`, or no recent backup | Run `backup-keygen`, set the recipient, schedule `backup-create` |
| "could not find an available, non-overlapping IPv4 address pool" | Docker has no free network pool | Add `compose.override.yaml` with `network_mode: bridge` |
| `pip` hash mismatch during `docker compose build` | Platform wheel differs from the lock (seen first on amd64) | Do not disable hash checking; open an issue with platform and package |
| Hub refuses to start after an upgrade, "pre-migration backup failed" | Not enough disk for the automatic backup | Free space, or take your own backup and set `CB_PREMIGRATION_BACKUP=false` for that start |
| Container killed, out of memory | Memory limit too low for your library | Raise `mem_limit` and `memswap_limit` together (keep them equal) |

## Phone

| Symptom | Likely cause | What to do |
|---|---|---|
| Pairing fails with a fingerprint mismatch | Wrong hub, a different CA, or interception | Stop. Compare the fingerprint printed by `pair` on the hub host. Never accept a mismatch |
| Pairing code rejected | Code used or older than 120 s | Run `pair` again |
| Photos are blocked or unavailable (hub answers `423 visibility_expired`) | No fresh hidden-set sweep: Mac offline, connector stopped, or the hub restarted | Start the Mac connector; browsing resumes after its next full sweep. Backup keeps working |
| Previews show "Mac offline: thumbnail shown" (`503`) | Connector offline and the item is not cached | Start the Mac; or wait for the cache to fill |
| Backup stopped: "the hub no longer accepts this phone" | Token revoked or hub data reset | Settings → Pair again |
| Backup waits "for your Mac to import" | Uploads reached the hub; the Mac is offline | Start the Mac connector |
| Backups are slow to start in the background | Battery optimisation (common on some vendors) | Allow unrestricted battery use for CloudBridge; keep Wi-Fi/charging constraints in mind |
| Hidden album says "Pair this phone again" | Paired before the album key existed, a new biometric was enrolled, or no strong biometric at pairing | Enrol a strong biometric, unpair, pair again, revoke the old client on the hub |
| Hidden album unavailable | Not enabled on the hub, Mac scope `off`, debug build, or Android 10 | Check `CB_PRIVATE_GALLERY_ENABLED` and `CB_PRIVATE_SCOPE` in `.env`, `private-gallery status` on the Mac, use the release or beta build |
| Stays on the VPN at home | The VPN client does not allow bypass | Expected; traffic still uses the pinned TLS. Check the VPN's split-tunnel options |
| Calendar/Contacts/Reminders tile missing | Module not enabled on the hub or not opted in on the Mac, or permission denied in macOS | `CB_MODULES_ENABLED` on the hub, `module enable <id>` on the Mac, System Settings → Privacy & Security |

## Mac connector

| Symptom | Likely cause | What to do |
|---|---|---|
| macOS asks for Photos access after every rebuild | Ad-hoc signature changes per build | Build with a local self-signed identity (`CLOUDBRIDGE_SIGN_ID`) |
| "App is damaged" / cannot be opened | Quarantine on a downloaded, non-notarised app | Verify the checksum, then **Open Anyway** in Privacy & Security |
| Connector shows offline on the hub | Not running, wrong hub address, or network path blocked | `cloudbridge-connector status`; check the LaunchAgent is loaded; check the VPN when away |
| Thumbnails missing for some items | iCloud-optimised originals not downloaded yet, or PhotoKit errors | Leave the Mac on and connected; errors are logged as short categories |
| Imports refused | The local change journal cannot be opened | Check free disk and permissions of the connector's Application Support folder |

## Getting more help

Search existing issues and Discussions, then open a *Bug report* with the template. Security problems go to
[SECURITY.md](../SECURITY.md), never to public issues.
