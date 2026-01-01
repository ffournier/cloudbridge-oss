---
title: "Hub: reusable module test kit (fixtures for auth, gate, purge and log checks)"
labels: ["backend", "enhancement", "difficulty: intermediate", "priority: medium"]
milestone: "0.6"
area: Modules
difficulty: intermediate
---

## Context

`hub/tests/demo_module.py` and the Apple module tests show how to test a module, but each new module would re-implement
the same checks: role enforcement, the `423`/`409` behaviour, tombstone triggers and purge hooks, and "nothing from the
payload reaches the logs".

## Acceptance criteria

- [ ] A `hub/tests/modulekit.py` helper with parametrisable checks that any module test can call.
- [ ] The Apple modules' tests use it (no loss of coverage).
- [ ] Documented in `docs/sdk/` as part of the module test kit.

## Pointers

- `hub/tests/demo_module.py`, `hub/tests/test_platform_hooks.py`, `hub/tests/test_apple_modules.py`,
  `hub/tests/test_invariants.py`
