---
title: "Hub: per-module storage limits for module task content"
labels: ["backend", "self-hosting", "help wanted", "enhancement", "difficulty: intermediate", "priority: medium"]
milestone: "0.5"
area: Hub
difficulty: intermediate
---

## Context

The module design gives each module its own hub storage limit (`CB_<MODULE>_CACHE_LIMIT_BYTES`) under the shared
free-disk floor. Today the hub has limits for previews, originals, the backup queue and task content as a whole, but no
per-module limit, so one module could consume the shared task quota.

## Acceptance criteria

- [ ] `Settings` reads optional `CB_<MODULE_ID>_CACHE_LIMIT_BYTES` for every registered module id.
- [ ] Task content and module caches are evicted per module (LRU) when its limit is reached; the free-disk floor still
      applies first.
- [ ] `status`, `metrics` and `doctor` report per-module usage (bytes only, no content).
- [ ] Tests with the synthetic demo module (`hub/tests/demo_module.py`).

## Pointers

- `hub/cloudbridge_hub/config.py`, `tasks.py`, `storage.py`, `modules/library.py` (`CACHE_SHARE_OF_TASK_QUOTA`)
