# Hub module interface (Python)

Source of truth: `hub/cloudbridge_hub/modules/__init__.py`. Examples: `modules/apple.py` with `calendar.py`,
`contacts.py`, `reminders.py` (read-only sync modules), `modules/library.py` (task actions only), and the synthetic
`hub/tests/demo_module.py`.

## `HubModule`

```python
@dataclass
class HubModule:
    id: str                                   # [a-z]{2,16}; "photos" reserved; unique
    device_router: APIRouter | None = None    # static style (no context)
    connector_router: APIRouter | None = None
    schema_version: int = 0
    migrate: Callable[[sqlite3.Connection, int], None] | None = None
    build: Callable[[HubContext], tuple[APIRouter | None, APIRouter | None]] | None = None   # factory style
    visual: bool = True                       # behind the 423 visibility gate unless False
    task_actions: frozenset[str] = frozenset()   # [a-z][a-z0-9_]{0,31} -> kinds "<id>.<action>"
    purge: tuple[PurgeHook, ...] = ()
    keep_task_content: bool = False
    has_cache: Callable[[Any, Any], bool] | None = None    # (db, settings) -> serve "source: cache" while Mac offline
    is_enabled: Callable[[Any], bool] | None = None        # settings -> False = "module_disabled"
```

`ModuleRegistry.register()` refuses: a bad or taken id, both `build` and static routers, invalid action names, **any
write action** while `WRITE_BACK_AVAILABLE = False` (`is_write_action()` checks known verbs and prefixes such as
`set_`, `add_`, `delete`, `hide`), duplicate or malformed purge kinds, and hook columns not named
`<id>_<table>.asset_id` / `.<name>_asset_id`.

## `HubContext` (what `build(ctx)` receives)

| Field | Use |
|---|---|
| `db`, `vis`, `st`, `settings` | Database, visibility state, storage, settings |
| `audit(event, client_id, status, **allowed_keys)`, `err(status, code, message)` | Audit logger (allow-listed keys only) and the API error constructor |
| `device_dep`, `visual_device_dep`, `connector_dep` | Auth dependencies for per-route use |
| `get_asset(id)` | Single asset lookup; `404` for unknown or tombstoned ids, never echoing the id |
| `connector_online()` | Heartbeat within 60 s |
| `not_tombstoned(col)` | SQL fragment to AND into every listing that touches asset ids |
| `tasks.create(module_id, action, payload, asset_ids, idempotency_key, client_id)` | Queue a connector task; returns `(task, created)` |
| `module_id` | This module's id |

## Mounting

Device routers mount at `/api/v1/m/<id>` behind `visual_device_dep` (auth, device role, `423` while visibility is
unverified) or `device_dep` when `visual=False`. Connector routers mount at `/api/v1/connector/m/<id>` behind
`connector_dep`. Catch-all routes return `404` for unknown module paths only after authentication and role checks.

## Migrations

`run_migrations()` runs each module's `migrate(conn, from_version)` once per `schema_version` bump, inside a
transaction at hub start, and records `module_schema:<id>` in the `kv` table. A migration that creates a table not named
`<id>_*` is rolled back and the hub refuses to start. Migrations must be additive.

## Purge hooks

`PurgeHook(kind, columns, purge_rows, rows_present, stale_ids, artifact_paths=None)` is required for every table that
stores an asset id, together with INSERT and UPDATE tombstone-blocking triggers:

```sql
CREATE TRIGGER IF NOT EXISTS tomb_block_<table>_ins BEFORE INSERT ON <table>
WHEN EXISTS (SELECT 1 FROM hidden_tombstones WHERE id = NEW.asset_id) BEGIN SELECT RAISE(IGNORE); END;
```

`purge_rows(conn, ids)` runs inside the tombstone transaction (≤ 500 ids, under a savepoint; never COMMIT/ROLLBACK;
under 100 ms). `stale_ids(conn)` is one indexed JOIN against `hidden_tombstones`. A failing hook never blocks hiding;
the purge queue retries it.

## Apple-style sync modules

`modules/apple.py` provides `AppleModuleSpec(id, chunk_model, collections, schema, counts, device_routes, window)` and
`make_module(spec)`, which adds the shared routes: device `GET /state` (always 200), `POST /refresh` (task
`<id>.refresh`, `202`); connector `POST /sync` (ordered chunks, `409 sync_out_of_order`) and `POST /clear`. The hub switch
is `CB_MODULES_ENABLED`; a disabled module answers `409 module_disabled` except on `/state`, and its tables are emptied at
start. Use this helper for any "mirror a store read-only" module.

## Registration

Built-in modules register at import time (`ensure_registered(REGISTRY)` in `library.py`; `register_apple_modules(REGISTRY)`
at the end of `modules/__init__.py`). Optional modules can be registered conditionally, as `create_app` does for `ai`
when `CB_AI_ENABLED=true`. Tests pass their own registry: `create_app(settings, modules=registry)`.
