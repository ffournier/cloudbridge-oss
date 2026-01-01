---
title: "Local AI: licence and notice review for models and sidecar dependencies"
labels: ["ai", "documentation", "difficulty: intermediate", "priority: medium"]
milestone: "0.6"
area: Local AI
difficulty: intermediate
---

## Context

The local AI sidecar is not in this repository yet. Before it is added, its models (candidates: SigLIP 2, YuNet,
SFace, OpenCLIP) and dependencies need a licence review: GPU builds of PyTorch install proprietary NVIDIA libraries,
and distributing any image with weights needs a complete, reviewed notice set.

## Acceptance criteria

- [ ] Inventory of every sidecar dependency and model with licence, source and pinned revision.
- [ ] Confirmation that a CPU image contains no proprietary components; written guidance that no GPU image is
      distributed by the project.
- [ ] `THIRD_PARTY_NOTICES.md` and `NOTICE` updated when the sidecar is added.

## Pointers

- `NOTICE`, `THIRD_PARTY_NOTICES.md`, `hub/cloudbridge_hub/modules/ai.py`
