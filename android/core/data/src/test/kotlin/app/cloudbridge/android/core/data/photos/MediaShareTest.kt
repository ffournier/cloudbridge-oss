// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.data.photos

import app.cloudbridge.android.core.data.visibility.PurgedIds
import app.cloudbridge.android.core.network.HubApiClient
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Share variants and "Remove location", and the Live Photo probe, against a scripted hub (§3a). Synthetic data. */
class MediaShareTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val server = MockWebServer()
    private val samples = LocationStripperTest()

    @After
    fun tearDown() = server.shutdown()

    private fun repo(purged: PurgedIds = PurgedIds(), blocked: Boolean = false, stripper: LocationStripper = LocationStripper(null)): MediaRepository {
        val api = HubApiClient(server.url("/"), OkHttpClient())
        return MediaRepository({ api }, tmp.newFolder(), visibilityBlocked = { blocked }, purgedIds = purged, stripper = stripper)
    }

    private fun bytes(body: ByteArray, version: String = "original") =
        MockResponse().setResponseCode(200).setHeader("X-Version", version).setBody(Buffer().write(body))

    private fun json(code: Int, body: String) = MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body)

    private val gpsJpeg get() = samples.jpeg(samples.exif(little = true, withGps = true), xmp = true, iptc = true, scan = byteArrayOf(1, 2, 3))

    @Test
    fun asShown_requestsTheCurrentVersion() = runTest {
        server.enqueue(bytes(byteArrayOf(7, 7, 7), version = "current"))
        val states = repo().share("A1", "IMG_0001.JPG", ShareVariant.AS_SHOWN, removeLocation = false).toList()
        val ready = states.last() as MediaLoad.Ready
        assertEquals(listOf<Byte>(7, 7, 7), ready.file!!.readBytes().toList())
        assertEquals(null, ready.note)
        assertEquals("/api/v1/assets/A1/original?version=current", server.takeRequest().path)
    }

    @Test
    fun asShown_onAConnectorThatCantRenderIt_fallsBackToTheOriginal_andSaysSo() = runTest {
        server.enqueue(json(503, """{"error":{"code":"connector_unsupported","message":"old connector"}}"""))
        server.enqueue(bytes(byteArrayOf(1)))
        val ready = repo().share("A1", "IMG_0001.JPG", ShareVariant.AS_SHOWN, removeLocation = false).toList().last() as MediaLoad.Ready
        assertEquals(MediaRepository.FALLBACK_NOTE, ready.note)
        assertEquals("/api/v1/assets/A1/original?version=current", server.takeRequest().path)
        assertEquals("/api/v1/assets/A1/original", server.takeRequest().path)
    }

    @Test
    fun aVersionFetchedByAConnectorTask_isRetriedOnTheSameUrl_notPolledAsAJob() = runTest {
        server.enqueue(json(202, """{"task_id":"t-1","retry_after_s":1}"""))
        server.enqueue(bytes(byteArrayOf(5), version = "current"))
        val states = repo().share("A1", "a.jpg", ShareVariant.AS_SHOWN, removeLocation = false).toList()
        assertTrue(states.any { it is MediaLoad.WaitingForMac })
        assertTrue(states.last() is MediaLoad.Ready)
        assertEquals(2, server.requestCount)
        repeat(2) { assertEquals("/api/v1/assets/A1/original?version=current", server.takeRequest().path) }
    }

    @Test
    fun removeLocation_sharesACopyWithoutGps_andTheOriginalBytesAreNotSent() = runTest {
        val original = gpsJpeg
        server.enqueue(bytes(original))
        val ready = repo().share("A1", "IMG_0001.JPG", ShareVariant.ORIGINAL, removeLocation = true).toList().last() as MediaLoad.Ready
        val shared = ready.file!!.readBytes()
        assertEquals("Location removed.", ready.note)
        assertEquals(0, JpegLocation.process(ready.file!!, clear = false))
        assertEquals(-1, samples.indexOf(shared, samples.latBytes(true)))
        assertTrue(samples.indexOf(original, samples.latBytes(true)) >= 0)
    }

    @Test
    fun removeLocation_thatCantBeProven_failsAndLeavesNothingStaged() = runTest {
        server.enqueue(bytes(ByteArray(64) { 0x42 })) // not an image format the stripper knows, and no re-encoder
        val r = repo()
        val last = r.share("A1", "mystery.bin", ShareVariant.ORIGINAL, removeLocation = true).toList().last()
        assertTrue(last is MediaLoad.Failed)
        assertTrue("nothing left to share", r.shareDir.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun aPurgeDuringTheDownload_meansNothingIsShared() = runTest {
        val purged = PurgedIds()
        server.enqueue(bytes(gpsJpeg))
        val r = repo(purged, stripper = LocationStripper { _, _ -> error("unused") })
        purged.addAll(listOf("A1"))
        val last = r.share("A1", "a.jpg", ShareVariant.ORIGINAL, removeLocation = true).toList().last()
        assertEquals(MediaLoad.Failed(MediaRepository.GONE), last)
        assertTrue(r.shareDir.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun blocked_sharesNothing_andAsksTheHubNothing() = runTest {
        val last = repo(blocked = true).share("A1", "a.jpg", ShareVariant.AS_SHOWN, removeLocation = true).toList().last()
        assertEquals(MediaLoad.Failed(MediaRepository.BLOCKED), last)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun multiSelectShare_stagesEachItem_leavesOutFailures_andNamesDontCollide() = runTest {
        server.enqueue(bytes(gpsJpeg))
        server.enqueue(json(404, """{"error":{"code":"not_found","message":"gone"}}"""))
        server.enqueue(bytes(gpsJpeg))
        val r = repo()
        val events = r.shareMany(
            listOf(ShareItem("A1", "IMG_0001.JPG"), ShareItem("B2", "IMG_0002.JPG"), ShareItem("C3", "IMG_0001.JPG"), ShareItem("A1", "dup")),
            ShareVariant.ORIGINAL,
            removeLocation = true,
        ).toList()
        val done = events.last() as BatchShare.Done
        assertEquals(1, done.failed)
        assertEquals(listOf("IMG_0001.JPG", "1_IMG_0001.JPG"), done.files.map { it.name })
        done.files.forEach { assertEquals(0, JpegLocation.process(it, clear = false)) }
        assertTrue(done.notes.contains("Location removed."))
        assertEquals("duplicates are fetched once", 3, server.requestCount)
        assertTrue(events.filterIsInstance<BatchShare.Progress>().all { it.total == 3 })
    }

    @Test
    fun liveProbe_ready_notLive_andUnsupported() = runTest {
        server.enqueue(MockResponse().setResponseCode(206).setBody("x"))
        assertTrue(repo().liveAvailability("A1").toList().last() is MediaLoad.Ready)
        assertEquals("/api/v1/assets/A1/live?version=current", server.takeRequest().path)

        server.enqueue(json(404, """{"error":{"code":"not_live","message":"not a live photo"}}"""))
        assertEquals(MediaLoad.Failed(MediaRepository.NOT_LIVE), repo().liveAvailability("A1").toList().last())

        server.enqueue(json(503, """{"error":{"code":"connector_unsupported","message":"old"}}"""))
        assertEquals(MediaLoad.Unsupported, repo().liveAvailability("A1").toList().last())
    }
}
