// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Parsing and validation of the Open-source licences catalogue (synthetic JSON only). */
class LicenceCatalogTest {
    private fun catalog(
        schema: Int = 1,
        appKey: String = "AGPL-3.0-only",
        libKeys: String = "\"Apache-2.0\"",
        textAsset: String = "\"licenses/Apache-2.0.txt\"",
        extraLicence: String = "",
    ) = """
        {
          "schemaVersion": $schema,
          "app": {"name": "CloudBridge", "licenseKey": "$appKey", "notice": "Free software.",
                  "sourceUrl": "https://github.com/ft-dev-org/cloudbridge-oss", "sourceUrlIsPlaceholder": true},
          "licenses": [
            {"key": "AGPL-3.0-only", "spdxId": "AGPL-3.0-only", "name": "GNU AGPL v3.0 only",
             "url": "https://www.gnu.org/licenses/agpl-3.0.html", "textAsset": "licenses/AGPL-3.0-only.txt"},
            {"key": "Apache-2.0", "spdxId": "Apache-2.0", "name": "Apache License 2.0",
             "url": "https://www.apache.org/licenses/LICENSE-2.0", "textAsset": $textAsset},
            {"key": "CC-BY-4.0", "spdxId": "CC-BY-4.0", "name": "CC BY 4.0",
             "url": "https://creativecommons.org/licenses/by/4.0/legalcode", "textAsset": null}
            $extraLicence
          ],
          "libraries": [
            {"name": "Core", "coordinates": "androidx.core:core", "version": "1.15.0", "licenseKeys": [$libKeys],
             "url": "https://cs.android.com", "copyright": "The Android Open Source Project", "futureField": 1},
            {"name": "GeoNames", "version": "operator data", "licenseKeys": ["CC-BY-4.0"],
             "notice": "Contains data from GeoNames (https://www.geonames.org)"}
          ]
        }
    """.trimIndent()

    @Test
    fun parsesAppLibrariesAndLicences() {
        val c = LicenceCatalog.parse(catalog())
        assertEquals("CloudBridge", c.app.name)
        assertTrue(c.app.sourceUrlIsPlaceholder)
        assertEquals("https://github.com/ft-dev-org/cloudbridge-oss", c.app.sourceUrl)
        assertEquals(2, c.libraries.size)
        val core = c.libraries[0]
        assertEquals("androidx.core:core", core.coordinates)
        assertEquals("Apache License 2.0", c.licenceLine(core))
        assertEquals("licenses/Apache-2.0.txt", c.licencesOf(core).single().textAsset)
    }

    @Test
    fun optionalFieldsDefaultAndUnknownFieldsAreIgnored() {
        val geo = LicenceCatalog.parse(catalog()).libraries[1]
        assertEquals("", geo.coordinates)
        assertEquals("", geo.url)
        assertEquals("", geo.copyright)
        assertTrue(geo.notice.startsWith("Contains data from GeoNames"))
    }

    @Test
    fun linkOnlyLicenceHasNoText() {
        val c = LicenceCatalog.parse(catalog())
        assertNull(c.licence("CC-BY-4.0")!!.textAsset)
        assertNull(c.licence("does-not-exist"))
    }

    @Test
    fun multipleLicencesAreJoinedInOrder() {
        val c = LicenceCatalog.parse(catalog(libKeys = "\"Apache-2.0\", \"CC-BY-4.0\""))
        assertEquals("Apache License 2.0, CC BY 4.0", c.licenceLine(c.libraries[0]))
    }

    @Test
    fun rejectsUnknownSchema() {
        assertThrows(IllegalArgumentException::class.java) { LicenceCatalog.parse(catalog(schema = 2)) }
    }

    @Test
    fun rejectsUnknownLibraryLicence() {
        assertThrows(IllegalArgumentException::class.java) { LicenceCatalog.parse(catalog(libKeys = "\"GPL-2.0-only\"")) }
    }

    @Test
    fun rejectsLibraryWithoutLicence() {
        assertThrows(IllegalArgumentException::class.java) { LicenceCatalog.parse(catalog(libKeys = "")) }
    }

    @Test
    fun rejectsUnknownAppLicence() {
        assertThrows(IllegalArgumentException::class.java) { LicenceCatalog.parse(catalog(appKey = "MIT")) }
    }

    @Test
    fun rejectsDuplicateKeys() {
        val dup = """, {"key": "Apache-2.0", "spdxId": "Apache-2.0", "name": "again", "url": ""}"""
        assertThrows(IllegalArgumentException::class.java) { LicenceCatalog.parse(catalog(extraLicence = dup)) }
    }

    @Test
    fun rejectsTextAssetsOutsideTheLicenceFolder() {
        for (bad in listOf("\"../secrets.txt\"", "\"third_party_licenses.json\"", "\"licenses/../x.txt\"", "\"licenses\\\\x.txt\"")) {
            assertThrows(bad, IllegalArgumentException::class.java) { LicenceCatalog.parse(catalog(textAsset = bad)) }
        }
    }

    @Test
    fun rejectsMalformedJson() {
        assertThrows(IllegalArgumentException::class.java) { LicenceCatalog.parse("{\"schemaVersion\": 1") }
        assertThrows(IllegalArgumentException::class.java) { LicenceCatalog.parse("{\"schemaVersion\": 1}") }
    }

    @Test
    fun placeholderFlagDefaultsToFalse() {
        val json = catalog().replace(", \"sourceUrlIsPlaceholder\": true", "")
        assertFalse(LicenceCatalog.parse(json).app.sourceUrlIsPlaceholder)
    }
}
