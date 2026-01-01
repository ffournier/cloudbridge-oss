# Modules: interfaces and extension points

CloudBridge is one platform with independent modules. A module reuses pairing, tokens, CA pinning, the hub, the
connector's task queue, the Android design system and the pinned network client. Adding a module never changes the
platform: it adds

1. a **namespace on the hub** (`hub/cloudbridge_hub/modules/<id>.py`),
2. a **read-only provider on the Mac** (`bridge/Sources/BridgeCore/…`), and
3. a **feature module on Android** (`android/feature/<id>`).

Read [architecture.md](architecture.md) and [threat-model.md](threat-model.md) first. New modules start with a
*Module proposal* issue. The detailed per-layer interfaces, requirements, test kit and a worked "hello" example are in
the [Module SDK](sdk/README.md).

## Status by area

| Area | Module id | Status in 0.4.1 | Apple interface |
|---|---|---|---|
| Photos browse, backup, visibility | (core, un-namespaced routes) | Available | PhotoKit |
| Photos library extras (Live Photo videos, versions) | `library` | Available (task actions only) | PhotoKit |
| Editing | (Android only, save as copy) | Available; no hub module | none |
| Calendar | `calendar` | Available, read-only, off by default | EventKit |
| Reminders | `reminders` | Available, read-only, off by default | EventKit |
| Contacts | `contacts` | Available, read-only, off by default | Contacts.framework |
| Hidden album | (core private routes) | Available, off by default | PhotoKit |
| Local AI | `ai` | Experimental: registered only when `CB_AI_ENABLED=true`; not supported in 0.4.1 | none (hub thumbnails only) |
| Drive | `drive` (reserved) | Open for contribution: design needed | FileManager + NSFileCoordinator on a user-granted folder |
| Notes | `notes` (reserved) | Open for research: no documented framework | (scripting only; locked notes unreadable) |
| Mail | `mail` (reserved) | Open for research: no documented framework that avoids Apple credentials | — |
| Backup automation | (hub CLI) | Manual encrypted backups available; scheduling open | none |
| Networking | (core) | Available | none |
| Security hardening | (core) | Available; attestation, fuzzing open | none |
| Passwords, Find My | — | Out of scope: no public API | — |

Open areas are tracked as issues and in [ROADMAP.md](../ROADMAP.md), not as product claims.

## Lifecycle of a module

1. **Capability:** the connector reports per-module availability in its heartbeat:
   `"modules": {"<id>": {"available": bool, "authorized": bool, "reason": str|null, "version": "1"}}`. The hub merges it
   with its own state into `GET /api/v1/status → modules`.
2. **Visibility:** Android shows a module tile only when `modules.<id>.available` is true. A module with a hub cache
   can report `"source": "cache"` while the Mac is offline.
