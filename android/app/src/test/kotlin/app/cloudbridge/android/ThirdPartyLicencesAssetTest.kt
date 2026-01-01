// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android

import app.cloudbridge.android.feature.settings.LicenceCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The generated catalogue behind Settings > Open-source licences (assets/third_party_licenses.json, written by
 * tools/licenses/generate.py) parses, carries the required attributions and ships every licence text it names.
 * It lives in src/main, so every build type has it. Gradle runs unit tests with `app/` as the working directory.
 */
class ThirdPartyLicencesAssetTest {
    private val assets = File("src/main/assets")
    private val catalog = LicenceCatalog.parse(File(assets, LicenceCatalog.ASSET).readText())

    @Test
    fun ownLicenceAndSourceLocationAreShown() {
        assertEquals("CloudBridge", catalog.app.name)
        assertEquals("AGPL-3.0-only", catalog.app.licenseKey)
        assertTrue(catalog.app.notice.contains("version 3 of the License only"))
        assertEquals("https://github.com/ft-dev-org/cloudbridge-oss", catalog.app.sourceUrl)
        assertFalse(catalog.app.sourceUrlIsPlaceholder)
    }

    @Test
    fun requiredAttributionsArePresent() {
        val geo = catalog.libraries.single { it.name == "GeoNames" }
        assertEquals(listOf("CC-BY-4.0"), geo.licenseKeys)
        assertTrue(geo.notice.contains("Contains data from GeoNames (https://www.geonames.org)"))
        assertTrue(geo.notice.contains("CC BY 4.0"))
        val libyuv = catalog.libraries.single { it.name == "libyuv" }
        assertTrue(libyuv.copyright.contains("The LibYuv Project Authors"))
        assertTrue(catalog.libraries.any { it.name == "Public Suffix List" && it.licenseKeys == listOf("MPL-2.0") })
        val cameraCore = catalog.libraries.single { it.coordinates == "androidx.camera:camera-core" }
        assertEquals(listOf("Apache-2.0", "BSD-3-Clause-libyuv"), cameraCore.licenseKeys)
    }

    @Test
    fun everyLicenceTextIsBundled() {
        for (licence in catalog.licenses) {
            val path = licence.textAsset ?: continue
            val text = File(assets, path)
            assertTrue("missing $path", text.isFile && text.length() > 500)
        }
        val needsText = catalog.licenses.filter { it.key != "CC-BY-4.0" }
        assertTrue(needsText.all { it.textAsset != null })
        assertTrue(File(assets, "licenses/AGPL-3.0-only.txt").readText().contains("GNU AFFERO GENERAL PUBLIC LICENSE"))
    }

    @Test
    fun listsTheRuntimeLibraries() {
        assertTrue(catalog.libraries.size > 150)
        val coords = catalog.libraries.map { it.coordinates }.toSet()
        for (c in listOf("org.jetbrains.kotlin:kotlin-stdlib", "com.squareup.okhttp3:okhttp", "com.google.zxing:core",
            "androidx.compose.material3:material3", "io.coil-kt.coil3:coil")) {
            assertTrue("missing $c", c in coords)
        }
        // Bills of materials carry no code and are not listed.
        assertTrue(coords.none { it.endsWith("-bom") })
    }
}
