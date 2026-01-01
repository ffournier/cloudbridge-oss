---
title: "Accessibility: TalkBack pass over Calendar, Contacts and Reminders screens"
labels: ["accessibility", "android", "good first issue", "difficulty: beginner", "priority: medium"]
milestone: "0.5"
area: Accessibility
difficulty: beginner
---

## Context

The read-only module screens are simple lists, a good place to start with accessibility work.

## Acceptance criteria

- [ ] Each list item reads naturally with TalkBack (for example "Meeting, 10:00 to 11:00, Tuesday").
- [ ] State screens from `ModuleUi.kt` (disabled on hub, Mac offline, stale) are announced.
- [ ] Headings marked; works at 200 % font scale.

## Pointers

- `android/feature/calendar/`, `android/feature/contacts/`, `android/feature/reminders/`,
  `android/core/modulekit/src/main/kotlin/app/cloudbridge/android/core/modulekit/ModuleUi.kt`
