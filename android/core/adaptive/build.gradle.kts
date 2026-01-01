// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "app.cloudbridge.android.core.adaptive"
}

// Window model for foldables: Jetpack WindowManager (FoldingFeature, window metrics) mapped into a pure Kotlin model
// (WindowModel, Posture, pane specs) so every layout decision is unit-testable on the JVM.
dependencies {
    api(platform(libs.compose.bom))
    api(libs.compose.ui)
    api(libs.compose.foundation)
    api(libs.androidx.window)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.kotlinx.coroutines.android)

    testImplementation(libs.junit)
}
