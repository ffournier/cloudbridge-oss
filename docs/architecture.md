# Architecture

CloudBridge has three components. The **hub** is the only server. The **Android app** (role `device`) and the **Mac
connector** (role `connector`) are both clients of the hub and never talk to each other directly. The wire contract
is summarised in [api.md](api.md); the security guarantees are in [threat-model.md](threat-model.md); module
interfaces are in [modules.md](modules.md).

## Components

```mermaid
flowchart LR
  subgraph Phone["Android phone"]
    APP["CloudBridge app<br/>Kotlin + Compose<br/>Room mirror, Keystore keys"]
  end
  subgraph HubHost["Linux host on your LAN (Docker)"]
    HUB["Hub<br/>FastAPI + SQLite (WAL)<br/>index, thumbnails, caches,<br/>backup queue, tombstones,<br/>module tables, task queue"]
    DATA[("Data volume<br/>hub.db, tls/, thumbs/,<br/>cache/, backup/, tasks/, backups/")]
    CA[("Offline CA key directory<br/>mounted only by init-tls")]
    AI["local AI sidecar<br/>(experimental, off;<br/>not in this repository yet)"]
  end
  subgraph Mac["Mac (your user session)"]
    CON["Mac connector<br/>Swift, app bundle"]
    APPLE[("Photos library,<br/>Calendar, Reminders, Contacts")]
  end
  APP -- "HTTPS, pinned CA<br/>bearer token" --> HUB
  CON -- "HTTPS, pinned CA<br/>long-poll, uploads (dials out)" --> HUB
  HUB --- DATA
  CA -. "one-shot init-tls only" .-> DATA
  HUB -. "Unix socket, only if enabled" .-> AI
  CON -- "PhotoKit, EventKit,<br/>Contacts.framework (documented APIs)" --> APPLE
```

### Hub (`hub/`)

A single FastAPI process in a hardened container: read-only root file system, all capabilities dropped,
`no-new-privileges`, non-root user, memory limit equal to the swap limit (no swap), CPU and process limits. It serves
TLS 1.2/1.3 only, on the private address published by Docker Compose; `doctor` and `deploy/check-host.sh` refuse public
or wildcard addresses.

| Path in the data volume | Content |
|---|---|
| `hub.db` | SQLite (WAL, `secure_delete=ON`): clients, asset index, albums, jobs, uploads, cache metadata, hidden-asset tombstones, revocation feed, purge queue, task queue, module tables |
| `tls/` | CA certificate, server key and certificate. The CA **key** is never here |
| `thumbs/` | 256 px thumbnails pushed by the connector |
| `cache/preview/`, `cache/original/` | LRU caches filled on demand |
| `backup/<client>/` | Phone uploads; `.part` while uploading, `.bin` once hash-verified |
| `tasks/` | Content uploaded by the connector for module tasks |
| `backups/` | Database copies and encrypted `.cbbk` archives |

The admin CLI (`cloudbridge-hub`, run with `docker compose exec`) pairs and revokes clients, shows status, runs
`doctor` and `preflight`, prints local metrics, and makes, verifies and restores backups.

### Mac connector (`bridge/`)

A command-line program packaged as an app bundle so that macOS attributes the privacy permissions to it. It runs in
the logged-in user session (optionally as a per-user LaunchAgent) and only dials out.

- **Indexing:** asset and album metadata through PhotoKit, sent in batches. Asset ids are opaque (first 26 characters
  of base32(SHA-256(PhotoKit local identifier))); PhotoKit identifiers never leave the Mac.
- **Jobs and tasks:** long-polls the hub for previews and originals (including on-demand downloads), imports of
  verified backups, module tasks, and Hidden album relay jobs.
- **Visibility:** never indexes hidden assets; sends full sweeps of the hidden set and immediate deltas from the
  PhotoKit change observer.
- **Modules:** a `ModuleHost` routes `<module>.<action>` tasks to read-only providers (Photos library extras,
  Calendar, Reminders, Contacts).
- **Credentials:** the token is in the macOS Keychain; the pinned CA certificate and hub address are in Application
  Support with mode 0600.

