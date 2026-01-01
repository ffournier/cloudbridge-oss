// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.sync

import android.annotation.SuppressLint
import app.cloudbridge.android.core.data.settings.BackupSources

/**
 * Decides whether a MediaStore item belongs to the folders the user chose to back up. Pure logic over
 * `MediaStore.MediaColumns.RELATIVE_PATH` (for example `DCIM/Camera/`).
 */
object FolderFilter {
    val CAMERA = listOf("DCIM/Camera/")
    val SCREENSHOTS = listOf("Pictures/Screenshots/", "DCIM/Screenshots/")
    val DOWNLOADS = listOf("Download/", "Downloads/")
    val WHATSAPP = listOf(
        "Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Images/",
        "Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Video/",
        "WhatsApp/Media/WhatsApp Images/",
        "WhatsApp/Media/WhatsApp Video/",
    )

    /**
     * `Pictures/Instagram` -> `Pictures/Instagram/`; rejects parent references. The `/sdcard/` literal is only
     * stripped from user-typed text so it can be compared with RELATIVE_PATH; no file path is ever opened.
     */
    @SuppressLint("SdCardPath")
    fun normalizeFolder(input: String): String? {
        var p = input.trim().replace('\\', '/')
        p = p.removePrefix("/storage/emulated/0/").removePrefix("/sdcard/").trimStart('/')
        if (p.isEmpty() || p.split('/').any { it == ".." }) return null
        if (!p.endsWith("/")) p += "/"
        return p
    }

    fun prefixesFor(sources: BackupSources): List<String> = buildList {
        if (sources.camera) addAll(CAMERA)
        if (sources.screenshots) addAll(SCREENSHOTS)
        if (sources.downloads) addAll(DOWNLOADS)
        if (sources.whatsApp) addAll(WHATSAPP)
        sources.customFolders.mapNotNullTo(this) { normalizeFolder(it) }
    }

    /**
     * Where the editor saves its copies (`:feature:editor` ExportPlanning: Pictures/CloudBridge, Movies/CloudBridge).
     * They are derived from photos that already live in the library, so backup never re-uploads them unless the user
     * explicitly adds one of these folders (or a folder inside them) as a custom folder. A broader custom folder such
     * as `Pictures/` does not count as that choice.
     */
    val OWN_COPIES = listOf("Pictures/CloudBridge/", "Movies/CloudBridge/")

    fun includes(relativePath: String?, isVideo: Boolean, sources: BackupSources): Boolean {
        if (isVideo && !sources.videos) return false
        val path = relativePath?.let { normalizeFolder(it) } ?: return false
        // Hidden folders (".thumbnails", WhatsApp ".Statuses", trash) are never backed up.
        if (path.split('/').any { it.startsWith('.') }) return false
        val own = OWN_COPIES.firstOrNull { path.startsWith(it, ignoreCase = true) }
        if (own != null) {
            return sources.customFolders.mapNotNull { normalizeFolder(it) }
                .any { it.startsWith(own, ignoreCase = true) && path.startsWith(it, ignoreCase = true) }
        }
        return prefixesFor(sources).any { path.startsWith(it, ignoreCase = true) }
    }
}
