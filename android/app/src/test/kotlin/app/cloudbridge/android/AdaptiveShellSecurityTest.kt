// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Adaptive shell rules (docs/UX_FOLD.md §Security): FLAG_SECURE and the visibility expiry gate apply in
 * every pane, window and posture, and shell surfaces outside Photos never show photos. Source-level checks, like
 * PrivateGalleryDisabledTest; Gradle runs unit tests with `app/` as the working directory.
 */
class AdaptiveShellSecurityTest {
    private val androidRoot = File(".").canonicalFile.parentFile
    private val photosDir = File(androidRoot, "feature/photos/src/main/kotlin/app/cloudbridge/android/feature/photos")
    private val route = File(photosDir, "PhotosRoute.kt").readText()

    private fun body(source: String, signature: String): String {
        val start = source.indexOf(signature)
        assertTrue("$signature not found", start >= 0)
        var depth = 0
        // Multi-line signatures end with "\n) {"; default lambdas inside the parameter list are skipped that way.
        val end = source.indexOf("\n) {", start).takeIf { it >= 0 } ?: source.indexOf(") {", start)
        var i = source.indexOf('{', end)
        val open = i
        while (i < source.length) {
            when (source[i]) {
                '{' -> depth++
                '}' -> if (--depth == 0) return source.substring(open, i + 1)
            }
            i++
        }
        error("unbalanced $signature")
    }

    @Test
    fun scaffoldIsComposedOnlyAfterTheGateAndSecureFlags() {
        val gate = body(route, "fun PhotosRoute(")
        val secure = gate.indexOf("SecureScreen()")
        val noRecents = gate.indexOf("NoRecentsScreenshot()")
        val content = gate.indexOf("PhotosContent(")
        assertTrue(secure in 0 until content)
        assertTrue(noRecents in 0 until content)
        // Every non-Allowed state returns before the content.
        for (state in listOf("PhotosAccess.Checking", "PhotosAccess.Expired", "PhotosAccess.WipeFailed", "PhotosAccess.Unconfirmed", "blockedNow")) {
            val at = gate.indexOf("$state ->")
            assertTrue("$state handled", at in 0 until content)
            assertTrue("$state returns", gate.indexOf("return", at) in at until content)
        }
    }

    @Test
    fun everyPaneIsPrivateToTheGatedScaffold() {
        // Panes that bind photos must not be callable from outside PhotosRoute.kt (which would bypass the gate).
        val panes = listOf("SinglePane", "PredictiveViewer", "ColumnsPane", "DetailPane", "InfoPanel", "TabletopPane", "TabletopDeck", "Filmstrip", "GridPane", "LibraryPane", "AlbumCover", "PhotosContent")
        for (p in panes) {
            assertTrue("$p must be private", Regex("""private fun $p\(""").containsMatchIn(route))
        }
    }

    @Test
    fun viewerKeepsItsOwnSecureFlag() {
        val viewer = File(photosDir, "Viewer.kt").readText()
        assertTrue(body(viewer, "internal fun Viewer(").contains("SecureScreen()"))
    }

    @Test
    fun shellSurfacesShowNoPhotos() {
        // Dashboard, shortcuts and the activity shell show status only: no image loading of library content.
        val appSrc = File(androidRoot, "app/src/main/kotlin/app/cloudbridge/android")
        for (name in listOf("Dashboard.kt", "Shortcuts.kt")) {
            val text = File(appSrc, name).readText()
            assertFalse("$name must not load images", text.contains("AsyncImage") || text.contains("LocalHubImageLoader") || text.contains("thumbUrl"))
        }
        val activity = File(appSrc, "MainActivity.kt").readText()
        assertFalse(activity.contains("AsyncImage"))
    }

    @Test
    fun adaptiveAndDesignSystemModulesHoldNoAssetData() {
        for (module in listOf("core/adaptive", "core/designsystem")) {
            val dir = File(androidRoot, "$module/src/main")
            val sources = dir.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
            assertTrue(sources.isNotEmpty())
            for (f in sources) {
                val t = f.readText()
                assertFalse("${f.name} must not load images", t.contains("AsyncImage") || t.contains("ImageLoader"))
                assertFalse("${f.name} must not touch the network", t.contains("okhttp") || t.contains("HubApi"))
            }
        }
    }
}
