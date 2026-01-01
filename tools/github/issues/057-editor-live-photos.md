---
title: "Editor: edit Live Photos as Live Photos (still + paired video)"
labels: ["android", "enhancement", "difficulty: advanced", "priority: low"]
milestone: "0.6"
area: Editing
difficulty: advanced
---

## Context

Live Photos are edited as stills; the paired video (available through the `library` module) is not fetched.

## Acceptance criteria

- [ ] The editor fetches the paired video and applies the geometry and colour recipe consistently to both.
- [ ] The saved copy is a still plus a video in a format Android galleries recognise (documented choice), or a clear
      "save still only" option.
- [ ] Renderer parity tests extended; memory limits respected on large originals.

## Pointers

- `android/feature/editor/`, `android/core/edit/`, `GET /api/v1/assets/{id}/live`
