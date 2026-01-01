// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

// Private gallery / Hidden album (docs/api-reference.md §5a v2, docs/architecture.md). Only the release and beta build types
// of :app depend on this module (the hiddenAlbumBuildTypes loop in app/build.gradle.kts); debug never does. PRIVACY RULE: this module must never depend on :core:data (Room, DataStore,
// file caches) or :core:sync (WorkManager, notifications). Private content is held in memory only.
// PrivateIsolationTest enforces this by scanning this file and the sources.
android {
    // "private" is a Java keyword, so the namespace cannot end in it.
    namespace = "app.cloudbridge.android.feature.privategallery"
}

dependencies {
    implementation(project(":core:designsystem"))
    implementation(project(":core:network"))
    implementation(project(":core:security"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.fragment)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.process)
    implementation(libs.androidx.paging.compose)
    implementation(libs.coil.compose)
    implementation(libs.androidx.biometric)
    // Video playback through a custom in-memory DataSource (PrivateVideo.kt). No media3 cache/download artifacts.
    // Rendered into a TextureView (no media3-ui PlayerView, no SurfaceView).
    implementation(libs.media3.exoplayer)
    implementation(libs.kotlinx.coroutines.android)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.androidx.paging.common)
}
