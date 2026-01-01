# Worked example: a "hello" module

This example adds a module `hello` that shows, on the phone, a greeting and the Mac's macOS version, read from
`ProcessInfo` (no privacy permission involved). It is deliberately trivial so the plumbing is visible. It follows the
same pattern as the Apple modules but without their sync helper.

Do not merge it as-is: it is a teaching example. Real modules start with a *Module proposal*.

## 1. Hub: `hub/cloudbridge_hub/modules/hello.py`

```python
from __future__ import annotations

from datetime import datetime, timezone

from fastapi import APIRouter, Request
from pydantic import BaseModel, ConfigDict, Field

from . import HubModule, ModuleRegistry

MODULE_ID = "hello"
SCHEMA = ["CREATE TABLE IF NOT EXISTS hello_info (k TEXT PRIMARY KEY, v TEXT NOT NULL, updated_at TEXT NOT NULL)"]


class HelloIn(BaseModel):
    model_config = ConfigDict(extra="forbid")
    os_version: str = Field(max_length=64, pattern=r"^[0-9A-Za-z .()]+$")


def _migrate(c, from_version: int) -> None:
    for stmt in SCHEMA:
        c.execute(stmt)


def _build(ctx):
    dev, conn = APIRouter(), APIRouter()

    @dev.get("/state")
    async def state():
        r = ctx.db.one("SELECT v, updated_at FROM hello_info WHERE k='os_version'")
        return {"module": MODULE_ID, "enabled": True,
                "connector": {"online": ctx.connector_online()},
                "greeting": "Hello from your hub",
                "mac_os_version": r["v"] if r else None,
                "last_sync_at": r["updated_at"] if r else None}

    @dev.post("/refresh", status_code=202)
    async def refresh(request: Request, key: str):
        if not ctx.connector_online():
            raise ctx.err(503, "connector_offline", "the Mac is offline")
        # key: the client's idempotency key (validated by the task queue); same pattern as tests/demo_module.py.
        task, _ = ctx.tasks.create(MODULE_ID, "refresh", {}, [], key, request.state.client_id)
        return {"task_id": task["task_id"], "state": task["state"]}

    @conn.post("/sync")
    async def sync(body: HelloIn):
        now = datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
        ctx.db.run("INSERT INTO hello_info(k, v, updated_at) VALUES('os_version', ?, ?) "
                   "ON CONFLICT(k) DO UPDATE SET v=excluded.v, updated_at=excluded.updated_at",
                   (body.os_version, now))
        ctx.audit("module_sync", None, 200, module=MODULE_ID)   # no content in logs
        return {"ok": True}

    return dev, conn


def make_module() -> HubModule:
    return HubModule(id=MODULE_ID, build=_build, visual=False,   # nothing derived from photos
                     schema_version=1, migrate=_migrate, task_actions=frozenset({"refresh"}))


def ensure_registered(registry: ModuleRegistry) -> None:
    if registry.get(MODULE_ID) is None:
        registry.register(make_module())
```

Check the exact signatures of `ctx.tasks.create`, `ctx.audit` and `ctx.db` helpers in `tasks.py`, `app.py` and `db.py`
before copying; the example is illustrative. For a teaching branch, register it in a test registry only.

Hub test sketch (`hub/tests/test_hello.py`): build a `ModuleRegistry`, call `ensure_registered`, start a `Hub` with
`modules=registry`, then assert: device token can `GET /api/v1/m/hello/state`; connector token gets `403` there;
`POST /api/v1/connector/m/hello/sync` rejects extra fields and bad characters; the stored value is returned; the value
does not appear in captured logs.

## 2. Connector: `bridge/Sources/BridgeCore/Modules/HelloProvider.swift`

```swift
import Foundation

public final class HelloProvider: ModuleProvider, @unchecked Sendable {
    public let moduleID = "hello"
    public let readActions: Set<String> = ["refresh"]
    public var requiresPhotos: Bool { false }
    private let hub: HubClient

    public init(hub: HubClient) { self.hub = hub }

    public func state() async -> ModuleState {
        ModuleState(available: true, authorized: true, version: "1")
    }

    public func handle(_ task: ModuleTask) async throws -> ModuleTaskOutcome {
        let v = ProcessInfo.processInfo.operatingSystemVersion
        struct Body: Encodable { let os_version: String }
        _ = try await hub.json(Ack.self, "api/v1/connector/m/hello/sync", method: "POST",
                               body: Body(os_version: "\(v.majorVersion).\(v.minorVersion).\(v.patchVersion)"))
        return .done(result: nil)
    }
}
```

Add `HelloProvider(hub: hub)` to the `ModuleHost([...])` list in `Connector.swift`. XCTest: `ModuleHost.route` accepts
`hello.refresh` and refuses `hello.anything_else`.

## 3. Android: `android/feature/hello`

```kotlin
@Serializable
data class HelloState(
    val module: String,
    val greeting: String,
    @SerialName("mac_os_version") val macOsVersion: String? = null,
    @SerialName("last_sync_at") val lastSyncAt: String? = null,
)

class HelloClient(httpProvider: () -> ModuleHttp?) : ModuleBaseClient("hello", httpProvider) {
    suspend fun hello(): HelloState = http().let { it.get(it.url("hello", "state"), HelloState.serializer()) }
}
```

Because this hub route takes a `key` query parameter, `HelloClient` overrides `refresh()` to post to
`h.url("hello", "refresh", query = mapOf("key" to UUID.randomUUID().toString()))` (the shared
`ModuleBaseClient.refresh()` sends no key; the Apple modules' hub routes do not need one). A small ViewModel calls
`hello()` and `refresh()`; the screen shows the greeting and version and uses the shared state
UI from `ModuleUi.kt` for offline or not-paired states. Register it as in [android-feature.md](android-feature.md).
JVM test: `MockWebServer` answers `/api/v1/m/hello/state`; assert the parsed values and the `503` mapping on refresh.

Note: `hello`'s `/state` is its own shape. Modules that use the shared `ModuleStateDto` (the Apple modules) get
`ModuleController` and `ModuleGate` for free; prefer that for real modules.

## 4. Try it

With the development hub running ([../quickstart.md](../quickstart.md)): pair the debug app, trigger refresh from the
phone, and watch the connector answer the `hello.refresh` task (the development mock connector answers only the built-in
modules' refresh tasks, so a new module needs a real connector or an extension of `tools/devenv/mock_connector.py`).

## 5. Checklist before a real module

Go through [requirements.md](requirements.md) and [test-kit.md](test-kit.md), update [../modules.md](../modules.md) and
the API reference, and ask for both reviews.
