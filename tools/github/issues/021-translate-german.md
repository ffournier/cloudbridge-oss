---
title: "Translation: German (de)"
labels: ["translation", "good first issue", "difficulty: beginner", "status: blocked", "priority: low"]
milestone: "0.5"
area: Translations
difficulty: beginner
---

## Context

Blocked by the translation scaffolding issue ("move user-facing strings to resources"). Once strings are in resources,
a native speaker can add a German translation without touching Kotlin code.

## Acceptance criteria

- [ ] `values-de/strings.xml` for every module that has a `values/strings.xml`.
- [ ] Plurals translated; placeholders (`%1$s`, `%d`) kept.
- [ ] Security wording reviewed carefully (pairing fingerprint, Hidden album, "never stored").
- [ ] Screenshots, if any, from synthetic data only.

## Pointers

- `android/**/src/main/res/values/strings.xml`
