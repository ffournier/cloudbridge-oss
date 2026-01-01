# CloudBridge Module SDK

A module adds one capability (for example Calendar) across all three layers. This SDK documents the extension
interfaces as they exist in the 0.4.1 code. It is not a separate package: the interfaces live in the repository and
are versioned with it.

| Page | Covers |
|---|---|
| [hub-module.md](hub-module.md) | Python: `HubModule`, `HubContext`, `PurgeHook`, migrations, routes, tasks |
| [connector-provider.md](connector-provider.md) | Swift: `ModuleProvider`, `ModuleHost`, `AppleModuleProvider`, local opt-in |
| [android-feature.md](android-feature.md) | Kotlin: `:core:modulekit`, `ModuleBaseApi`, `ModuleGate`, app registration |
| [capabilities.md](capabilities.md) | API versioning, `api_features`, heartbeat and status capability negotiation |
| [requirements.md](requirements.md) | Permissions and privacy requirements every module must meet |
| [test-kit.md](test-kit.md) | Test tools per layer and the checks a module's tests must contain |
| [hello-module.md](hello-module.md) | A worked "hello" module, end to end |

Before you start: open a *Module proposal* issue (or a Discussion in "Module proposals"). Module status by area is in
[../modules.md](../modules.md). A future community registry is described as a proposal in
[../plugins/registry.md](../plugins/registry.md); it is **not** part of 0.4.1, and modules today are built into the
repository through normal pull requests.

## Shape of a module

```mermaid
flowchart LR
  subgraph Android
    F[":feature:&lt;id&gt;<br/>ModuleBaseClient + screen"]
  end
  subgraph Hub
    R["/api/v1/m/&lt;id&gt;/…<br/>device router"]
    C["/api/v1/connector/m/&lt;id&gt;/…<br/>connector router"]
    T[("&lt;id&gt;_* tables<br/>task queue")]
  end
  subgraph Mac
    P["ModuleProvider<br/>readActions only"]
    A[("Documented Apple framework")]
  end
  F -- pinned HTTPS --> R
  R --- T
  C --- T
  P -- "tasks via long-poll,<br/>sync / content upload" --> C
  P -- read --> A
```

## Hard rules (summary of [requirements.md](requirements.md))

- Documented, public Apple frameworks only. No private APIs, no Apple credentials.
- Read-only: write actions cannot be registered on the hub nor declared by a provider in this release.
- Off by default where personal data is involved: hub switch **and** local opt-in on the Mac.
- No content in logs. No third-party network services.
- Asset ids only in `asset_id`/`<name>_asset_id` columns with tombstone triggers and purge hooks.
