// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.sync

import app.cloudbridge.android.core.data.settings.BackupPreferences
import app.cloudbridge.android.core.data.settings.BackupSources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class BackoffAndFilterTest {

    @Test
    fun backoff_doublesAndCaps() {
        val b = Backoff(baseMs = 30_000, maxMs = 6 * 3_600_000L)
        assertEquals(0L, b.ceilingMs(0))
        assertEquals(30_000L, b.ceilingMs(1))
        assertEquals(60_000L, b.ceilingMs(2))
        assertEquals(120_000L, b.ceilingMs(3))
        assertEquals(6 * 3_600_000L, b.ceilingMs(20))
        assertEquals(6 * 3_600_000L, b.ceilingMs(1_000)) // no overflow
    }

    @Test
    fun backoff_jitterStaysInUpperHalf_andHonoursRetryAfter() {
        val b = Backoff(baseMs = 1_000, random = Random(3))
        repeat(200) {
            val d = b.delayMs(4)
            assertTrue(d in 4_000..8_000)
        }
        assertEquals(60_000L, b.delayMs(1, retryAfterMs = 60_000))
    }

    private val camOnly = BackupSources()

    @Test
    fun filter_cameraByDefault() {
        assertTrue(FolderFilter.includes("DCIM/Camera/", false, camOnly))
        assertTrue(FolderFilter.includes("dcim/camera", false, camOnly))
        assertFalse(FolderFilter.includes("Pictures/Screenshots/", false, camOnly))
        assertFalse(FolderFilter.includes("Download/", false, camOnly))
        assertFalse(FolderFilter.includes("DCIM/CameraRoll/", false, camOnly))
        assertFalse(FolderFilter.includes(null, false, camOnly))
    }

    @Test
    fun filter_optionalSources() {
        val all = BackupSources(screenshots = true, downloads = true, whatsApp = true)
        assertTrue(FolderFilter.includes("Pictures/Screenshots/", false, all))
        assertTrue(FolderFilter.includes("DCIM/Screenshots/", false, all))
        assertTrue(FolderFilter.includes("Download/", false, all))
        assertTrue(FolderFilter.includes("Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Images/", false, all))
        assertTrue(FolderFilter.includes("Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Video/Sent/", true, all))
        assertFalse(FolderFilter.includes("Android/media/com.whatsapp/WhatsApp/Media/.Statuses/", false, all))
    }

    @Test
    fun filter_videosToggle() {
        assertTrue(FolderFilter.includes("DCIM/Camera/", true, camOnly))
        assertFalse(FolderFilter.includes("DCIM/Camera/", true, camOnly.copy(videos = false)))
        assertTrue(FolderFilter.includes("DCIM/Camera/", false, camOnly.copy(videos = false)))
    }

    @Test
    fun filter_customFoldersAndHiddenPaths() {
        val custom = BackupSources(camera = false, customFolders = setOf("/storage/emulated/0/Pictures/Instagram", "../etc"))
        assertTrue(FolderFilter.includes("Pictures/Instagram/", false, custom))
        assertFalse(FolderFilter.includes("DCIM/Camera/", false, custom))
        assertFalse(FolderFilter.includes("DCIM/Camera/.thumbnails/", false, camOnly))
        assertEquals("Pictures/Instagram/", FolderFilter.normalizeFolder("Pictures/Instagram"))
        assertNull(FolderFilter.normalizeFolder("../etc"))
        assertNull(FolderFilter.normalizeFolder("   "))
    }

    @Test
    fun filter_editorCopiesAreExcludedUnlessChosenExplicitly() {
        // The editor's Save as Copy output (Pictures/CloudBridge, Movies/CloudBridge) is never re-uploaded by default,
        // not even under a broad custom folder.
        val broad = BackupSources(screenshots = true, downloads = true, whatsApp = true,
            customFolders = setOf("Pictures", "Movies/", "/sdcard/"))
        for (p in listOf("Pictures/CloudBridge/", "pictures/cloudbridge/", "Movies/CloudBridge/", "Pictures/CloudBridge/sub/")) {
            assertFalse(p, FolderFilter.includes(p, p.startsWith("Movies", ignoreCase = true), broad))
        }
        assertTrue(FolderFilter.includes("Pictures/Other/", false, broad))
        // Choosing the folder explicitly backs it up (and only the folder chosen).
        val chosen = BackupSources(camera = false, customFolders = setOf("/storage/emulated/0/Pictures/CloudBridge"))
        assertTrue(FolderFilter.includes("Pictures/CloudBridge/", false, chosen))
        assertTrue(FolderFilter.includes("Pictures/CloudBridge/sub/", false, chosen))
        assertFalse(FolderFilter.includes("Movies/CloudBridge/", true, chosen))
        val sub = BackupSources(camera = false, customFolders = setOf("Movies/CloudBridge/Trips"))
        assertTrue(FolderFilter.includes("Movies/CloudBridge/Trips/", true, sub))
        assertFalse(FolderFilter.includes("Movies/CloudBridge/", true, sub))
        assertEquals(listOf("Pictures/CloudBridge/", "Movies/CloudBridge/"), FolderFilter.OWN_COPIES)
    }

    private fun media(path: String, addedMs: Long, video: Boolean = false) = DeviceMedia(
        contentUri = "content://x/$path$addedMs", mediaStoreId = addedMs, displayName = "f", mime = "image/jpeg",
        isVideo = video, sizeBytes = 10, capturedAtMs = addedMs, dateAddedMs = addedMs, relativePath = path,
    )

    @Test
    fun changeDetection_prefersGenerationThenModifiedTime() {
        val known = app.cloudbridge.android.core.data.db.UploadFingerprint(1, "u", modifiedAtMs = 1_000, generation = 5)
        assertFalse(DiscoveryPolicy.changed(known, media("DCIM/Camera/", 1).copy(modifiedAtMs = 2_000, generation = 5)))
        assertTrue(DiscoveryPolicy.changed(known, media("DCIM/Camera/", 1).copy(modifiedAtMs = 1_000, generation = 6)))
        val noGen = known.copy(generation = null)
        assertTrue(DiscoveryPolicy.changed(noGen, media("DCIM/Camera/", 1).copy(modifiedAtMs = 2_000)))
        assertFalse(DiscoveryPolicy.changed(noGen, media("DCIM/Camera/", 1).copy(modifiedAtMs = 1_000)))
        assertFalse(DiscoveryPolicy.changed(noGen.copy(modifiedAtMs = 0), media("DCIM/Camera/", 1).copy(modifiedAtMs = 5)))
    }

    @Test
    fun discovery_onlyNewMediaUntilUserOptsIntoExisting() {
        val items = listOf(media("DCIM/Camera/", 500), media("DCIM/Camera/", 1_500), media("Download/", 2_000))
        val newOnly = BackupPreferences(enabled = true, baselineEpochMs = 1_000)
        assertEquals(listOf(1_500L), DiscoveryPolicy.select(items, newOnly).map { it.dateAddedMs })

        val existingAll = newOnly.copy(existingFromEpochMs = 0)
        assertEquals(listOf(500L, 1_500L), DiscoveryPolicy.select(items, existingAll).map { it.dateAddedMs })

        val fromDate = newOnly.copy(existingFromEpochMs = 800)
        assertEquals(800L, fromDate.discoveryCutoffEpochMs)
        assertEquals(listOf(1_500L), DiscoveryPolicy.select(items, fromDate).map { it.dateAddedMs })
    }
}
