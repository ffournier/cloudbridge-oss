---
title: "Android: translation scaffolding (move user-facing strings to resources)"
labels: ["translation", "android", "help wanted", "difficulty: intermediate", "priority: high"]
milestone: "0.5"
area: Translations
difficulty: intermediate
---

## Context

Most user-facing text is hard-coded in Compose (`Text("…")`) across the feature modules; `app/src/main/res/values/
strings.xml` holds only a handful of strings. The app cannot be translated until text moves to resources.

## Acceptance criteria

- [ ] All user-facing strings in `:app`, `:feature:*` and `:core:modulekit` moved to each module's `res/values/strings.xml`,
      with plurals where counts are shown.
- [ ] Strings used for security decisions or tests (error codes, pairing domain strings) stay untouched.
- [ ] A lint rule or test fails on new hard-coded `Text("…")` literals (allow-list for previews).
- [ ] `CONTRIBUTING.md` gains a short "How to translate" section.
- [ ] Split into one pull request per module if large.

## Pointers

- `android/feature/*/src/main/kotlin/**`, `android/app/src/main/kotlin/app/cloudbridge/android/AppleModuleDestinations.kt`
  (labels such as `"Calendar"`), `android/core/modulekit/…/ModuleTexts.kt`
