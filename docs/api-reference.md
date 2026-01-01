# Hub API v1

The contract between the hub, the Android app (role `device`) and the Mac connector (role `connector`). Changes
inside `/api/v1` are backward-compatible.

## Conventions

- **Base URL:** `https://<hub LAN address>:8640`. There is no plaintext listener.
- **TLS:** the hub's certificate is issued by the installation's private CA. Clients pin the SHA-256 fingerprint of
  the CA certificate (DER) received at pairing and trust no other root for the hub.
- **JSON:** UTF-8, `snake_case`, timestamps in RFC 3339 UTC (`2026-01-01T19:00:00Z`).
- **Auth:** `Authorization: Bearer <token>` on every endpoint except `GET /healthz`, `GET /api/v1/ca` and
  `POST /api/v1/pair`.
- **Errors:** `{"error": {"code": "…", "message": "…"}}` with the matching HTTP status. Codes include `unauthorized`,
  `forbidden`, `not_found`, `rate_limited`, `conflict`, `payload_too_large`, `insufficient_storage`,
  `connector_offline`, `pending`, `invalid`, `visibility_expired`.
- **Rate limits:** per IP before authentication and per client after it (pairing 5/min per IP; general 600/min).
  Exceeding a limit returns `429` with `Retry-After`.
- **Identifiers** in URL paths must match `[A-Za-z0-9_-]{1,64}`.

## 1. Identity and pairing

Tokens are 32 random bytes (base64url), shown once. The hub stores only SHA-256(token). Each token belongs to a client
record that can be revoked.

Admin CLI on the hub host (`docker exec cloudbridge-hub cloudbridge-hub …`):

- `pair --role device|connector --name "<label>"` prints a one-time code (10 characters, Crockford base32, valid
  120 s) and the link `cloudbridge://pair?v=1&host=<address>&port=8640&code=<code>&ca=<sha256-hex-of-CA-DER>`, also
  as a QR code.
- `clients` lists clients; `revoke <client_id>` revokes immediately.

| Method | Path | Body → Response |
|---|---|---|
| GET | `/healthz` | → `{"ok": true}` |
| GET | `/api/v1/ca` | → the CA certificate (PEM). The client must check that its SHA-256 (DER) equals the pinned value before trusting it |
| POST | `/api/v1/pair` | `{"code","client_name","platform":"android"\|"macos","app_version","stepup_public_key"?}` → `201 {"client_id","role","token"}`. Single-use code, compared in constant time; wrong or expired → `401` |
| GET | `/api/v1/me` | → `{"client_id","role","name","created_at"}` |

## 2. Status

`GET /api/v1/status` (any role):

```json
{"hub_version":"0.3.0","server_time":"…",
 "connector":{"online":true,"last_seen":"…","photos_authorized":true,"library_available":true},
 "library":{"assets":110234,"albums":312,"thumbs_available":109800,"last_index_at":"…"},
 "storage":{"thumbs_bytes":0,"preview_cache_bytes":0,"preview_cache_limit":0,"original_cache_bytes":0,
            "original_cache_limit":0,"backup_queue_bytes":0,"backup_queue_limit":0,"disk_free_bytes":0},
 "modules":{"photos":{"browse":true,"original":true,"import":true}}}
```

"Online" means a connector heartbeat within the last 60 s.

## 3. Photos (role `device`)

Asset ids are opaque strings chosen by the connector: the first 26 characters of base32(SHA-256(PhotoKit local
identifier)). PhotoKit identifiers never leave the Mac.

Asset summary:

```json
{"id":"…","created_at":"…","media_type":"image|video","subtypes":["live","screenshot","hdr","panorama","raw","selfie","portrait"],
 "width":4032,"height":3024,"duration_s":null,"favorite":false,"has_thumb":true,"original_cached":false}
```

