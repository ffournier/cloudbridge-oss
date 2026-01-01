// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.sync

import app.cloudbridge.android.core.data.db.UploadEntity
import app.cloudbridge.android.core.data.db.UploadFingerprint
import app.cloudbridge.android.core.data.db.UploadState
import app.cloudbridge.android.core.data.settings.BackupPreferences
import app.cloudbridge.android.core.data.settings.BackupScope
import app.cloudbridge.android.core.data.settings.BackupSources
import app.cloudbridge.android.core.network.ChunkResult
import app.cloudbridge.android.core.network.HubApi
import app.cloudbridge.android.core.network.model.UploadCreateRequest
import app.cloudbridge.android.core.network.model.UploadRecord
import kotlinx.coroutines.test.runTest
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.lang.reflect.Proxy

/**
 * Requirement: back up everything already on the phone (not only new items), drain a large backlog,
 * and never upload anything twice. Synthetic items only (no real file names or identifiers).
 */
class InitialBackupTest {
    private val day = 86_400_000L
    private val baseline = 1_795_600_000_000L
    private val sources = BackupSources(camera = true, screenshots = true, videos = true)

    private fun media(i: Int, addedMs: Long, video: Boolean = false, path: String = "DCIM/Camera/", size: Long = 1_000) = DeviceMedia(
        contentUri = "content://media/external/${if (video) "video" else "images"}/media/$i",
        mediaStoreId = i.toLong(),
        displayName = "item_$i",
        mime = if (video) "video/mp4" else "image/jpeg",
        isVideo = video,
        sizeBytes = size,
        capturedAtMs = addedMs,
        dateAddedMs = addedMs,
        relativePath = path,
    )

    /** Unique per content URI, like the Room table. */
    private class MemoryDiscoveryStore : DiscoveryStore {
        val rows = LinkedHashMap<String, UploadEntity>()
        private var nextId = 1L
        override suspend fun pendingFingerprints() = rows.values
            .filter { it.state in setOf(UploadState.DISCOVERED, UploadState.QUEUED, UploadState.RETRYING, UploadState.FAILED) }
            .map { UploadFingerprint(it.id, it.contentUri, it.modifiedAtMs, it.generation) }
        override suspend fun markChanged(id: Long, modifiedAt: Long, generation: Long?, size: Long, now: Long) = 0
        override suspend fun insertIgnore(items: List<UploadEntity>) = items.map {
            if (it.contentUri in rows) -1L else nextId++.also { id -> rows[it.contentUri] = it.copy(id = id) }
        }
    }

    // --- cutoff selection and the persisted choice ---

    @Test
    fun scopeChoice_mapsToTheCutoff() {
        val now = baseline + 5 * day
        // First enable: the baseline is set to now.
        assertEquals(now to 0L, BackupScope.persisted(BackupScope.Everything, 0, now))
        assertEquals(now to now, BackupScope.persisted(BackupScope.OnlyNew, 0, now))
        assertEquals(now to now - 30 * day, BackupScope.persisted(BackupScope.FromDate(now - 30 * day), 0, now))
        // Later: the baseline never moves; a future date can't push the cutoff past it.
        assertEquals(baseline to 0L, BackupScope.persisted(BackupScope.Everything, baseline, now))
        assertEquals(baseline to baseline, BackupScope.persisted(BackupScope.FromDate(now + day), baseline, now))

        fun prefs(choice: BackupScope): BackupPreferences {
            val (b, from) = BackupScope.persisted(choice, baseline, now)
            return BackupPreferences(enabled = true, baselineEpochMs = b, existingFromEpochMs = from)
        }
        assertEquals(0L, prefs(BackupScope.Everything).discoveryCutoffEpochMs)
        assertEquals(baseline, prefs(BackupScope.OnlyNew).discoveryCutoffEpochMs)
        assertEquals(baseline - 10 * day, prefs(BackupScope.FromDate(baseline - 10 * day)).discoveryCutoffEpochMs)
        // The persisted values read back as the same choice (what the screens display).
        assertEquals(BackupScope.Everything, prefs(BackupScope.Everything).scope)
        assertEquals(BackupScope.OnlyNew, prefs(BackupScope.OnlyNew).scope)
        assertEquals(BackupScope.FromDate(baseline - 10 * day), prefs(BackupScope.FromDate(baseline - 10 * day)).scope)
    }

