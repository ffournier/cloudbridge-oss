// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.data.visibility

import app.cloudbridge.android.core.network.HubApi
import app.cloudbridge.android.core.network.HubVisibility
import app.cloudbridge.android.core.network.model.RevokedPage
import app.cloudbridge.android.core.network.model.VisibilityChallenge
import app.cloudbridge.android.core.network.model.VisibilityInfo
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.lang.reflect.Proxy

/** Controllable time: wall clock (user-settable), monotonic elapsed (counts deep sleep), boot count. */
internal class FakeClock(var wall: Long = 1_795_600_000_000L, var elapsed: Long = 50_000L, var boot: Int? = 7) : VisibilityClock {
    override fun wallMs() = wall
    override fun elapsedMs() = elapsed
    override fun bootCount() = boot

    /** Real time passes: both clocks move. */
    fun advance(ms: Long) { wall += ms; elapsed += ms }
}

/**
 * Only the §5b routes are scripted; any other call fails the test. The rest of [HubApi] is delegated to a throwing
 * dynamic proxy. Synthetic data only.
 */
internal class FakeVisibilityApi {
    var visibilityAnswer: () -> VisibilityInfo = { error("visibility not scripted") }
    /** Hub `Date` header to report; null = none. */
    var hubDate: () -> Long? = { null }
    var visibilityError: Exception? = null
    /** Runs inside visibility(), before the answer is returned (to interleave a 423). */
    var duringVisibility: () -> Unit = {}
    val revokedPages = ArrayDeque<RevokedPage>()
    val revokedCalls = mutableListOf<Pair<Long, Int>>()
    val policyCalls = mutableListOf<List<Any?>>()
    var revokedError: Exception? = null

    private val unused: HubApi = Proxy.newProxyInstance(HubApi::class.java.classLoader, arrayOf(HubApi::class.java)) { _, method, _ ->
        when (method.name) {
            "getBaseUrl" -> "https://hub.test:8640/".toHttpUrl()
            else -> throw AssertionError("${method.name} is not part of this test")
        }
    } as HubApi

    val api: HubApi = object : HubApi by unused {
        override suspend fun visibility(): HubVisibility {
            visibilityError?.let { throw it }
            duringVisibility()
            return HubVisibility(visibilityAnswer(), hubDate())
        }

        override suspend fun visibilityChallenge() = VisibilityChallenge("nonce-1", null)

        override suspend fun setVisibilityPolicy(policy: String, extendedConsent: Boolean, nonce: String?, signature: String?): HubVisibility {
            policyCalls += listOf(policy, extendedConsent, nonce, signature)
            return HubVisibility(visibilityAnswer(), hubDate())
        }

        override suspend fun revoked(since: Long, limit: Int): RevokedPage {
            revokedError?.let { throw it }
            revokedCalls += since to limit
            return revokedPages.removeFirstOrNull() ?: RevokedPage(emptyList(), since, false)
        }
    }
}

internal class InMemoryVisibilityStore(
    var snapshot: VisibilitySnapshot = VisibilitySnapshot.Unknown,
    /** Most tests start after a completed startup wipe. */
    var wipe: Boolean = true,
) : VisibilityStore {
    var lastSeq: Long? = null
    var saves = 0
    override suspend fun load() = snapshot
    override suspend fun save(snapshot: VisibilitySnapshot) { this.snapshot = snapshot; saves++ }
    override suspend fun lastRevokeSeq() = lastSeq
    override suspend fun setLastRevokeSeq(seq: Long?) { lastSeq = seq }
    override suspend fun wipeComplete() = wipe
    override suspend fun setWipeComplete() { wipe = true }
    override suspend fun clear() { snapshot = VisibilitySnapshot.Unknown; lastSeq = null; wipe = false }
}

/** Fake Room: a set of asset ids, plus album/month cover ids. */
internal class FakeRows(vararg ids: String) : PhotoRowStore {
    val assets = ids.toMutableSet()
    val albumCovers = mutableMapOf<String, String?>()
    val monthCovers = mutableMapOf<String, String?>()
    var wipedAll = 0
    /** Simulates a delete that silently leaves rows behind. */
    var failWipe = false
    override suspend fun allPhotoTablesEmpty() = assets.isEmpty() && albumCovers.isEmpty() && monthCovers.isEmpty()
    override suspend fun deleteAssets(ids: Set<String>) {
        assets.removeAll(ids)
        albumCovers.replaceAll { _, c -> c?.takeUnless { it in ids } }
        monthCovers.replaceAll { _, c -> c?.takeUnless { it in ids } }
    }
    override suspend fun deleteAllPhotoRows() {
        wipedAll++
        if (failWipe) return
        assets.clear(); albumCovers.clear(); monthCovers.clear()
    }
}

/** Instrumentation-free stand-in for Coil's memory and disk caches and the preview files. */
internal class FakeCaches : PhotoCacheEvictor {
    val memory = mutableSetOf<String>()
    val disk = mutableSetOf<String>()
    val files = mutableSetOf<String>()
    var memoryClears = 0
    var wipedAll = 0

    fun seed(vararg ids: String) = ids.forEach { id ->
        memory += HubImageKeys.thumb(id); memory += HubImageKeys.preview(id); disk += HubImageKeys.thumb(id); files += id
    }

    override fun removeImageKeys(keys: Set<String>) { memory.removeAll(keys); disk.removeAll(keys) }
    override fun removeFiles(ids: Set<String>) { files.removeAll(ids) }
    override fun clearAllPhotoCaches() { memory.clear(); disk.clear(); files.clear(); wipedAll++ }
    override fun clearMemory() { memory.clear(); memoryClears++ }
}

internal fun iso(ms: Long): String = java.time.Instant.ofEpochMilli(ms).toString()