| Method | Path | Notes |
|---|---|---|
| GET | `/api/v1/assets?cursor=&limit=200&filter=all\|favorites\|videos\|screenshots\|selfies\|raw\|live\|recent&album_id=&year=&month=` | Keyset pagination by `created_at DESC, id DESC`; `limit` ≤ 500 → `{"items":[…],"next_cursor":"…"\|null}` |
| GET | `/api/v1/assets/summary/by-month` | → `{"months":[{"year","month","count","cover_id"}]}` |
| GET | `/api/v1/assets/{id}` | Summary plus `{"filename","uti","file_size","exif":{"make","model","lens","iso","exposure","aperture","focal_length"},"location":{"lat","lon"}\|null,"album_ids":[…]}` |
| GET | `/api/v1/assets/{id}/thumb` | 256 px JPEG with `ETag`; `404` if not indexed yet |
| GET | `/api/v1/assets/{id}/preview` | ≈1600 px JPEG. Cached → `200`; connector online → `202 {"job_id","retry_after_s"}` (retry); otherwise `503 connector_offline` |
| GET | `/api/v1/assets/{id}/original` | Original bytes with single-range `Range` support, `Content-Type`, `X-Content-SHA256`, `Content-Disposition`. Same 200/202/503 rules |
| GET | `/api/v1/albums` | → `{"albums":[{"id","title","kind":"album\|folder\|shared\|smart","parent_id","count","cover_id"}]}`. `smart` covers Apple's documented smart albums. The Hidden album is never exposed |
| GET | `/api/v1/jobs/{job_id}` | → `{"state":"pending\|running\|done\|failed","error"}` (only for the device that caused the job) |

Thumbnail, preview and original responses carry `Cache-Control: private, no-cache`.

## 4. Backup uploads (role `device`)

States: `uploading → uploaded → integrity_verified → import_queued → importing → imported → asset_confirmed`, or
`failed` with an `error`.

| Method | Path | Notes |
|---|---|---|
| POST | `/api/v1/uploads` | `{"sha256","size","filename","mime","captured_at","media_type":"image\|video","device_media_id"}` → `200/201 {"upload_id","received_bytes","state"}`. Idempotent on (client, sha256). `413` above the upload size limit; `507` if the backup queue would exceed its limit |
| PUT | `/api/v1/uploads/{id}/chunk?offset=N` | Raw body ≤ 8 MiB with `X-Chunk-SHA256`. `offset` must equal `received_bytes`, otherwise `409 {"received_bytes"}` |
| POST | `/api/v1/uploads/{id}/complete` | The hub hashes the whole file: match → `integrity_verified`, then `import_queued`; mismatch → `failed` (`sha256_mismatch`) and the partial file is deleted |
| GET | `/api/v1/uploads/{id}` | → `{"upload_id","state","received_bytes","photos_asset_id","error","updated_at"}` |

The hub deletes a backup file only after the connector reports `asset_confirmed`.

## 5. Connector (role `connector`)

| Method | Path | Notes |
|---|---|---|
| POST | `/api/v1/connector/heartbeat` | `{"version","photos_authorized","library_available","modules"?}` → `{"jobs_pending":N,"sweep_required"?}` |
| POST | `/api/v1/connector/index` | `{"full_sync","assets":[…],"deleted_ids":[…],"albums":[…],"album_members":{"<album_id>":[…]},"cursor_token"}`. ≤ 1000 assets per batch. `album_members` replaces the membership of each listed album. Optional viewer fields per asset: `modified_at`, `has_adjustments`, `adjustment_format`, `burst_id`, `represents_burst`, `playback_style`, `source_type`, `has_live_video`, `place_id` (validated; invalid → `422`, the value is never echoed) |
| GET | `/api/v1/connector/index/state` | → `{"cursor_token","assets"}` so a restarted connector can resume |
| GET | `/api/v1/connector/thumbs/missing?limit=500` | → `{"ids":[…]}` |
| PUT | `/api/v1/connector/assets/{id}/thumb` | JPEG ≤ 512 KiB |
| GET | `/api/v1/connector/jobs?wait=25` | Long poll up to 25 s → `{"jobs":[{"job_id","kind":"fetch_preview\|fetch_original\|import_upload","asset_id","upload_id"}]}`, followed by module tasks. A job not finished within 15 min returns to `pending` |
| PUT | `/api/v1/connector/jobs/{job_id}/content` | Streamed body with `Content-Type`, `X-Content-SHA256`, `X-Filename`. The hub verifies the hash and caches the content |
| GET | `/api/v1/connector/uploads/{upload_id}/content` | Streams a verified backup file for import |
| POST | `/api/v1/connector/jobs/{job_id}/complete` | `{"ok","photos_asset_id","error"}`. For `import_upload`, `ok` means PhotoKit created the asset and the connector found it again by its identifier |