    @Test
    fun notChosenYet_asksTheUser_andMeanwhileOnlyNewItemsAreEligible() {
        val p = BackupPreferences(enabled = true, baselineEpochMs = baseline, existingFromEpochMs = null)
        assertTrue(p.needsInitialChoice)
        assertNull(p.scope)
        assertEquals(baseline, p.discoveryCutoffEpochMs)
        assertFalse(p.copy(existingFromEpochMs = 0).needsInitialChoice)
        assertFalse("off: nothing to ask", p.copy(enabled = false).needsInitialChoice)
    }

    // --- dedup on mode switch ---

    @Test
    fun switchingToEverything_addsOnlyOlderItems_andNeverRequeuesUploadedOnes() = runTest {
        val old = (1..40).map { media(it, baseline - it * day) }
        val new = (41..45).map { media(it, baseline + it * 1_000L) }
        val phone = old + new
        val store = MemoryDiscoveryStore()

        val onlyNew = BackupPreferences(enabled = true, baselineEpochMs = baseline, existingFromEpochMs = baseline, sources = sources)
        assertEquals(5, Discovery.enqueue(phone.filter { it.dateAddedMs >= onlyNew.discoveryCutoffEpochMs }, onlyNew, store, baseline))
        // Those five are uploaded and confirmed meanwhile.
        store.rows.replaceAll { _, r -> r.copy(state = UploadState.ASSET_CONFIRMED, sha256 = "s${r.id}", uploadId = "u${r.id}") }

        val everything = onlyNew.copy(existingFromEpochMs = 0)
        assertEquals(40, Discovery.enqueue(phone, everything, store, baseline + day))
        assertEquals(45, store.rows.size)
        assertEquals("confirmed rows are untouched", 5, store.rows.values.count { it.state == UploadState.ASSET_CONFIRMED })
        // Running discovery again (periodic run, observer) adds nothing.
        assertEquals(0, Discovery.enqueue(phone, everything, store, baseline + 2 * day))
        assertEquals(45, store.rows.size)
    }

    @Test
    fun discovery_respectsTheSelectedFolders_andVideosSetting() = runTest {
        val items = listOf(
            media(1, 0, path = "DCIM/Camera/"),
            media(2, 0, path = "Pictures/Screenshots/"),
            media(3, 0, path = "Download/"),
            media(4, 0, video = true, path = "DCIM/Camera/"),
            media(5, 0, path = "DCIM/.thumbnails/"),
        )
        val store = MemoryDiscoveryStore()
        val p = BackupPreferences(enabled = true, baselineEpochMs = baseline, existingFromEpochMs = 0, sources = sources)
        assertEquals(3, Discovery.enqueue(items, p, store, baseline))
        val noVideos = MemoryDiscoveryStore()
        assertEquals(2, Discovery.enqueue(items, p.copy(sources = sources.copy(videos = false)), noVideos, baseline))
        assertEquals("disabled: nothing", 0, Discovery.enqueue(items, p.copy(enabled = false), MemoryDiscoveryStore(), baseline))
    }

    @Test
    fun thousandsOfItems_areInsertedInChunks() = runTest {
        val items = (1..2_345).map { media(it, baseline - it * 1_000L) }
        var calls = 0
        val inner = MemoryDiscoveryStore()
        val store = object : DiscoveryStore by inner {
            override suspend fun insertIgnore(items: List<UploadEntity>): List<Long> {
                calls++
                assertTrue(items.size <= Discovery.INSERT_CHUNK)
                return inner.insertIgnore(items)
            }
        }
        val p = BackupPreferences(enabled = true, baselineEpochMs = baseline, existingFromEpochMs = 0, sources = sources)
        assertEquals(2_345, Discovery.enqueue(items, p, store, baseline))
        assertEquals(5, calls)
    }

