// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}
plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "CloudBridge"

include(":app")
include(":core:designsystem")
include(":core:adaptive")
include(":core:network")
include(":core:security")
include(":core:data")
include(":core:sync")
include(":core:edit")
include(":feature:editor")
include(":feature:pairing")
include(":feature:photos")
include(":feature:search")
include(":feature:private")
include(":feature:backup")
include(":feature:settings")
include(":core:modulekit")
include(":feature:calendar")
include(":feature:contacts")
include(":feature:reminders")