### Android app (`android/`)

| Module | Responsibility |
|---|---|
| `:app` | Application, manual dependency injection, dashboard, adaptive navigation, app lock, shortcuts, module destinations |
| `:core:designsystem` | Material 3 theme, motion and spacing tokens, shared components, zoom handling |
| `:core:adaptive` | Window model from Jetpack WindowManager: size classes, posture (flat, tabletop, book), hinge, pane specs |
| `:core:network` | API models, pairing link parser, CA pinning and bootstrap, the single pinned OkHttp client, path selection |
| `:core:security` | Keystore-encrypted credentials, app lock, biometric gate, step-up key, secure windows |
| `:core:data` | Room database, settings, session, repositories, search, purge logic |
| `:core:sync` | Camera backup: MediaStore discovery, streaming SHA-256, resumable uploads, WorkManager |
| `:core:edit` | Pure Kotlin editing core: recipe, geometry, colour pipeline, CPU renderer, built-in looks |
| `:core:modulekit` | Shared plumbing for modules: namespaced HTTP client, `/state` and `/refresh`, availability gate, shared UI |
| `:feature:pairing` | QR scanning on device, manual entry, fingerprint confirmation |
| `:feature:photos` | Grid, filters, albums, viewer, info panel, Live Photos, video, sharing, multi-select |
| `:feature:search` | Metadata search screen |
| `:feature:editor` | Photo and video editor, GPU preview, save as copy |
| `:feature:private` | Hidden album client (release and beta build types only; never in debug) |
| `:feature:backup` | Backup dashboard, permissions, scope choice, progress |
| `:feature:settings` | Hub connection, backup preferences, cache, app lock, visibility policy, licences |
| `:feature:calendar`, `:feature:contacts`, `:feature:reminders` | Read-only module screens |

Every network request goes through one OkHttp client whose only trust anchor is the pinned CA.

## Pairing and trust

```mermaid
sequenceDiagram
  autonumber
  actor Op as Hub operator
  participant Hub
  participant C as Client (phone or Mac)
  Op->>Hub: cloudbridge-hub pair --role device|connector
  Hub-->>Op: one-time code (120 s), cloudbridge://pair link with CA fingerprint, QR code
  Op->>C: scan QR / paste link
  C->>Hub: GET /api/v1/ca (no token, bootstrap trust only)
  Hub-->>C: CA certificate (PEM)
  C->>C: SHA-256(CA DER) == fingerprint from link?<br/>TLS chain of this connection validates against it?
  Note over C: Phone: user also confirms the last 8 characters of the fingerprint
  C->>C: Phone only: create step-up key, and Hidden album key<br/>(biometric-only) in the Android Keystore
  C->>Hub: POST /api/v1/pair {code, name, platform, public keys}
  Hub->>Hub: consume code (constant-time compare), store SHA-256(token)<br/>and public keys in one transaction
  Hub-->>C: {client_id, role, token} (shown once)
  C->>C: store token (Keystore-encrypted on Android, Keychain on macOS), pin CA
```

From then on every request carries `Authorization: Bearer <token>` over TLS validated only against the pinned CA. The
CA has critical name constraints limited to the hub's configured addresses and names, so even a leaked CA key cannot
mint a certificate that a constraint-checking client accepts for another host. `cloudbridge-hub revoke <client_id>`
invalidates a client immediately; triggers also delete its registered keys.

## Data flow: browsing photos

```mermaid
sequenceDiagram
  autonumber
  participant P as Phone
  participant H as Hub
  participant M as Mac connector
  M->>H: index batches, thumbnails, hidden-set sweeps (continuous)
  P->>H: GET /api/v1/visibility, GET /api/v1/assets/revoked (purge)
  P->>H: GET /api/v1/assets?cursor=… (keyset paging)
  H-->>P: 200 page (tombstoned ids never included)<br/>or 423 visibility_expired (no fresh sweep)
  P->>H: GET thumbnail
  H-->>P: 200 from thumbs/
  P->>H: GET preview (viewer)
  alt cached on hub
    H-->>P: 200 bytes
  else cache miss, connector online
    H-->>P: 202 {job_id}
    M->>H: long-poll returns fetch job
    M->>M: PhotoKit request (may download on demand)
    M->>H: PUT job content
    P->>H: GET /jobs/{id} then preview again
    H-->>P: 200 bytes
  else connector offline
    H-->>P: 503 connector_offline (thumbnail stays visible)
  end
```