## 5b. Visibility enforcement

Hidden Apple Photos assets are never exposed through any route, under any policy.

**Tombstones.** A persisted set of asset ids known to be hidden. A tombstoned id is deleted from the index, album
memberships, thumbnails, caches, tasks and module tables; it is ignored if the connector sends it again; direct
requests for it answer `404`. Every tombstone gets a monotonically increasing `revoke_seq` that devices use to purge.
SQLite triggers refuse inserts and updates of tombstoned ids, so even an older hub binary cannot re-add them.

| Method | Path | Role | Body → Response |
|---|---|---|---|
| POST | `/api/v1/connector/visibility/sweep` | connector | `{"sweep_id","seq","generation","hidden_ids":[≤5000],"final","allow_shrink"?}`. Chunks of one sweep share `sweep_id`. Each chunk's ids are tombstoned at once; when `final` arrives the union becomes the authoritative set (ids no longer hidden are released) and `verified_at` is set. A sweep without a final chunk within 5 min is discarded → `{"tombstones","verified_at"}` |
| POST | `/api/v1/connector/visibility/delta` | connector | `{"generation","hidden_add":[…],"hidden_remove":[…]}` from the change observer, applied immediately. Does not refresh `verified_at` |
| GET | `/api/v1/visibility` | device | `{"policy","window_s","verified_at","expired","revoke_seq","disclosure","stepup_key_sha256"}` |
| POST | `/api/v1/visibility/challenge` | device | → `{"nonce","expires_at"}`, single use, valid 120 s |
| PUT | `/api/v1/visibility/policy` | device | `{"policy":"strict\|balanced\|extended","extended_consent","nonce"?,"signature"?}` → the new state. Tightening needs nothing. Relaxing needs `signature`: base64 DER ECDSA-SHA256 over `cloudbridge-relax:v1:<policy>:<nonce>` by the step-up key registered at pairing, otherwise `403 stepup_required`. `extended` also needs `extended_consent:true`. Any relaxation clears `verified_at` |
| GET | `/api/v1/assets/revoked?since=<seq>&limit=1000` | device | `{"ids":[…],"next_seq","reset"}`. `reset:true` means: purge the whole local cache and refetch |

**Ordering and sanity.** Sweeps and deltas carry `generation`, the connector's snapshot time in milliseconds. Adding a
tombstone is always applied; releasing one only if its generation is newer. A final sweep that is not newer than the
last one → `409 stale_sweep`. Generations more than 60 s in the future are rejected. A final sweep is refused
(`409 connector_not_ready`) while the connector reports Photos as unauthorized or the library as unavailable. A final
sweep that would release more than 20 % of tombstones, or more than 100, needs `allow_shrink:true`, which the
connector sets only after two consecutive snapshots agree. Content uploads for tombstoned ids are rejected.

**Deny by default and expiry.** On every hub start and after a database restore, `verified_at` is cleared and the
heartbeat answer asks the connector to sweep. `expired = verified_at is null or now − verified_at > window_s`. While
expired, asset lists, by-month, albums, thumbnails, previews, originals, asset detail and visual module routes return
`423 visibility_expired`. Uploads, upload status, `/status`, `/visibility` and pairing keep working. Windows: strict
900 s (default), balanced 86 400 s, extended 604 800 s (only with consent).

**Disclosure** (shown in the app): "Photos you hide on another Apple device are only detected after your Mac receives
the change. Until then they may remain visible in CloudBridge for up to your policy's window."

**Device obligations.** Apply `/assets/revoked` on every sync and on every `404` for an asset id (delete database
rows, image cache entries and viewer state). Enforce expiry offline from the cached `verified_at` and `window_s`.

