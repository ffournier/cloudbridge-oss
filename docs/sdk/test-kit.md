# Module test kit

All tests use generated data. Never your own photos, calendars, contacts or reminders.

## Hub (pytest)

| Tool | Where | Use |
|---|---|---|
| Synthetic module | `hub/tests/demo_module.py` (`demo_registry(state, …)`) | Reference for tables, triggers, purge hook, visual router, connector router, task actions; can simulate misbehaving hooks |
| Hub helper | `hub/tests/conftest.py`, `Hub(tmp_path, modules=registry, …)` as in `test_platform_hooks.py` | A throwaway hub with your registry |
| Invariants | `hub/tests/test_invariants.py` | Introspects `sqlite_master`: every asset-id column has triggers and a purge path; after a hide the id appears in no TEXT column |
| Apple-module tests | `hub/tests/test_apple_modules.py` | Patterns for `/state`, `/refresh`, `/sync` ordering, `module_disabled` |
| Write-back guard | `hub/tests/test_write_back_disabled.py` | Proves write actions cannot be registered |

Every hub module test must cover: role enforcement (device vs connector, `403` for the wrong role), the `423` gate for
visual routes or `409 module_disabled` when off, migration on an empty and an older database, payload validation and
limits, purge after hide (if asset ids are stored), and that payload markers never appear in captured logs.

## Connector (XCTest)

| Tool | Where | Use |
|---|---|---|
| Generated media | `SyntheticImage`, `SyntheticVideo` | Images and videos with labels, no real content |
| Module tests | `bridge/Tests/BridgeCoreTests/AppleModulesTests.swift` | Fake stores, snapshot chunking, opt-in and capability states |
| Privacy test kit | `PrivacyTestKit`, `cloudbridge-connector privacy-test …` | Generated assets in a dedicated album, for manual tests in a separate macOS account |

Test that undeclared actions are refused, failures report categories only, opt-out clears the hub copy, and Apple
identifiers never appear in what is sent.

## Android (JVM unit tests)

| Tool | Where | Use |
|---|---|---|
| `MockWebServer` | `testImplementation(libs.okhttp.mockwebserver)` in `:core:modulekit` | Exercise `ModuleHttp` and your client against canned hub answers |
| Fakes of `ModuleBaseApi` | your module's tests | Drive `ModuleController` / `ModuleGate` through every state |
| Coroutines test | `kotlinx-coroutines-test` | Deterministic polling and refresh |

Test every `ModuleGate` state, error mapping (`module_disabled`, `503`), and that nothing is persisted.

## End to end

`hub/e2e/device_sim.py` acts as a paired device against a running development hub. `tools/devenv/` provides a mock
connector and a seeded synthetic dataset; `make dev-up` runs them with a loopback hub, and `make test-connector` tests
them against an in-process hub (see [../quickstart.md](../quickstart.md) and its limitations: no videos, Live Photos
or place names; only full hidden-set sweeps; the Hidden album needs the beta build).
