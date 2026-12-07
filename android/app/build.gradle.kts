// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

// Release signing. The gitignored android/keystore.properties only points at the real signing properties file,
// which lives outside the repository (owner-only permissions):
//   cloudbridge.signingProperties=/Users/<you>/Library/Application Support/CloudBridge/android-signing/keystore.properties
// That file holds storeFile (absolute), storePassword, keyAlias, keyPassword. No password is ever in the repo.
// Without either file, release builds are unsigned (and the beta build falls back to the debug key).
// A worktree has no pointer of its own: `-Pcloudbridge.keystorePointer=<path to a checkout's keystore.properties>`
// reads that pointer in place (nothing is copied; the values are only handed to the signing config).
val keystoreProps = Properties().apply {
    val pointer = (findProperty("cloudbridge.keystorePointer") as String?)?.let { file(it) }
        ?: rootProject.file("keystore.properties")
    if (pointer.exists()) {
        val p = Properties().apply { pointer.inputStream().use { load(it) } }
        val external = p.getProperty("cloudbridge.signingProperties")?.let { file(it) }
        if (external != null) {
            require(external.exists()) { "Signing properties not found at the configured path" }
            external.inputStream().use { load(it) }
        } else {
            putAll(p)
        }
    }
}

// The build types that contain the Hidden album (docs/architecture.md §4a). Debug is deliberately absent.
val hiddenAlbumBuildTypes = listOf("release", "beta")

val allowDebugSignedBeta = (findProperty("cloudbridge.allowDebugSignedBeta") as String?) == "true"
val hasReleaseSigning = keystoreProps.getProperty("storeFile") != null

// Fail closed: a beta APK is never produced unsigned or silently debug-signed (checked when a beta package task runs,
// so test and lint tasks still work without the release key).
tasks.matching { it.name == "packageBeta" || it.name == "packageBetaBundle" }.configureEach {
    doFirst {
        if (!hasReleaseSigning && !allowDebugSignedBeta) {
            throw GradleException(
                "CloudBridge Beta needs the release signing key (-Pcloudbridge.keystorePointer=<keystore.properties>); " +
                    "pass -Pcloudbridge.allowDebugSignedBeta=true to build a debug-signed beta deliberately.",
            )
        }
    }
}

android {
    namespace = "app.cloudbridge.android"

    defaultConfig {
        applicationId = "app.cloudbridge.android"
        // 0.4.0 (release 2026-11-28): the stable app gets everything the Beta had, Hidden album included. The beta
        // build type shares this versionCode (another applicationId, so the two never compete) and adds -beta.3.
        // 0.4.1: "Today" button on the photo grid (back to the newest photos after a long scroll or a month jump).
        versionCode = 11
        versionName = "0.4.1"
        // Hidden album (docs/api-reference.md §5a v2, docs/architecture.md): packaged into the RELEASE and BETA build types,
        // never into debug. The flag is false here and true in the release block (beta inherits it through
        // initWith); :feature:private is a dependency of exactly the build types in hiddenAlbumBuildTypes, and the
        // entry point exists only in src/hiddenAlbum (a source set of exactly those build types).
        // HiddenAlbumPackagingTest (every variant), PrivateGalleryDisabledTest (debug) and HiddenAlbumGateTest
        // (release and beta) enforce it.
        buildConfigField("boolean", "PRIVATE_GALLERY_ENABLED", "false")
        // Write-back to Apple Photos (favourite, add to album, apply/revert an edit) ships DISABLED in every build,
        // stable and beta (it has not been validated against an isolated test library yet). No UI or
        // setting can turn it on; Save as Copy is the only edit save. WriteBackDisabledTest enforces it.
        buildConfigField("boolean", "WRITE_BACK_ENABLED", "false")
    }

    // No Google-encrypted dependency metadata block in the APK signing block or the bundle. CloudBridge is not
    // distributed through Google Play, F-Droid flags the block as an opaque binary blob, and the dependency list is
    // already public (gradle/libs.versions.toml, THIRD_PARTY_NOTICES).
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    signingConfigs {
        if (keystoreProps.getProperty("storeFile") != null) {
            create("release") {
                storeFile = file(keystoreProps.getProperty("storeFile"))
                storeType = keystoreProps.getProperty("storeType", "PKCS12")
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release")
            buildConfigField("boolean", "PRIVATE_GALLERY_ENABLED", "true")
        }
        // CloudBridge Beta: installs next to the stable app (own id, label, icon, data and pairing) and is meant for
        // the beta hub. Release-optimised and signed with the release key. Without it the beta build fails, unless
        // -Pcloudbridge.allowDebugSignedBeta=true explicitly accepts a debug-signed beta (which a release-signed beta
        // can never update in place).
        create("beta") {
            initWith(getByName("release"))
            applicationIdSuffix = ".beta"
            versionNameSuffix = "-beta.3"
            matchingFallbacks += listOf("release")
            signingConfig = signingConfigs.findByName("release")
                ?: signingConfigs.getByName("debug").takeIf { allowDebugSignedBeta }
        }
    }

    // The Hidden album's host code (src/hiddenAlbum) and its tests (src/testHiddenAlbum) belong to exactly the build
    // types in hiddenAlbumBuildTypes. Debug keeps src/debug (no variant additions) and its own src/testDebug.
    sourceSets {
        for (bt in hiddenAlbumBuildTypes) {
            getByName(bt).kotlin.directories += "src/hiddenAlbum/kotlin"
            getByName("test${bt.replaceFirstChar { it.uppercase() }}").kotlin.directories += "src/testHiddenAlbum/kotlin"
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        resources.excludes += setOf("/META-INF/{AL2.0,LGPL2.1}", "/META-INF/versions/9/OSGI-INF/MANIFEST.MF")
    }

    lint {
        abortOnError = true
        checkDependencies = true
        warningsAsErrors = false
        // Upgrade checks need network data and change daily; versions are pinned deliberately in libs.versions.toml.
        disable += setOf("GradleDependency", "NewerVersionAvailable", "AndroidGradlePluginVersion")
    }
}

dependencies {
    implementation(project(":core:designsystem"))
    implementation(project(":core:adaptive"))
    implementation(project(":core:network"))
    implementation(project(":core:security"))
    implementation(project(":core:data"))
    implementation(project(":core:sync"))
    implementation(project(":feature:pairing"))
    implementation(project(":feature:photos"))
    implementation(project(":feature:editor"))
    // The Hidden album is packaged into the release and beta build types only (hiddenAlbumBuildTypes); debug never
    // contains it. This loop is the module's single declaration. (String form: the Kotlin DSL has no generated
    // accessor for a build-type configuration created in this script.)
    for (bt in hiddenAlbumBuildTypes) {
        "${bt}Implementation"(project(":feature:private"))
        "${bt}Implementation"(libs.androidx.biometric)
    }
    implementation(project(":feature:backup"))
    implementation(project(":feature:settings"))
    implementation(project(":core:modulekit"))
    implementation(project(":feature:calendar"))
    implementation(project(":feature:contacts"))
    implementation(project(":feature:reminders"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.fragment)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.viewmodel.savedstate)
    implementation(libs.androidx.lifecycle.process)
    implementation(libs.compose.material3.navigation.suite)
    implementation(libs.compose.material3.adaptive)
    implementation(libs.coil.compose)
    implementation(libs.kotlinx.coroutines.android)

    testImplementation(libs.junit)
}