## 5c. Module tasks

Connector work for hub modules uses a task queue alongside the Photos jobs. Tasks are created only by hub code through
a module route; devices and connectors never create them directly.

- **Kind:** `<module>.<action>`, registered on the hub; anything else → `422`.
- **Idempotency:** each task has a key (`[A-Za-z0-9_.:-]{8,128}`) namespaced by its creator. Repeating a key returns
  the existing task; the same key for another kind → `409`.
- **Assets:** every asset a task touches is listed in `asset_ids`, and only there. Tombstoned or unknown assets →
  `404`. A payload or result containing an asset-id-shaped token anywhere → `422`.
- **Lease:** a task is leased to the connector that received it; only that client may upload content or complete it
  (`403` otherwise). A running task returns to `pending` after 15 min.
- **Retention:** content is deleted when the task finishes (unless the module keeps it); finished tasks are deleted
  after `CB_TASK_RETENTION_DAYS`. Revoking a client fails its unfinished tasks and deletes their content.
- **Visibility:** a tombstone deletes every task that references the id in the same transaction.

| Method | Path | Role | Notes |
|---|---|---|---|
| GET | `/api/v1/connector/jobs?wait=25` | connector | Task entries: `{"job_id","task_id","kind","module","payload","asset_ids"}`. Only for modules the latest heartbeat reports as available |
| PUT | `/api/v1/connector/tasks/{task_id}/content` | connector | Streamed body with `Content-Type` and `X-Content-SHA256` → `{"ok":true,"size"}`. `507` above `CB_TASK_CONTENT_QUOTA_BYTES`; `409` unless running |
| POST | `/api/v1/connector/tasks/{task_id}/complete` | connector | `{"ok","result"(≤ 32 KiB object),"error"}` → `{"ok":true,"state":"done\|failed"}` |
| GET | `/api/v1/tasks/{task_id}` | device | → `{"task_id","kind","state","error"}`; never returns results or content |

## 5a. Hidden album

The Hidden album shows your hidden Apple Photos in a separate, biometric-locked gallery on the phone. It is **off by
default** and stays off unless all of these hold:

- hub: `CB_PRIVATE_GALLERY_ENABLED=true` **and** `CB_PRIVATE_SCOPE` is `synthetic` (CloudBridge-generated test assets
  only) or `all`; otherwise every private route returns `404` and no private job is handed out;
- connector: the Mac-local scope (`cloudbridge-connector private-gallery scope …`) is `synthetic` or `all`; `all`
  needs an explicit acknowledgement, and the scope is cleared when the connector is unpaired or paired again;
- Android: the release build has a single "Hidden" entry in the Albums sheet; opening it needs a strong biometric
  (never the device PIN) with a key created at pairing.

The effective scope is the stricter of the hub's and the Mac's. The hub only relays requests in memory: hidden
photos, their ids and metadata are never written to its database, files, caches or logs. Hidden ids use their own
namespace and never appear in, or correlate with, the ordinary routes in this document; everything in section 5
applies to the ordinary routes unchanged.

## Limits

Hub configuration through environment variables (see `hub/cloudbridge_hub/config.py` for the full list):

| Variable | Default |
|---|---|
| `CB_PUBLIC_HOST`, `CB_TLS_IP_SANS` | `192.0.2.10` (a documentation address: set your hub's LAN address) |
| `CB_MAX_UPLOAD_BYTES` | 21474836480 (20 GiB) |
| `CB_BACKUP_QUEUE_LIMIT_BYTES` | 214748364800 (200 GiB) |
| `CB_PREVIEW_CACHE_LIMIT_BYTES` | 10737418240 (10 GiB) |
| `CB_ORIGINAL_CACHE_LIMIT_BYTES` | 53687091200 (50 GiB) |
| `CB_MIN_FREE_DISK_BYTES` | 107374182400 (100 GiB); writes are refused with `507` below this |
| `CB_VISIBILITY_POLICY` | `strict` |
| `CB_TASK_RETENTION_DAYS` | 7 |
| `CB_TASK_CONTENT_QUOTA_BYTES` | 10737418240 (10 GiB) |