3. **Data path:** device → hub `/api/v1/m/<id>/…` (served from the hub's tables), and for live work a connector task of
   kind `<id>.<action>` handed out through the existing long-poll.
4. **Writes:** none in this release. The hub refuses to register a module that declares a write action
   (`WRITE_BACK_AVAILABLE = False` in `modules/__init__.py`), and connector providers can only declare read actions.

## Hub: `HubModule` (Python)

Defined in `hub/cloudbridge_hub/modules/__init__.py`.

| Field | Meaning |
|---|---|
| `id` | `[a-z]{2,16}`; `photos` is reserved |
| `build(ctx) -> (device_router, connector_router)` | Factory receiving a `HubContext`. Either router may be `None`. (Static `device_router`/`connector_router` exist for context-free modules; use one style, never both.) |
| `visual` | Default `True` (fail closed): device routes sit behind the `423 visibility_expired` gate. Declare `False` only if the module serves nothing derived from photos |
| `task_actions` | Connector task actions, `[a-z][a-z0-9_]{0,31}`, giving kinds `<id>.<action>` |
| `purge` | `PurgeHook`s for every table that stores an asset id |
| `schema_version`, `migrate(conn, from_version)` | Per-module migration, run once per bump in a transaction. A migration may only create tables named `<id>_*` |
| `keep_task_content` | Keep task content files after success (until the task is reaped) |
| `has_cache(db, settings)` | True when the hub holds servable data, so status can report `source: "cache"` |
| `is_enabled(settings)` | False when switched off on the hub (status reports `module_disabled`) |

`HubContext` gives a module `db`, `vis`, `st`, `settings`, `audit`, `err`, the auth dependencies (`device_dep`,
`visual_device_dep`, `connector_dep`), `get_asset(id)` (404 for unknown or tombstoned ids), `connector_online()`,
`not_tombstoned(col)` (an SQL fragment every listing must AND into its WHERE clause), the task queue `tasks` and its own
`module_id`.

Routers are mounted at `/api/v1/m/<id>` (device) and `/api/v1/connector/m/<id>` (connector). Unknown module paths
return 404 only after authentication and role checks.

**Rules (enforced by registration checks and `tests/test_invariants.py`):**

- Every device route that returns anything derived from an asset filters with `not_tombstoned` or uses `get_asset`.
- A task lists the assets it touches in `asset_ids` and only there. The hub rejects payloads and results containing
  asset-id-shaped tokens anywhere else.
- Asset ids in module tables live only in columns named `asset_id` or `<name>_asset_id`, on tables named `<id>_<name>`.
  Each such table needs INSERT and UPDATE tombstone-blocking triggers and a `PurgeHook(kind, columns, purge_rows,
  rows_present, stale_ids, artifact_paths=None)`.
- `purge_rows` runs inside the tombstone transaction, at most 500 ids per call, must never COMMIT, ROLLBACK or touch
  savepoints, and should take under 100 ms per call. A misbehaving hook never blocks hiding: its work is retried by the
  purge queue.
- Module content never reaches logs; audit lines carry module id, action and status only.

The read-only Apple modules share a helper, `modules/apple.py` (`AppleModuleSpec`, ordered sync chunks, `/state` and
`/refresh` routes, hub switch `CB_MODULES_ENABLED`). A disabled module answers `409 module_disabled` on everything but
`/state`, and its tables are emptied at hub start.

## Mac connector: `ModuleProvider` (Swift)

Defined in `bridge/Sources/BridgeCore/Modules/ModuleProvider.swift`.

```swift
public protocol ModuleProvider: AnyObject, Sendable {
    var moduleID: String { get }            // [a-z]{2,16}, same as the hub module id
    var readActions: Set<String> { get }    // READ actions only
    var requiresPhotos: Bool { get }        // default true; false for non-Photos stores
    func state() async -> ModuleState       // reported in the heartbeat
    func handle(_ task: ModuleTask) async throws -> ModuleTaskOutcome   // .content(file:…) or .done(result:)
}
```

`ModuleHost` (same file) routes long-poll tasks to providers, refuses undeclared actions (`action_not_allowed`),
uploads content to `/api/v1/connector/tasks/<id>/content`, and completes the task. Errors are reported as short fixed
categories, never paths or identifiers. The host is built in `Connector.swift`.

Store-style modules (Calendar, Reminders, Contacts) implement `AppleModuleProvider`
(`bridge/Sources/BridgeCore/AppleModules/AppleModuleProvider.swift`: `id`, `usageDescriptionKey`,
`changeNotification`, `authorization()`, `requestAccess()`, `snapshot(settings:now:)`). `AppleModuleSync` chunks the
snapshot to the hub's `/sync` route, and `AppleModuleAdapter` presents each one to `ModuleHost`. Local opt-in is
stored on the Mac (`cloudbridge-connector module enable|disable <id>`); the hub cannot turn a module on.

Rules: documented frameworks only; Apple identifiers never leave the provider (send opaque ids); the macOS usage
description key must be present in the app's Info.plist (`bridge/scripts/build-connector-app.sh`); tests use generated
data.

## Android: feature module (Kotlin, Gradle)

The read-only modules follow one pattern:

- `android/feature/<id>/build.gradle.kts` depends on `:core:modulekit` (which exposes `:core:network` and
  `:core:designsystem`). No other network client is allowed.
- `<Id>Api` extends `ModuleBaseApi` (`state()`, `refresh()`); `<Id>Client` extends `ModuleBaseClient(module, httpProvider)`
  and adds the module's routes through `ModuleHttp`.
- A ViewModel uses `ModuleController` and `ModuleGate` (`core/modulekit/…/ModuleGate.kt`) to decide what may be shown
  (ready, disabled on hub, Mac issue, offline, stale), and the shared state UI in `ModuleUi.kt`.
- Data stays in memory: no Room tables, files or caches for module content unless a reviewed design adds purge rules.

Registration in the app:

1. `android/settings.gradle.kts`: `include(":feature:<id>")`.
2. `android/app/build.gradle.kts`: `implementation(project(":feature:<id>"))`.
3. `app/src/main/kotlin/…/Shortcuts.kt`: add a `Destination` entry.
4. `app/src/main/kotlin/…/AppleModuleDestinations.kt` (or an equivalent file for a non-Apple module): route the
   destination to your screen, with icon and label; add it to `DASHBOARD_ONLY_DESTINATIONS` if it should not appear in
   the navigation bar.

## Tutorial: write a new module

This walks through a minimal read-only module called `demo`, end to end. A complete synthetic hub module already
exists in `hub/tests/demo_module.py`; read it alongside this tutorial.

### 1. Propose it

Open a *Module proposal* issue: what Apple framework (documented, public), what data, what is excluded for privacy,
what tables, whether any asset ids are involved, how it is turned on and off on both sides.

### 2. Hub

Create `hub/cloudbridge_hub/modules/demo.py`:

```python
from fastapi import APIRouter
from . import HubModule, ModuleRegistry

SCHEMA = ["CREATE TABLE IF NOT EXISTS demo_items (id TEXT PRIMARY KEY, title TEXT NOT NULL)"]

def _migrate(c, from_version):
    for stmt in SCHEMA:
        c.execute(stmt)

def _build(ctx):
    dev, conn = APIRouter(), APIRouter()

    @dev.get("/items")
    async def items():
        return {"items": [dict(r) for r in ctx.db.all("SELECT id, title FROM demo_items ORDER BY id LIMIT 500")]}

    @conn.post("/sync")
    async def sync(body: dict):
        ...  # validate with a pydantic model, upsert into demo_items, never log content
        return {"ok": True}

    return dev, conn

def make_module() -> HubModule:
    # visual=False: this module serves nothing derived from photos. Keep the default True otherwise.
    return HubModule(id="demo", build=_build, visual=False, schema_version=1, migrate=_migrate,
                     task_actions=frozenset({"refresh"}))

def ensure_registered(registry: ModuleRegistry) -> None:
    if registry.get("demo") is None:
        registry.register(make_module())
```

Register it where the built-in modules are registered (the end of `modules/__init__.py`), behind a hub switch if it
must be off by default (`is_enabled`). If any table stores an asset id, add the tombstone triggers and a `PurgeHook`
exactly as `demo_module.py` does, and run `tests/test_invariants.py`.

Tests: build a registry in the test and pass it to the app (`create_app(settings, modules=registry)`, see the `Hub`
helper used by `tests/test_platform_hooks.py`). Cover: auth and role checks, `423`/`409` behaviour, migration from an
empty database, payload validation, and that nothing from the payload appears in logs.

### 3. Mac connector

Add `bridge/Sources/BridgeCore/Modules/DemoProvider.swift`:

```swift
public final class DemoProvider: ModuleProvider, @unchecked Sendable {
    public let moduleID = "demo"
    public let readActions: Set<String> = ["refresh"]
    public var requiresPhotos: Bool { false }
    public init() {}
    public func state() async -> ModuleState { ModuleState(available: true, authorized: true, version: "1") }
    public func handle(_ task: ModuleTask) async throws -> ModuleTaskOutcome {
        // read from a documented framework, push data to /api/v1/connector/m/demo/sync, never log content
        return .done(result: nil)
    }
}
```

Add it to the `ModuleHost` list in `Connector.swift`, add a local opt-in if it reads personal data, add the usage
description to Info.plist if macOS requires one, and write XCTest cases in `bridge/Tests/BridgeCoreTests/` with
generated data.

### 4. Android

Create `android/feature/demo` modelled on `android/feature/reminders` (the smallest module): a `DemoClient` extending
`ModuleBaseClient("demo", httpProvider)`, a ViewModel using `ModuleController`, and a screen using the shared state UI.
Register it as described above and add JVM tests with `MockWebServer` (as `:core:modulekit` does).

### 5. Document and review

Update [api.md](api.md) with the routes, this file's status table, and the threat model if the module adds data. The
pull request needs a maintainer review and, because it touches the module platform, a security review
([CONTRIBUTING.md](../CONTRIBUTING.md)).
