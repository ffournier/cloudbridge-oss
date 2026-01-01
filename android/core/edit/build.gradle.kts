// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

// Pure Kotlin (JVM) editing core: recipe v1, geometry, colour pipeline, LUTs and the CPU reference renderer.
// No Android dependency, so every rendering rule is covered by fast JVM tests (golden images on synthetic data).
plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

dependencies {
    implementation(libs.kotlinx.serialization.json)

    testImplementation(libs.junit)
}

tasks.withType<Test>().configureEach {
    // `./gradlew :core:edit:test -Pcloudbridge.recordGoldens=true` rewrites the golden PNGs (review the diff!).
    systemProperty("cloudbridge.recordGoldens", project.findProperty("cloudbridge.recordGoldens") ?: "false")
    systemProperty("cloudbridge.goldenDir", file("src/test/resources/golden").absolutePath)
}
