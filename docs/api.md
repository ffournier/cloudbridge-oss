# Hub API v1: summary

This page is an overview of the hub's HTTP contract for client and module authors. The full field-level reference is
[api-reference.md](api-reference.md). The source of truth is the code
in `hub/cloudbridge_hub/` and its tests.

## Conventions

- HTTPS only, certificate from the installation's private CA. Clients pin the CA's SHA-256 fingerprint received at
  pairing and trust nothing else for the hub. No plaintext listener.
- JSON in UTF-8, `snake_case`, timestamps in RFC 3339 UTC.
- `Authorization: Bearer <token>` on every route except `GET /healthz`, `GET /api/v1/ca` and `POST /api/v1/pair`.
- Errors: `{"error": {"code": "...", "message": "..."}}` with a matching HTTP status. Common codes: `unauthorized`,
  `forbidden`, `not_found`, `rate_limited` (with `Retry-After`), `conflict`, `payload_too_large`,
  `insufficient_storage`, `connector_offline`, `visibility_expired` (`423`), `module_disabled` (`409`), `invalid`.
  Error messages never echo identifiers.
- Roles: `device` (Android) and `connector` (Mac). Each route accepts one role.
- Compatibility: changes inside `/api/v1` are additive. Clients test `GET /api/v1/status → api_features` instead of
  comparing versions.

## Route groups

| Group | Routes (prefix `/api/v1` unless shown) | Role | Notes |
|---|---|---|---|
| Health and trust | `GET /healthz`, `GET /ca`, `POST /pair`, `GET /me` | — / any | Pairing uses a single-use code; tokens are stored hashed |
| Status | `GET /status` | any | Connector online state, library counts, storage, modules, `api_features` |
| Photos | `GET /assets` (keyset paging, timeline cursors, filters), `GET /assets/{id}`, `…/thumb`, `…/preview`, `…/original`, `…/live`, `GET /assets/summary/by-month`, `GET /albums`, `GET /jobs/{id}` | device | Visual routes: `423` while visibility is unverified. Preview/original: `200`, or `202` + job id on a cache miss, or `503` when the Mac is offline |
| Search | `GET /search` | device | Metadata terms (camera, file, album, place, keyword, year) and structured filters |
| Visibility | `GET /visibility`, `GET /assets/revoked`, `POST /visibility/challenge`, `PUT /visibility/policy` | device | Revocation feed for purging; relaxing the policy needs a step-up signature |
| Backup uploads | `POST /uploads`, `PUT /uploads/{id}/chunk`, `POST /uploads/{id}/complete`, `GET /uploads/{id}`, `GET /uploads` | device | Idempotent on SHA-256; chunks up to 8 MiB with `X-Chunk-SHA256`; resumable |
| Connector | `POST /connector/heartbeat`, `POST /connector/index`, `GET /connector/index/state`, `PUT /connector/assets/{id}/thumb`, `GET /connector/thumbs/missing`, `GET /connector/details/missing`, `GET /connector/jobs` (long-poll), `PUT /connector/jobs/{id}/content`, `POST /connector/jobs/{id}/complete`, `GET /connector/uploads/{id}/content`, `POST /connector/visibility/sweep`, `POST /connector/visibility/delta` | connector | The Mac only dials out |
| Module tasks | `GET /tasks/{id}` (device), `PUT /connector/tasks/{id}/content`, `POST /connector/tasks/{id}/complete` | device / connector | Kinds `<module>.<action>`, idempotency keys, asset ids only in `asset_ids` |
| Modules | `/m/<id>/…` (device), `/connector/m/<id>/…` (connector) | as shown | Calendar: `calendars`, `events`, `events/{id}`; Reminders: `lists`, `items`, `items/{id}`; Contacts: `contacts`, `contacts/{id}`, `groups`; all: `state`, `refresh`; connector: `sync`, `clear` |
| Hidden album | `POST /private/challenge`, `POST`/`DELETE /private/session`, `GET /private/assets`, `…/{id}/thumb`, `…/{id}/preview`, `…/{id}/original` (ranged), `PUT /connector/private/{job}/content` | device / connector | Present only when enabled on the hub; needs a session opened with the biometric-only key; responses are `no-store` |

The experimental `ai` module adds `/m/ai/…` routes only when `CB_AI_ENABLED=true`; it is not part of the supported
contract of 0.4.1 (hub 0.4.0).

## Reserved and disabled

- **Write-back to Apple Photos** (favourites, albums, applying edits, hiding, deleting): reserved. Such actions cannot
  be registered as module tasks in this release.
- Module ids `drive`, `notes`, `mail` appear in status as unavailable; no routes exist.

## Limits

Hub limits are environment variables (upload size, backup queue, preview and original cache sizes, minimum free disk,
module task quotas, Hidden album session and size limits). See `deploy/cloudbridge.env.example`,
`hub/cloudbridge_hub/config.py` and [install/hub-docker.md](install/hub-docker.md).
