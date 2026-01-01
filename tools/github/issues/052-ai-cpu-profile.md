---
title: "Local AI: CPU-only sidecar profile with hash-locked requirements"
labels: ["ai", "help wanted", "difficulty: advanced", "priority: medium"]
milestone: "0.6"
area: Local AI
difficulty: advanced
---

## Context

The local AI sidecar (semantic search, similar items, duplicates) is not in this repository yet and is not part of
0.4.1; only the hub's optional `ai` module client is, off by default. Before the sidecar can be published as an opt-in
profile it needs a CPU build that does not pull proprietary GPU libraries, and a hash-locked dependency file.

## Acceptance criteria

- [ ] The sidecar source added to the repository with a CPU requirements lock file (exact versions and hashes for
      linux/arm64 and linux/amd64).
- [ ] A CPU image target with `network_mode: none` at runtime and model weights fetched and verified at build time
      against pinned digests.
- [ ] Benchmarks on a synthetic set of thumbnails documented (indexing rate, memory).
- [ ] Hub tests with the sidecar disabled stay green; nothing changes for users who do not enable it.

## Pointers

- `hub/cloudbridge_hub/modules/ai.py` (the hub side and its socket protocol)
