// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.data.photos

import app.cloudbridge.android.core.data.visibility.PurgedIds
import app.cloudbridge.android.core.network.HubApi
import app.cloudbridge.android.core.network.HubApiClient
import app.cloudbridge.android.core.network.HubHttpException
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Review M2 (purge races), final review M4 (cached previews revalidated before rendering) and L4 (partial downloads
 * and sidecars purged). Synthetic bytes only.
 */
class MediaPurgeRaceTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val server = MockWebServer()

    @After
    fun tearDown() = server.shutdown()

    private val cached = byteArrayOf(1, 2, 3)

    private fun media(purged: PurgedIds = PurgedIds(), api: HubApi? = null) =
        MediaRepository({ api }, tmp.newFolder(), purgedIds = purged)

    /** A cached preview of A1 with its ETag sidecar, as a previous download leaves it. */
    private fun MediaRepository.seed(id: String = "A1", etag: String? = "\"e1\""): File {
        val file = File(previewDir, MediaRepository.safeName(id) + ".jpg").apply { writeBytes(cached) }
        if (etag != null) File(previewDir, file.name + ".etag").writeText(etag)
        return file
    }

    private fun hub() = HubApiClient(server.url("/"), OkHttpClient())

    @Test
    fun cachedPreviewOfAPurgedId_isDeletedAndNeverHandedOut() = runTest {
        val purged = PurgedIds()
        val repo = media(purged)
        val file = repo.seed()
        purged.addAll(listOf("A1"))
        assertEquals(listOf<MediaLoad>(MediaLoad.Failed(MediaRepository.GONE)), repo.preview("A1").toList())
        assertFalse(file.exists())
        assertFalse(File(repo.previewDir, file.name + ".etag").exists())
    }

    @Test
    fun aWriteThatFinishesAfterThePurge_isDeletedAgain() {
        val purged = PurgedIds()
        val repo = media(purged)
        val written = File(repo.previewDir, "late.jpg").apply { writeBytes(byteArrayOf(9)) }
        assertEquals(written, repo.discardIfPurged("B2", written))
        purged.addAll(listOf("B2"))
        try {
            repo.discardIfPurged("B2", written)
            fail("must report the item as gone")
        } catch (e: HubHttpException) {
            assertEquals(404, e.status)
        }
        assertFalse(written.exists())
    }

    @Test
    fun purgeFiles_removesThePreviewItsPartialDownloadAndSidecar_L4() {
        val repo = media()
        val file = repo.seed()
        val part = File(repo.previewDir, file.name + ".part").apply { writeBytes(byteArrayOf(7)) }
        val shared = File(repo.shareDir, "IMG_0001.HEIC.part").apply { writeBytes(byteArrayOf(8)) }
        repo.purgeFiles(setOf("A1"))
        assertFalse(file.exists() || part.exists() || File(repo.previewDir, file.name + ".etag").exists() || shared.exists())
    }

    @Test
    fun cachedPreview_isRevalidatedBeforeRendering_304Reuses_M4() = runTest {
        server.enqueue(MockResponse().setResponseCode(304).setHeader("ETag", "\"e1\""))
        val repo = media(api = hub())
        val file = repo.seed()
        val states = repo.preview("A1").toList()
        assertEquals(listOf<MediaLoad>(MediaLoad.Ready(file)), states)
        assertArrayEquals(cached, file.readBytes())
        val req = server.takeRequest()
        assertEquals("/api/v1/assets/A1/preview", req.path)
        assertEquals("\"e1\"", req.getHeader("If-None-Match"))
    }

    @Test
    fun revalidation404_deletesTheCachedPreview_M4() = runTest {
        server.enqueue(MockResponse().setResponseCode(404).setBody("""{"error":{"code":"not_found","message":""}}"""))
        val repo = media(api = hub())
        val file = repo.seed()
        assertEquals(listOf<MediaLoad>(MediaLoad.Failed(MediaRepository.GONE)), repo.preview("A1").toList())
        assertFalse(file.exists())
    }

    @Test
    fun revalidation200_replacesTheBytesAndETag_M4() = runTest {
        val fresh = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 9)
        server.enqueue(MockResponse().setHeader("ETag", "\"e2\"").setHeader("Content-Type", "image/jpeg").setBody(Buffer().write(fresh)))
        val repo = media(api = hub())
        val file = repo.seed(etag = null) // a legacy copy without a sidecar is revalidated too
        repo.preview("A1").toList()
        assertArrayEquals(fresh, file.readBytes())
        assertEquals("\"e2\"", File(repo.previewDir, file.name + ".etag").readText())
    }

    @Test
    fun offline_fallsBackToTheCachedPreview_theExpiryGateDecides_M4() = runTest {
        val dead = MockWebServer().apply { start() }
        val api = HubApiClient(dead.url("/"), OkHttpClient())
        dead.shutdown() // hub unreachable
        val repo = media(api = api)
        val file = repo.seed()
        assertEquals(listOf<MediaLoad>(MediaLoad.Ready(file)), repo.preview("A1").toList())
        // …and when the gate says blocked, nothing at all is handed out.
        val blocked = MediaRepository({ api }, tmp.newFolder(), visibilityBlocked = { true })
        blocked.seed()
        assertEquals(listOf<MediaLoad>(MediaLoad.Failed(MediaRepository.BLOCKED)), blocked.preview("A1").toList())
        assertTrue(file.exists())
    }
}
