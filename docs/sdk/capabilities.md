# API versioning and capability negotiation

CloudBridge never compares version strings to decide what a peer supports. Each side advertises capabilities.

## Wire version

- All routes live under `/api/v1`. Inside v1, changes are **additive**: new routes, new optional fields, new error
  codes. Clients ignore unknown fields.
- A breaking change would need `/api/v2` alongside v1 (a stability and deprecation policy is an open issue for 1.0).

## Hub features: `api_features`

`GET /api/v1/status` returns `api_features`, a sorted list of names (`hub/cloudbridge_hub/features.py`). A name is added
when a feature ships and is never reused with another meaning. A missing name means "not supported".

In 0.4.1 (hub 0.4.0): `pairing_v1`, `visibility_v1`, `stepup_v1`, `tasks_v1`, `dns_sans`, `premigration_backup`, plus
`private_gallery_v2` only while the Hidden album routes are mounted. There is deliberately no write-back feature name.

A module that changes behaviour observable by clients adds a feature name (for example `<id>_v1`) in `features.py`.

## Module capabilities

1. **Connector → hub (heartbeat):**
   `"modules": {"<id>": {"available": bool, "authorized": bool, "reason": str|null, "version": "1"}}`, built by
   `ModuleHost.states(photosAuthorized:)`. Hubs that do not know a module ignore it.
2. **Hub → clients (`GET /api/v1/status → modules`):** merges the heartbeat with hub state: `is_enabled(settings)` false
   → unavailable with `module_disabled`; `has_cache(db, settings)` true → may stay available with `"source": "cache"`
   while the Mac is offline; `last_sync_at` when known.
3. **Per-module state (`GET /api/v1/m/<id>/state`):** always 200 for Apple-style modules, also while disabled:
   `enabled`, `connector {online, available, authorized, reason}`, `last_sync_at`, `counts`, `window`.
4. **Android:** shows a tile only when the module is available **and** implemented in that build; others are named in one
   line ("this version cannot open them yet").

## Versioning a module

- `HubModule.schema_version` versions the module's tables (additive migrations).
- `ModuleState.version` versions the connector side of the module's contract; bump it when the sync format changes and
  keep the hub accepting the previous version for at least one release.
- Apple-style sync models derive from `In` (`modules/apple.py`), which ignores unknown fields, so a newer connector can
  add optional fields without breaking an older hub. Removing or changing the meaning of a field needs a version bump.
