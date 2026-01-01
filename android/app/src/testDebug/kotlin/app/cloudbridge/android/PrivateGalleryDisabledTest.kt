// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * DEBUG build only (src/testDebug). Since 0.4.0 the Hidden album is packaged into the release and beta build types;
 * debug builds must contain none of it: the flag is off, the module is not on the classpath, no extra pairing key is
 * registered, and the debug source set does not name it. The static, all-variant packaging rules are in
 * HiddenAlbumPackagingTest. Gradle runs unit tests with the module directory (`app/`) as the working directory.
 */
class PrivateGalleryDisabledTest {
    private val appDir = File(".").canonicalFile

    private fun code(file: File): String = file.readLines()
        .filterNot { val t = it.trimStart(); t.startsWith("//") || t.startsWith("*") || t.startsWith("/*") }
        .joinToString("\n") { it.substringBefore(" // ") }

    @Test
    fun buildFlagIsOff() {
        assertFalse(BuildConfig.PRIVATE_GALLERY_ENABLED)
    }

    @Test
    fun privateClassesAreNotOnTheDebugClasspath() {
        for (cls in listOf(
            "app.cloudbridge.android.feature.privategallery.PrivateGalleryKt",
            "app.cloudbridge.android.feature.privategallery.PrivateGalleryKeyStore",
            "app.cloudbridge.android.feature.privategallery.PrivateHubClient",
        )) {
            assertFalse("$cls must not be packaged into debug", runCatching { Class.forName(cls) }.isSuccess)
        }
    }

    @Test
    fun debugVariantAddsNothing() {
        assertTrue(variantExtension === NoVariantExtension)
        assertTrue(variantExtension.libraryEntries { }.isEmpty())
        // No extra pairing key: a debug pairing never sends the Hidden album key field.
        assertTrue(variantExtension.pairingKeySlot(android.content.ContextWrapper(null)) == null)
    }

    @Test
    fun debugSourcesDoNotNameTheModule() {
        val sources = File(appDir, "src/debug").walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        assertTrue(sources.isNotEmpty())
        for (f in sources) {
            val t = code(f)
            for (w in listOf("privategallery", "PrivateGallery", "HiddenAlbum", "pairingKeySlot")) {
                assertFalse("${f.name} must not reference $w", t.contains(w))
            }
        }
    }
}