    // --- inventory (the "Everything — N photos, M videos" line) ---

    @Test
    fun inventory_countsPhotosVideosAndBytes_forTheSelectedSources() {
        val items = listOf(
            media(1, 0, size = 3_000_000),
            media(2, 0, size = 2_000_000),
            media(3, 0, video = true, size = 4_000_000_000),
            media(4, 0, path = "Download/", size = 9),
        )
        assertEquals(MediaInventory(2, 1, 4_005_000_000), MediaInventory.of(items, sources))
        assertEquals(MediaInventory(2, 0, 5_000_000), MediaInventory.of(items, sources.copy(videos = false)))
    }

    // --- draining a backlog and re-enqueueing ---

    @Test
    fun continuation_decisions() {
        val now = 1_000_000L
        val ok = RunSummary(25, 25, 0, stoppedEarly = false, unauthorized = false)
        fun d(stopped: Boolean = false, s: RunSummary? = ok, ready: Boolean = false, earliest: Long? = null, enabled: Boolean = true, paired: Boolean = true) =
            BackupContinuation.decide(enabled, paired, stopped, s, ready, earliest, now)

        assertEquals("drained", NextRun.None, d())
        assertEquals("stopped by the system with work left: continue", NextRun.Soon, d(stopped = true, ready = true, earliest = now))
        assertEquals("stopped with nothing left", NextRun.None, d(stopped = true))
        assertEquals("ready items left (e.g. re-queued after a hash recheck)", NextRun.Soon, d(ready = true, earliest = now))
        assertEquals("only items in backoff: wake at the earliest", NextRun.After(60_000), d(earliest = now + 60_000))
        // A transient hub/network error: wait for that item's backoff, never less than the floor.
        val net = RunSummary(3, 2, 0, stoppedEarly = true, unauthorized = false, retryAtMs = now + 45_000)
        assertEquals(NextRun.After(45_000), d(s = net, ready = true, earliest = now))
        val soonNet = net.copy(retryAtMs = now + 1)
        assertEquals(NextRun.After(BackupContinuation.MIN_NETWORK_RETRY_MS), d(s = soonNet, ready = true, earliest = now))
        // Never continue when backup is off, unpaired, or the token was revoked.
        assertEquals(NextRun.None, d(enabled = false, stopped = true, ready = true, earliest = now))
        assertEquals(NextRun.None, d(paired = false, ready = true, earliest = now))
        assertEquals(NextRun.None, d(s = ok.copy(unauthorized = true), ready = true, earliest = now))
    }

    /** Hub that already has every file (dedup by SHA-256): createUpload answers a finished state, no bytes sent. */
    private class DedupHub {
        var creates = 0
        var chunks = 0
        private val unused = Proxy.newProxyInstance(HubApi::class.java.classLoader, arrayOf(HubApi::class.java)) { _, m, _ ->
            when (m.name) {
                "getBaseUrl" -> "https://hub.test:8640/".toHttpUrl()
                else -> throw AssertionError("${m.name} is not part of this test")
            }
        } as HubApi
        val api: HubApi = object : HubApi by unused {
            override suspend fun createUpload(request: UploadCreateRequest): UploadRecord {
                creates++
                return UploadRecord(uploadId = "u-${request.sha256.take(8)}", receivedBytes = request.size, state = "import_queued")
            }
            override suspend fun putChunk(uploadId: String, offset: Long, bytes: ByteArray, length: Int): ChunkResult {
                chunks++
                throw AssertionError("a deduplicated file must not be sent again")
            }
        }
    }

