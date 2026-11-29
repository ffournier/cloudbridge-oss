// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.ksp)
}

/**
 * Opt-in instrumented migration test (Room's MigrationTestHelper), for an emulator only, never a personal phone:
 * `./gradlew -Pcloudbridge.migrationTest=true :core:data:connectedDebugAndroidTest`. Off by default so ordinary
 * builds and lint never need the instrumentation libraries; the JVM `RoomMigrationTest` always runs.
 */
val migrationTest = providers.gradleProperty("cloudbridge.migrationTest").orNull == "true"

android {
    namespace = "app.cloudbridge.android.core.data"
    if (migrationTest) {
        sourceSets.getByName("androidTest").apply {
            java.srcDir("src/migrationTest/kotlin")
            assets.srcDir("$projectDir/schemas") // MigrationTestHelper reads the exported schemas as assets
        }
    }
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

dependencies {
    api(project(":core:network"))
    api(project(":core:security"))
    api(libs.androidx.room.runtime)
    api(libs.androidx.room.ktx)
    api(libs.androidx.room.paging)
    api(libs.androidx.paging.runtime)
    api(libs.androidx.datastore.preferences)
    implementation(libs.kotlinx.coroutines.android)
    ksp(libs.androidx.room.compiler)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.okhttp.tls)
    testImplementation(libs.sqlite.jdbc)

    if (migrationTest) {
        androidTestImplementation(libs.androidx.room.testing)
        androidTestImplementation(libs.androidx.test.runner)
        androidTestImplementation(libs.androidx.test.ext.junit)
        androidTestImplementation(libs.junit)
    }
}

// The migration and purge-invariant tests read the exported schemas from `schemas/` (module directory).
tasks.withType<Test>().configureEach {
    inputs.dir("$projectDir/schemas")
    systemProperty("cloudbridge.roomSchemas", "$projectDir/schemas")
    // CI runs the timing-sensitive end-to-end paging tests in a separate non-blocking job (issue #76); locally they
    // always run.
    if (providers.environmentVariable("CB_SKIP_PAGING_E2E").orNull == "true") {
        filter { excludeTestsMatching("*AssetPagingEndToEndTest") }
    }
}
