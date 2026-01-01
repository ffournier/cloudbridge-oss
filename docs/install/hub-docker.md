# Install the hub with Docker (linux/arm64 and linux/amd64)

The hub is one container. It must run on a Linux host on your own network and be published only on a **private**
address. The examples use `192.0.2.10` for the host address and `/srv/cloudbridge` for data; replace both.

## Requirements

- Linux with Docker Engine and the Compose plugin v2.20 or later.
- A fixed private address for the host (DHCP reservation or static), or an overlay-network address.
- Disk: thumbnails, caches and the phone backup queue are bounded by the limits in `deploy/cloudbridge.env.example`
  (about 260 GiB together by default) plus `CB_MIN_FREE_DISK_BYTES` (100 GiB) of headroom. Lower the limits for small
  disks.
- Recommended: the data directory on an encrypted filesystem (LUKS, an encrypted ZFS dataset).

### Architecture support

| Platform | Status |
|---|---|
| linux/arm64 (aarch64) | Verified by the project: dependency hashes installed and the full test suite run |
| linux/amd64 (x86_64) | The image builds for linux/amd64, with every dependency installed from hash-pinned wheels. Under QEMU emulation 647 of 653 hub tests pass; the other 6 are latency benchmarks and tests bound to the connector heartbeat window, which the roughly 15x slower emulation exceeds. Not yet verified on native hardware; CI runs a non-blocking native amd64 job. Please report results from real amd64 hosts |