    private class MemoryQueue(items: List<UploadEntity>) : UploadQueueStore {
        val rows = LinkedHashMap<Long, UploadEntity>().apply { items.forEach { put(it.id, it) } }
        var batches = 0
        override suspend fun update(item: UploadEntity) { rows[item.id] = item }
        override suspend fun readyBatch(now: Long, limit: Int): List<UploadEntity> {
            batches++
            return rows.values.filter { it.state in UploadState.CLAIMABLE && it.nextAttemptAtMs <= now }.take(limit)
        }
        override suspend fun awaitingHub() = rows.values.filter { it.state.isAwaitingHub && it.uploadId != null }
        override suspend fun claim(id: Long, now: Long): Boolean {
            val r = rows[id] ?: return false
            if (r.state !in UploadState.CLAIMABLE) return false
            rows[id] = r.copy(state = UploadState.UPLOADING)
            return true
        }
    }

    private fun queued(n: Int) = (1..n).map { i ->
        UploadEntity(
            id = i.toLong(), contentUri = "content://media/external/images/media/$i", mediaStoreId = i.toLong(),
            displayName = "item_$i", mime = "image/jpeg", mediaType = "image", sizeBytes = 4, capturedAtMs = i.toLong(),
            relativePath = "DCIM/Camera/", state = UploadState.QUEUED, createdAtMs = 0, updatedAtMs = 0,
        )
    }

    private val bytes = object : MediaSource {
        override fun open(contentUri: String) = ByteArrayInputStream(contentUri.toByteArray())
        override fun size(contentUri: String): Long? = null
    }

    @Test
    fun oneRun_drainsABacklogLargerThanABatch_andAlreadyUploadedFilesAreNotResent() = runTest {
        val queue = MemoryQueue(queued(130))
        val hub = DedupHub()
        val engine = UploadEngine({ hub.api }, queue, bytes, clock = { 10_000L })
        val summary = engine.runQueue()
        assertEquals(130, summary.completed)
        assertFalse(summary.stoppedEarly)
        assertTrue("several batches of 25 in one run", queue.batches >= 6)
        assertEquals(0, queue.rows.values.count { it.state in UploadState.CLAIMABLE })
        assertEquals(130, hub.creates)
        assertEquals(0, hub.chunks)
        assertEquals(NextRun.None, BackupContinuation.decide(true, true, false, summary, false, null, 10_000L))
    }

    @Test
    fun aStoppedRun_leavesWorkThatTheContinuationPicksUp() = runTest {
        // WorkManager stops the worker after 30 of 60 items (10-minute limit, Wi-Fi lost, …).
        val queue = MemoryQueue(queued(60))
        var done = 0
        val counting = object : UploadQueueStore by queue {
            override suspend fun update(item: UploadEntity) {
                queue.update(item)
                if (item.state == UploadState.IMPORT_QUEUED) done++
            }
        }
        val stopped = UploadEngine({ DedupHub().api }, counting, bytes, clock = { 10_000L }).runQueue(isStopped = { done >= 30 })
        assertTrue(stopped.stoppedEarly)
        val remaining = queue.rows.values.count { it.state in UploadState.CLAIMABLE }
        assertEquals(30, remaining)
        assertEquals(NextRun.Soon, BackupContinuation.decide(true, true, true, stopped, remaining > 0, 10_000L, 10_000L))
        // The continuation run picks up exactly the rest.
        val rest = UploadEngine({ DedupHub().api }, queue, bytes, clock = { 10_000L }).runQueue()
        assertEquals(30, rest.completed)
        assertEquals(0, queue.rows.values.count { it.state in UploadState.CLAIMABLE })
    }

    // --- review fixes: continuation names, crash backoff, outages ---

