---
title: "Editor: collect GPU preview parity results across devices"
labels: ["android", "help wanted", "difficulty: intermediate", "priority: medium"]
milestone: "0.4.x Public Beta hardening"
area: Android
difficulty: intermediate
---

## Context

The editor's AGSL GPU preview (Android 13+) is enabled only after an on-device parity check against the CPU reference
renderer. Parity, Media3 Transformer exports and MediaStore writes have had little device coverage.

## Acceptance criteria

- [ ] A short test procedure using synthetic images: run the parity check (editor menu → Preview renderer), edit, save
      a copy, trim a synthetic video.
- [ ] Results from at least five GPU families (Adreno, Mali, Xclipse, PowerVR, emulator) recorded in the device matrix.
- [ ] Any device where parity fails falls back to the CPU preview without crashing; bugs filed separately.

## Pointers

- `android/feature/editor/` (`GpuRenderer.kt`), `android/core/edit/` (`AgslShaders.kt`, `CpuRenderer.kt`)