Camera backup runs the other way: the phone hashes each file, uploads 8 MiB chunks with per-chunk hashes to an
idempotent upload (keyed on the SHA-256), the hub re-hashes the whole file and queues an import job, and the connector
imports it with PhotoKit and confirms it by fetching the new asset again. Only then is the upload marked complete and
the hub copy deleted.

## Visibility enforcement

Hidden photos are protected at three layers:

1. **Connector:** hidden assets are never indexed or served; sweeps and deltas report the hidden set.
2. **Hub:** every hidden id becomes a tombstone. In the same transaction the hub deletes the asset, album memberships,
   thumbnail, cached files and module rows (through purge hooks), and appends it to a revocation feed. SQLite triggers
   refuse to re-add a tombstoned id. Visual routes answer `423` when no complete sweep has been confirmed within the
   policy window, and after every start or restore until a fresh sweep arrives.
3. **Phone:** the app applies the revocation feed on every sync and on every `404`, deleting rows, cached images and
   viewer state, and enforces the same window offline.

Policies: strict (15 minutes, default), balanced (24 hours), extended (7 days, explicit consent). Tightening is always
allowed. Relaxing needs a signature from the phone's step-up key after a biometric prompt.

## Hidden album (optional)

Off unless the hub sets `CB_PRIVATE_GALLERY_ENABLED=true` with a scope, and the Mac sets its own scope. The effective
scope is the stricter of the two: `off`, `synthetic` (only test images CloudBridge generated) or `all` (needs an
explicit acknowledgement flag on the Mac).

```mermaid
sequenceDiagram
  autonumber
  participant P as Phone (release build)
  participant H as Hub
  participant M as Mac connector
  P->>H: POST /api/v1/private/challenge
  H-->>P: nonce (memory only, 120 s, bound to this client)
  P->>P: BiometricPrompt (strong biometric only, never the PIN)<br/>sign "cloudbridge-private:v1:client_id:nonce"<br/>with the Hidden album key
  P->>H: POST /api/v1/private/session {nonce, signature}
  H->>H: consume nonce, verify ECDSA P-256 with the key registered at pairing,<br/>visibility verified? connector online?
  H-->>P: session (300 s idle, 900 s absolute, memory only)
  P->>H: GET /api/v1/private/assets + bearer + session header
  H->>M: in-memory relay job via long-poll
  M->>M: effective scope = min(hub, Mac)<br/>PhotoKit read of hidden assets only
  M->>H: PUT relay content (bounded size)
  H-->>P: bytes, Cache-Control: no-store
  P->>H: DELETE session on leave, background or screen off
```

Nothing from the Hidden album is written to disk on the hub or the phone, and ordinary routes, tables and sweeps are
unchanged. The phone blocks screenshots, screen recording and Recents thumbnails while the album is open.

## Network path selection

The hub has one address. Both clients probe it with a pinned-TLS `GET /healthz` on the physical Wi-Fi or Ethernet
interface first and fall back to the default route (typically a VPN). Android binds sockets to the chosen network;
macOS uses a loopback-only relay whose upstream is pinned to the physical interface, while TLS stays end to end. No
route, DNS, VPN or firewall setting is ever changed on either device.

## Module platform

A module adds a namespace on the hub (`/api/v1/m/<id>`, `/api/v1/connector/m/<id>`), a read-only provider on the Mac
and a feature module on Android. Device routes are behind the visibility gate unless a module explicitly declares that
it serves nothing derived from photos. Module tables that store asset ids need tombstone triggers and purge hooks; the
invariant test suite checks the live schema. Write actions to Apple Photos cannot be registered in this release. See
[modules.md](modules.md).