    @Test
    fun continuationName_isNeverTheOneTheAskingWorkerRunsUnder() {
        assertEquals(ContinuationNames.B, ContinuationNames.next(setOf(ContinuationNames.A, "app.cloudbridge.android.core.sync.BackupWorker")))
        assertEquals(ContinuationNames.A, ContinuationNames.next(setOf(ContinuationNames.B)))
        assertEquals("one-shot or periodic asker", ContinuationNames.A, ContinuationNames.next(setOf(BackupScheduler.ONE_SHOT)))
        assertEquals(ContinuationNames.A, ContinuationNames.next(emptySet()))
        // A chain of continuations alternates, so each one can always schedule the next.
        var tags = setOf(ContinuationNames.next(emptySet()))
        repeat(5) {
            val next = ContinuationNames.next(tags)
            assertFalse(next in tags)
            tags = setOf(next)
        }
    }

    @Test
    fun unexpectedException_backsOffExponentially_neverATightLoop() {
        val now = 1_000_000L
        var failures = 0
        val delays = (1..8).map {
            failures = BackupContinuation.failuresAfter(failures, crashed = true, stoppedBySystem = false, summary = null)
            (BackupContinuation.decide(true, true, false, null, readyNow = true, earliestPendingAtMs = now, nowMs = now,
                crashed = true, consecutiveFailures = failures) as NextRun.After).delayMs
        }
        assertEquals(listOf(30_000L, 60_000L, 120_000L, 240_000L, 480_000L, 900_000L, 900_000L, 900_000L), delays)
        // Even with nothing left in the queue a crash schedules a (delayed) retry: discovery may have failed.
        assertEquals(NextRun.After(30_000), BackupContinuation.decide(true, true, false, null, false, null, now, crashed = true, consecutiveFailures = 1))
        // Never when backup is off or unpaired.
        assertEquals(NextRun.None, BackupContinuation.decide(false, true, false, null, true, now, now, crashed = true, consecutiveFailures = 3))
        // A successful run resets the count; a system stop doesn't count as a failure.
        val ok = RunSummary(5, 5, 0, stoppedEarly = false, unauthorized = false)
        assertEquals(0, BackupContinuation.failuresAfter(6, crashed = false, stoppedBySystem = false, summary = ok))
        assertEquals(0, BackupContinuation.failuresAfter(6, crashed = false, stoppedBySystem = true, summary = ok.copy(stoppedEarly = true)))
        // Network trouble runs grow the delay too.
        val net = RunSummary(1, 0, 0, stoppedEarly = true, unauthorized = false, retryAtMs = now + 1)
        assertEquals(3, BackupContinuation.failuresAfter(2, crashed = false, stoppedBySystem = false, summary = net))
        assertEquals(NextRun.After(120_000), BackupContinuation.decide(true, true, false, net, true, now, now, consecutiveFailures = 3))
    }

    @Test
    fun hubOutage_neverTurnsItemsFailed() = runTest {
        var clock = 10_000L
        // Checked exceptions can't cross a dynamic proxy, so the failing call is overridden directly.
        val unreachable: HubApi = object : HubApi by DedupHub().api {
            override suspend fun createUpload(request: UploadCreateRequest): UploadRecord = throw java.net.ConnectException("Connection refused")
        }
        val queue = MemoryQueue(queued(3))
        val engine = UploadEngine({ unreachable }, queue, bytes, clock = { clock })
        repeat(40) { // far more runs than maxAttempts (10)
            val s = engine.runQueue()
            assertTrue(s.stoppedEarly)
            clock += 7 * 3_600_000L // past any backoff
        }
        assertTrue(queue.rows.values.none { it.state == UploadState.FAILED })
        assertTrue(queue.rows.values.all { it.attempts == 0 })
        assertEquals(UploadState.RETRYING, queue.rows.getValue(1).state)
        // A hub-side error still counts (and eventually fails), as before.
        val serverError: HubApi = object : HubApi by DedupHub().api {
            override suspend fun createUpload(request: UploadCreateRequest): UploadRecord =
                throw app.cloudbridge.android.core.network.HubHttpException(500, "internal", "boom", null)
        }
        val q2 = MemoryQueue(queued(1))
        val e2 = UploadEngine({ serverError }, q2, bytes, clock = { clock })
        repeat(12) { e2.runQueue(); clock += 7 * 3_600_000L }
        assertEquals(UploadState.FAILED, q2.rows.getValue(1).state)
    }

