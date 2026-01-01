---
title: "Dev env: synthetic videos in the generated library"
labels: ["backend", "enhancement", "help wanted", "difficulty: intermediate", "priority: medium"]
milestone: "0.5"
area: Dev environment
difficulty: intermediate
---

## Context

The synthetic development library (`tools/devenv/synthetic_dataset.py`) contains photos only, so the Videos filter,
the video player and video sharing cannot be exercised without a real library. The generator has no video encoder
because the hub image deliberately avoids extra dependencies.

## Acceptance criteria

- [ ] The generator can emit a small number of short, deterministic synthetic videos (for example coloured frames
      with a frame counter), controlled by a flag and off by default if it adds a dependency.
- [ ] The mock connector serves them as video assets with correct media type, duration and dimensions; the Android
      Videos filter and player work against the dev hub.
- [ ] Any new tool or library is pinned, licence-compatible with AGPL-3.0-only, and not added to the production hub
      image.
- [ ] Tests in `hub/tests/test_devenv_mock_connector.py` cover listing and fetching a video original.

## Pointers

- `tools/devenv/synthetic_dataset.py`, `tools/devenv/mock_connector.py`, `deploy/dev/README.md` (limitations)