The image is always built locally and natively (`docker compose build`). No release binaries or container images are
published yet ([release-channels.md](../release-channels.md#hub-images)). Build the image on the machine that runs it.

`pip` installs with `--require-hashes --no-deps --only-binary=:all:`. If installation fails with a hash mismatch, do
not disable the check: open an issue with the platform and the package name.

## 1. Configure

```sh
git clone https://github.com/ft-dev-org/cloudbridge-oss.git cloudbridge
cd cloudbridge/deploy
cp cloudbridge.env.example .env
$EDITOR .env
```

Required in `.env`:

| Variable | Example | Meaning |
|---|---|---|
| `CB_LAN_IP` | `192.0.2.10` | The only host address the hub is published on. Must be private (RFC 1918, 100.64.0.0/10, IPv6 ULA, loopback). `192.0.2.10` is a documentation address: use your own |
| `CB_DATA_PATH` | `/srv/cloudbridge/data` | Persistent data |
| `CB_CA_OFFLINE_PATH` | `/srv/cloudbridge/ca-offline` | CA key directory, mounted only by the one-shot TLS step. Must not be inside the data path |

Optional: `CB_PUBLIC_HOST` (a private DNS name such as `hub.home.arpa`), `CB_PORT` (default 8640), `CB_TLS_DNS_SANS`,
`CB_BACKUP_RECIPIENT`, `CB_MODULES_ENABLED` (for example `calendar,contacts,reminders`), limits. **Choose your
addresses and names before the first `init-tls`**: they become the CA's name constraints, and changing them later
means a new CA and re-pairing every client.

Create the directories, owned by the container user (uid/gid 1000 unless you change `CB_UID`/`CB_GID`):

```sh
sudo install -d -m 700 -o 1000 -g 1000 /srv/cloudbridge/data /srv/cloudbridge/ca-offline
```

## 2. Build, create the CA, start

```sh
./check-host.sh --preflight                                  # refuses public/wildcard addresses, CA dir inside data
docker compose build
docker compose --profile init run --rm cloudbridge-init-tls  # once: private CA + server certificate
docker compose up -d
./check-host.sh                                              # every published address must be private
docker compose exec cloudbridge-hub cloudbridge-hub doctor
curl --cacert /srv/cloudbridge/data/tls/ca.pem https://192.0.2.10:8640/healthz    # {"ok":true}
```

`init-tls` prints the CA fingerprint. **Back up the CA key directory** to encrypted offline storage: without it the
server certificate (825 days) cannot be renewed.

If `docker compose up` reports "could not find an available, non-overlapping IPv4 address pool", add a
`compose.override.yaml` with `services: {cloudbridge-hub: {network_mode: bridge}}`.

## 3. Pair clients

```sh
docker compose exec cloudbridge-hub cloudbridge-hub pair --role connector --name "Mac"
docker compose exec cloudbridge-hub cloudbridge-hub pair --role device --name "Phone"
```

Each prints a one-time code (valid 120 s), a `cloudbridge://pair?…` link and a QR code. Continue with
[macos-connector.md](macos-connector.md) and [android.md](android.md).

## Optional features

| Feature | Hub setting | Also needed |
|---|---|---|
| Calendar, Contacts, Reminders | `CB_MODULES_ENABLED=calendar,contacts,reminders` | Opt-in on the Mac (`cloudbridge-connector module enable <id>`) |
| Offline place names | Mount GeoNames files read-only and set `CB_PLACES_DIR` | Keep the CC BY 4.0 attribution (see NOTICE) |
| Hidden album | In `.env`: `CB_PRIVATE_GALLERY_ENABLED=true` and `CB_PRIVATE_SCOPE=synthetic` (test) or `all`, then `docker compose up -d` | Mac scope setting; phone paired with the release or beta build and a strong biometric |
| Encrypted backups | `CB_BACKUP_RECIPIENT=cbbk1:…` from `backup-keygen` | Secret key kept offline |

`deploy/compose.yaml` passes both Hidden album variables from `.env` and defaults them to off
(`CB_PRIVATE_GALLERY_ENABLED=false`, `CB_PRIVATE_SCOPE=off`); unset, empty or unknown values keep the feature off. Both
must be set for the routes to exist. Start with `synthetic` to try it with generated test images before considering
`all`.

## Operations

| Task | Command |
|---|---|
| Status | `docker compose exec cloudbridge-hub cloudbridge-hub status` |
| Health check | `docker compose exec cloudbridge-hub cloudbridge-hub doctor` (exit 0 ok, 1 warnings, 2 failures) |
| List / revoke clients | `… cloudbridge-hub clients`, `… cloudbridge-hub revoke <client_id>` |
| Encrypted backup | `docker compose --profile backup run --rm cloudbridge-backup`, or `… cloudbridge-hub backup-create` |
| Verify a backup | `backup-verify --archive … --identity …` (one-shot container, see `deploy/` comments) |
| Restore | stop the hub, one-shot `restore --archive … --identity … --force`, start, `doctor` |
| Expire old backups | `… cloudbridge-hub prune-backups --older-than 14` |
| Local metrics | `… cloudbridge-hub metrics` (Prometheus text on stdout; nothing is sent anywhere) |
| New server certificate (same CA) | `docker compose --profile init run --rm cloudbridge-init-tls init-tls --rotate-server --ca-key /ca-offline/ca.key`, then restart |
| New CA (all clients re-pair) | `… init-tls --rotate-ca --ca-key-dir /ca-offline`, then restart |

## Upgrade and rollback

```sh
git pull && cd deploy
docker compose build
docker compose run --rm --no-deps cloudbridge-hub preflight     # with the NEW image; exit 0 = ready
docker tag "$(docker inspect cloudbridge-hub --format '{{.Image}}')" cloudbridge-hub:previous
docker compose up -d
```

The hub backs the database up automatically before a schema migration. Schema changes are additive, so an older hub
can open a newer database; to roll back, retag `cloudbridge-hub:previous` as the image `CB_IMAGE` names and run
`docker compose up -d --no-build`. Read the release notes first: some releases require a setting to be reverted.

## What never to do

- Never publish the hub on `0.0.0.0`, a public address, or forward its port on your router. Use a VPN for remote access.
- Never start the image with a plain `docker run -p …`: inside the container the hub listens on all addresses, so
  that publishes it on every host interface. Use `deploy/compose.yaml`, which publishes only `CB_LAN_IP`.
- Never put the CA key or the backup secret key inside the data directory (`doctor` fails if it finds them).