    // --- progress aggregation and waiting reasons ---

    @Test
    fun progressAggregation() {
        val c = BackupCounts.from(
            mapOf(
                UploadState.DISCOVERED to 2L, UploadState.QUEUED to 100L, UploadState.UPLOADING to 1L,
                UploadState.RETRYING to 3L, UploadState.FAILED to 4L, UploadState.UPLOADED to 5L,
                UploadState.IMPORT_QUEUED to 6L, UploadState.IMPORTING to 1L, UploadState.ASSET_CONFIRMED to 50L,
            ),
            mapOf("image" to 40L, "video" to 10L),
            lastConfirmedAtMs = 123L,
            bytesRemaining = 7_000_000_000L,
        )
        assertEquals(105L, c.queued)
        assertEquals(1L, c.uploading)
        assertEquals(106L, c.pendingTotal)
        assertEquals(4L, c.failed)
        assertEquals(12L, c.awaitingImport)
        assertEquals(50L, c.confirmedTotal)
        assertEquals(7_000_000_000L, c.bytesRemaining)
        assertEquals(0L, BackupCounts.from(emptyMap(), emptyMap(), null, -5).bytesRemaining)
    }

    @Test
    fun waitingReasons() {
        val prefs = BackupPreferences(enabled = true, wifiOnly = true, chargingOnly = false)
        val pending = BackupCounts(pending = 10)
        fun r(
            access: MediaAccess = MediaAccess.FULL,
            paired: Boolean = true,
            reachable: Boolean? = true,
            p: BackupPreferences = prefs,
            dev: DeviceConditions = DeviceConditions(),
            counts: BackupCounts = pending,
        ) = BackupWaiting.reasons(WaitingInputs(access, paired, reachable, p, dev, counts))

        assertEquals(emptyList<WaitingReason>(), r())
        assertEquals(listOf(WaitingReason.WIFI_ONLY), r(dev = DeviceConditions(unmetered = false)))
        assertEquals(emptyList<WaitingReason>(), r(p = prefs.copy(wifiOnly = false), dev = DeviceConditions(unmetered = false)))
        assertEquals(listOf(WaitingReason.NO_NETWORK), r(dev = DeviceConditions(connected = false, unmetered = false)))
        assertEquals(listOf(WaitingReason.CHARGING_ONLY), r(p = prefs.copy(chargingOnly = true)))
        assertEquals(listOf(WaitingReason.BATTERY_LOW), r(dev = DeviceConditions(batteryLow = true)))
        assertEquals(listOf(WaitingReason.HUB_UNREACHABLE), r(reachable = false))
        assertEquals(listOf(WaitingReason.NO_MEDIA_PERMISSION), r(access = MediaAccess.NONE, counts = BackupCounts()))
        assertEquals(listOf(WaitingReason.PARTIAL_MEDIA_ACCESS), r(access = MediaAccess.PARTIAL))
        assertEquals(listOf(WaitingReason.NOT_PAIRED), r(paired = false))
        // 401 from the backup worker: re-pair needed, shown first.
        assertEquals(WaitingReason.REPAIR_NEEDED, r(p = prefs.copy(authRejected = true)).first())
        // Mac offline: uploads continue; items on the hub just wait for the import.
        assertEquals(listOf(WaitingReason.WAITING_FOR_MAC), r(counts = BackupCounts(awaitingImport = 7)))
        assertEquals(listOf(WaitingReason.WAITING_FOR_MAC), r(counts = BackupCounts(pending = 3, awaitingImport = 7)))
    }
}
