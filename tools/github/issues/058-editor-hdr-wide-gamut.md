---
title: "Editor: keep HDR and wide-gamut colour in saved copies"
labels: ["android", "enhancement", "difficulty: advanced", "priority: low"]
milestone: "0.6"
area: Editing
difficulty: advanced
---

## Context

Copies are 8-bit sRGB JPEGs: Display P3 and HDR gain maps are lost, and HDR videos are tone-mapped to SDR.

## Acceptance criteria

- [ ] Photos: output Display P3 when the source is P3, and Ultra HDR (JPEG with gain map) on Android 14+ when the source
      has HDR, with the CPU renderer extended to float or 16-bit pipelines.
- [ ] Videos: keep HDR when the device's encoder supports it, otherwise tone-map as today.
- [ ] Golden-image tests updated; fallbacks documented.

## Pointers

- `android/core/edit/` (`ColorPipeline.kt`, `CpuRenderer.kt`), `android/feature/editor/` (`VideoExporter.kt`)
