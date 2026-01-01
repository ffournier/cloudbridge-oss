// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.privategallery

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-level guarantees for the private gallery. Gradle runs unit tests with the module directory as the working
 * directory, so paths are relative to `feature/private`.
 */
class PrivateIsolationTest {
    private val moduleDir = File(".").canonicalFile
    private val androidRoot = moduleDir.parentFile.parentFile

    private fun kotlinSources(dir: File): List<File> =
        dir.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()

    /** Source without comment lines and trailing `//` comments (KDoc may name the APIs it avoids). */
    private fun code(file: File): String = file.readLines()
        .filterNot { val t = it.trimStart(); t.startsWith("//") || t.startsWith("*") || t.startsWith("/*") }
        .joinToString("\n") { it.substringBefore(" // ") }

    @Test
    fun moduleDoesNotDependOnPersistenceModules() {
        val build = File(moduleDir, "build.gradle.kts").readText()
            .lines().filterNot { it.trimStart().startsWith("//") }.joinToString("\n")
        for (forbidden in listOf(
            ":core:data", ":core:sync", "room", "datastore", "work.runtime", "coil.network",
            "datasource.okhttp", "media3.transformer", "media3.session", "exoplayer.dash", "exoplayer.hls",
            "media3.ui",
        )) {
            assertTrue("feature:private must not depend on $forbidden", !build.contains(forbidden))
        }
    }

    @Test
    fun privateSourcesUseNoStorageLoggingOrSavedState() {
        val sources = kotlinSources(File(moduleDir, "src/main"))
        assertTrue("sources not found from ${moduleDir.path}", sources.isNotEmpty())
        val forbidden = listOf(
            "core.data", "core.sync", "androidx.room", "androidx.datastore", "androidx.work",
            "rememberSaveable", "SavedStateHandle", "rememberPagerState", "rememberLazyGridState",
            "android.util.Log", "println(", "FileOutputStream", "openFileOutput", "cacheDir", "filesDir",
            "DiskCache.Builder", "FileProvider", "ACTION_SEND", "ShortcutManager", "NotificationCompat",
            // v2: no persistent media cache, downloads, temp files, media sessions (notifications) or popups.
            "CacheDataSource", "SimpleCache", "DownloadService", "DownloadManager", "MediaSession", "createTempFile",
            "File(", "RandomAccessFile", "PopupWindow", "Dialog(", "ModalBottomSheet", "AlertDialog",
            "PlayerView", "SurfaceView", "AndroidExternalSurface",
            "AppWidget", "Glance", "ClipboardManager", "MediaStore",
        )
        for (file in sources) {
            val text = code(file)
            for (word in forbidden) {
                assertTrue("${file.name} must not use $word", !text.contains(word))
            }
        }
    }

    @Test
    fun roomModuleReferencesNoPrivateType() {
        val data = File(androidRoot, "core/data/src")
        val sources = kotlinSources(data)
        assertTrue("core:data sources not found", sources.isNotEmpty())
        val privateNames = listOf(
            "PrivateAsset", "PrivateAssetPage", "PrivateIds", "privateAssets", "privateThumb", "privatePreview",
            "privategallery", "PrivateItem", "PrivateImage",
        )
        for (file in sources) {
            val text = file.readText()
            for (name in privateNames) assertTrue("${file.name} references $name", !text.contains(name))
        }
    }

    @Test
    fun noPrivateEntryInShortcutsDashboardOrDeepLinks() {
        val app = File(androidRoot, "app/src/main")
        for (name in listOf("kotlin/app/cloudbridge/android/Shortcuts.kt", "kotlin/app/cloudbridge/android/Dashboard.kt")) {
            val text = File(app, name).readText()
            for (word in listOf("privategallery", "PrivateGallery", "privateOpen", "Hidden album")) {
                assertTrue("$name must not mention the private gallery ($word)", !text.contains(word))
            }
        }
        // Destinations reachable from shortcuts and intents are a fixed enum without a private entry.
        val shortcuts = File(app, "kotlin/app/cloudbridge/android/Shortcuts.kt").readText()
        val enumBody = shortcuts.substringAfter("enum class Destination").substringBefore(";")
        assertTrue(!enumBody.contains("PRIVATE", ignoreCase = true))
        val manifest = File(app, "AndroidManifest.xml").readText()
        assertTrue("no deep link may target private content", !manifest.contains("privategallery"))
    }
}
