// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Every variant (src/test): the static packaging rules of the Hidden album since 0.4.0 (docs/architecture.md §4a).
 * - :feature:private is declared exactly once, in a loop over `hiddenAlbumBuildTypes = listOf("release", "beta")`;
 * - PRIVATE_GALLERY_ENABLED is false in defaultConfig, true only in the release block (beta inherits it through
 *   initWith), and debug never sets it;
 * - the host code lives only in src/hiddenAlbum, a source set of exactly those build types;
 * - the stable applicationId is unchanged and the release build type adds no suffix (same app, in-place update).
 * The runtime side is PrivateGalleryDisabledTest (debug) and HiddenAlbumGateTest (release, beta).
 */
class HiddenAlbumPackagingTest {
    private val appDir = File(".").canonicalFile

    private fun code(file: File): String = file.readLines()
        .filterNot { val t = it.trimStart(); t.startsWith("//") || t.startsWith("*") || t.startsWith("/*") }
        .joinToString("\n") { it.substringBefore(" // ") }

    private val build by lazy { code(File(appDir, "build.gradle.kts")) }

    private fun block(header: String): String {
        val start = build.indexOf(header)
        assertTrue("$header not found", start >= 0)
        val open = build.indexOf('{', start)
        var depth = 0
        for (i in open until build.length) {
            when (build[i]) {
                '{' -> depth++
                '}' -> if (--depth == 0) return build.substring(open, i + 1)
            }
        }
        return build.substring(open)
    }

    @Test
    fun theModuleIsDeclaredOnceForExactlyReleaseAndBeta() {
        assertTrue(build.contains("val hiddenAlbumBuildTypes = listOf(\"release\", \"beta\")"))
        val refs = build.lines().map { it.trim() }.filter { it.contains(":feature:private") }
        assertEquals(listOf("\"\${bt}Implementation\"(project(\":feature:private\"))"), refs)
        val loop = Regex("""for \(bt in hiddenAlbumBuildTypes\) \{\s*"\$\{bt}Implementation"\(project\(":feature:private"\)\)""")
        assertTrue("the declaration must be inside the hiddenAlbumBuildTypes loop", loop.containsMatchIn(block("dependencies {")))
        // No other configuration names the module or the debug build type gets it some other way.
        assertFalse(build.contains("debugImplementation(project(\":feature:private\"))"))
        assertFalse(build.contains("\"debugImplementation\""))
    }

    @Test
    fun theFlagIsOnOnlyInRelease_InheritedByBeta_NeverInDebug() {
        assertTrue(block("defaultConfig {").contains("buildConfigField(\"boolean\", \"PRIVATE_GALLERY_ENABLED\", \"false\")"))
        assertEquals(1, Regex("PRIVATE_GALLERY_ENABLED\", \"true\"").findAll(build).count())
        assertTrue(block("release {").contains("PRIVATE_GALLERY_ENABLED\", \"true\""))
        assertFalse(block("debug {").contains("PRIVATE_GALLERY_ENABLED"))
        assertTrue(block("create(\"beta\")").contains("initWith(getByName(\"release\"))"))
    }

    @Test
    fun hostSourceSetBelongsToExactlyThoseBuildTypes() {
        val sets = block("sourceSets {")
        assertTrue(sets.contains("for (bt in hiddenAlbumBuildTypes)"))
        assertTrue(sets.contains("getByName(bt).kotlin.directories += \"src/hiddenAlbum/kotlin\""))
        assertEquals(1, Regex("src/hiddenAlbum/kotlin").findAll(build).count())
        assertFalse(sets.contains("getByName(\"debug\")"))
        // Debug has its own NoVariantExtension; nothing else provides `variantExtension`.
        val providers = File(appDir, "src").walkTopDown()
            .filter { it.isFile && it.extension == "kt" && !it.path.contains("${File.separator}src${File.separator}test") }
            .filter { code(it).contains("internal val variantExtension") }
            .map { it.relativeTo(File(appDir, "src")).path.substringBefore(File.separator) }
            .sorted().toList()
        assertEquals(listOf("debug", "hiddenAlbum"), providers)
    }

    @Test
    fun stableIdentityAndVersionForTheInPlaceUpdate() {
        val dc = block("defaultConfig {")
        assertTrue(dc.contains("applicationId = \"app.cloudbridge.android\""))
        assertTrue(dc.contains("versionCode = 11"))
        assertTrue(dc.contains("versionName = \"0.4.1\""))
        val release = block("release {")
        assertFalse("the stable app keeps its applicationId", release.contains("applicationIdSuffix"))
        assertFalse(release.contains("versionNameSuffix"))
        assertTrue(release.contains("isMinifyEnabled = true"))
        assertTrue(release.contains("signingConfig = signingConfigs.findByName(\"release\")"))
        // Write-back stays off everywhere: one declaration, false, and no build type overrides it.
        assertEquals(1, Regex("WRITE_BACK_ENABLED").findAll(build).count())
        assertTrue(build.contains("buildConfigField(\"boolean\", \"WRITE_BACK_ENABLED\", \"false\")"))
    }
}
