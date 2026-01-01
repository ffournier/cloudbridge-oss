# Android feature-module contract (Kotlin)

Source of truth: `android/core/modulekit/src/main/kotlin/app/cloudbridge/android/core/modulekit/`. Examples:
`android/feature/reminders` (smallest), `android/feature/calendar`, `android/feature/contacts`.

## Gradle

```kotlin
// android/feature/<id>/build.gradle.kts
plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}
android { namespace = "app.cloudbridge.android.feature.<id>" }
dependencies {
    implementation(project(":core:modulekit"))   // exposes :core:network and :core:designsystem
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
}
```

A feature module must not add another HTTP client, trust manager or persistence for module content.

## Network: `ModuleHttp`, `ModuleBaseApi`, `ModuleBaseClient`

- `ModuleHttp(baseUrl, http)` wraps the **pinned** OkHttp client of the current pairing. `url(module, segments…, query)`
  builds `/api/v1/m/<module>/…`; requests are `no-store`; bodies are size-capped; `errorFrom()` maps the hub's error
  envelope.
- `ModuleBaseApi` is the shared contract: `suspend fun state(): ModuleStateDto` and `suspend fun refresh(): RefreshOutcome`
  (`Started`, `DisabledOnHub`, `ConnectorUnavailable`, `Failed`).
- `ModuleBaseClient(module, httpProvider)` implements it; your client extends it and adds routes. `httpProvider` returns
  `null` while unpaired (`NotPairedYet`).

## State: `ModuleController` and `ModuleGate`

`ModuleController` loads `/state`, triggers `/refresh` and polls until `last_sync_at` moves. `ModuleGates.from(state,
error)` derives what the screen may show: ready (with freshness), disabled on the hub, a Mac issue (`MacIssue` from the
connector's `reason`), offline, or not paired. Only `ModuleGate.Ready` allows data (`canShowData`). Shared UI for these
states is in `ModuleUi.kt`; texts in `ModuleTexts.kt`.

## App registration

1. `android/settings.gradle.kts`: `include(":feature:<id>")`.
2. `android/app/build.gradle.kts`: `implementation(project(":feature:<id>"))`.
3. `app/…/Shortcuts.kt`: add a `Destination(key)`.
4. `app/…/AppleModuleDestinations.kt` (today Apple-specific; a generic registry is an open issue): create the ViewModel
   with `ModuleHttp` from `container.session.connection`, map icon and label, and add it to
   `DASHBOARD_ONLY_DESTINATIONS` if it should not appear in the navigation bar.

The dashboard shows a tile only when `/api/v1/status` reports `modules.<id>.available` **and** the build implements the
module.

## Data handling

- Keep module data in memory (ViewModel). Persisting it requires a reviewed design with purge rules on unpair,
  revocation and module disable.
- Screens with personal content use the app's secure-window handling like other content screens.
- Adaptive layouts read `:core:adaptive` (`LocalWindowModel`) so the screen works folded, unfolded and on tablets.
