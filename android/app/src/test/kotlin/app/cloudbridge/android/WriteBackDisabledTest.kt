// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Write-back to Apple Photos (favourite, add to album, create album, apply or revert an
 * edit, save a copy into the Mac library) ships DISABLED in every build, stable and beta, with no UI or setting that
 * could enable it. Save as Copy (a new file on the phone) is the only edit save users can reach.
 *
 * Also pins the beta build type: its own application id, label and icon next to the unchanged stable id.
 * Gradle runs unit tests with the module directory (`app/`) as the working directory.
 */
class WriteBackDisabledTest {
    private val appDir = File(".").canonicalFile
    private val androidRoot = appDir.parentFile

    private fun code(file: File): String = file.readLines()
        .filterNot { val t = it.trimStart(); t.startsWith("//") || t.startsWith("*") || t.startsWith("/*") }
        .joinToString("\n") { it.substringBefore(" // ") }

    private fun productionSources(): List<File> = androidRoot.walkTopDown()
        .onEnter { d -> d.name != "build" && d.name != "test" && d.name != "androidTest" && !d.name.startsWith(".") }
        .filter { it.isFile && (it.extension == "kt" || it.extension == "xml") && it.path.contains("${File.separator}src${File.separator}") }
        .toList()

    @Test
    fun buildFlagIsOffInEveryBuild() {
        assertFalse(BuildConfig.WRITE_BACK_ENABLED)
        val build = code(File(appDir, "build.gradle.kts"))
        assertTrue(build.contains("WRITE_BACK_ENABLED\", \"false\""))
        assertFalse("no build type or flavour may turn write-back on", build.contains("WRITE_BACK_ENABLED\", \"true\""))
    }

    @Test
    fun noWriteBackRequestExistsInAnyProductionSource() {
        val sources = productionSources()
        assertTrue("found no production sources under $androidRoot", sources.size > 50)
        // The task kinds and routes of the docs/api-reference.md §7a / §8 drafts. None may be sent by the app in this release.
        val forbidden = listOf(
            "set_favorite", "add_to_album", "create_album", "edits.apply", "edits.revert", "save_copy",
            "write-back/", "writeback/", "/write", "WRITE_BACK_ENABLED\", \"true",
        )
        val offenders = sources.flatMap { f ->
            val text = code(f)
            forbidden.filter { text.contains(it) }.map { "${f.relativeTo(androidRoot)}: $it" }
        }
        assertTrue("write-back requests found:\n" + offenders.joinToString("\n"), offenders.isEmpty())
    }

    @Test
    fun noWriteBackControlIsShown() {
        // No button, menu entry or setting for an Apple Photos write (a disabled placeholder included).
        val ui = listOf("feature/photos", "feature/editor", "feature/settings", "feature/search")
            .flatMap { File(androidRoot, "$it/src/main").walkTopDown().filter { f -> f.isFile && f.extension == "kt" }.toList() }
        assertTrue(ui.size > 20)
        val forbidden = listOf("Add to album", "LibraryAdd", "Apply to Apple Photos", "Apply to Photos", "Revert in Photos",
            "Enable write-back", "write-back is off", "WriteBack")
        for (f in ui) {
            val text = code(f)
            for (w in forbidden) assertFalse("${f.name} shows a write-back control ($w)", text.contains(w))
        }
    }

    @Test
    fun betaBuildTypeHasItsOwnIdentityAndTheStableIdIsUnchanged() {
        val build = code(File(appDir, "build.gradle.kts"))
        assertTrue(build.contains("applicationId = \"app.cloudbridge.android\""))
        val start = build.indexOf("create(\"beta\")")
        assertTrue("beta build type missing", start >= 0)
        val open = build.indexOf('{', start)
        var depth = 0
        var end = open
        while (end < build.length) {
            when (build[end]) { '{' -> depth++; '}' -> if (--depth == 0) break }
            end++
        }
        val beta = build.substring(open, end + 1)
        assertTrue(beta.contains("applicationIdSuffix = \".beta\""))
        assertTrue(beta.contains("versionNameSuffix = \"-beta."))
        assertTrue(beta.contains("matchingFallbacks += listOf(\"release\")"))
        // Signed with the release key; the debug key only on an explicit opt-in, and the package task fails closed.
        assertTrue(beta.contains("signingConfigs.findByName(\"release\")"))
        assertTrue(beta.contains("takeIf { allowDebugSignedBeta }"))
        assertTrue(build.contains("!hasReleaseSigning && !allowDebugSignedBeta"))
        val label = File(appDir, "src/beta/res/values/strings.xml").readText()
        assertTrue(label.contains("<string name=\"app_name\">CloudBridge Beta</string>"))
        val stableIcon = File(appDir, "src/main/res/drawable/ic_launcher_foreground.xml").readText()
        val betaIcon = File(appDir, "src/beta/res/drawable/ic_launcher_foreground.xml").readText()
        assertFalse("the beta launcher icon must differ from the stable one", stableIcon == betaIcon)
        assertEquals("CloudBridge", Regex("<string name=\"app_name\">([^<]*)</string>")
            .find(File(appDir, "src/main/res/values/strings.xml").readText())?.groupValues?.get(1))
    }
}
