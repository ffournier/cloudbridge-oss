// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.settings

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * The catalogue behind Settings > Open-source licences: the app's own licence, every third-party library in the APK
 * (and the data it displays) and the licence texts. Generated into `assets/third_party_licenses.json` by
 * `tools/licenses/generate.py` from the release runtime classpath; never edited by hand.
 */
@Serializable
data class LicenceCatalog(
    val schemaVersion: Int,
    val app: AppLicence,
    val licenses: List<LicenceText>,
    val libraries: List<LibraryLicence>,
) {
    fun licence(key: String): LicenceText? = licenses.firstOrNull { it.key == key }

    /** The licences of [library], in the catalogue's order of keys. Every key resolves (checked by [parse]). */
    fun licencesOf(library: LibraryLicence): List<LicenceText> = library.licenseKeys.mapNotNull(::licence)

    /** Short licence line for a list row, e.g. "Apache License 2.0" or "Apache License 2.0, BSD 3-Clause License". */
    fun licenceLine(library: LibraryLicence): String = licencesOf(library).joinToString(", ") { it.name }

    companion object {
        const val ASSET = "third_party_licenses.json"
        const val SCHEMA_VERSION = 1
        /** Licence texts live in this asset folder only; nothing else may be opened through the catalogue. */
        const val TEXT_FOLDER = "licenses/"

        private val json = Json { ignoreUnknownKeys = true }

        /**
         * Parses and validates the catalogue. Throws [IllegalArgumentException] (which includes kotlinx.serialization's
         * SerializationException) when the JSON is malformed, the schema version is unknown, a key is duplicated or
         * missing, or a text asset points outside [TEXT_FOLDER].
         */
        fun parse(text: String): LicenceCatalog {
            val catalog = json.decodeFromString(serializer(), text)
            require(catalog.schemaVersion == SCHEMA_VERSION) { "Unsupported licence catalogue schema ${catalog.schemaVersion}" }
            val keys = catalog.licenses.map { it.key }
            require(keys.size == keys.toSet().size) { "Duplicate licence key" }
            require(catalog.app.licenseKey in keys) { "Unknown app licence ${catalog.app.licenseKey}" }
            catalog.licenses.forEach { l ->
                l.textAsset?.let { path ->
                    require(path.startsWith(TEXT_FOLDER) && ".." !in path && !path.contains('\\')) { "Licence text outside $TEXT_FOLDER: $path" }
                }
            }
            catalog.libraries.forEach { lib ->
                require(lib.licenseKeys.isNotEmpty()) { "${lib.name} has no licence" }
                lib.licenseKeys.forEach { require(it in keys) { "${lib.name} refers to unknown licence $it" } }
            }
            return catalog
        }
    }
}

@Serializable
data class AppLicence(
    val name: String,
    val licenseKey: String,
    val notice: String,
    val sourceUrl: String,
    /** True while [sourceUrl] is a placeholder (the public repository does not exist yet). */
    val sourceUrlIsPlaceholder: Boolean = false,
)

@Serializable
data class LicenceText(
    val key: String,
    val spdxId: String,
    val name: String,
    val url: String,
    /** Asset path of the full text, or null where a link satisfies the licence (CC BY 4.0). */
    val textAsset: String? = null,
)

@Serializable
data class LibraryLicence(
    val name: String,
    /** Maven coordinates (group:artifact); empty for material embedded in another library, and for data. */
    val coordinates: String = "",
    val version: String,
    val licenseKeys: List<String>,
    val url: String = "",
    val copyright: String = "",
    /** Attribution or remark that must be shown with the entry (e.g. the GeoNames attribution). */
    val notice: String = "",
)
