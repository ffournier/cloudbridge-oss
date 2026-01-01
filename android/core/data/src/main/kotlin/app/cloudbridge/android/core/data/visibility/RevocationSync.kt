// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.data.visibility

import app.cloudbridge.android.core.data.NotPairedException
import app.cloudbridge.android.core.network.AssetRoute
import app.cloudbridge.android.core.network.HubApi
import app.cloudbridge.android.core.network.HubAssetEvents
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** [purged] counts ids (-1 after a reset); [cursor] is the persisted `lastSeq` after the sync. */
data class RevocationResult(val purged: Int, val cursor: Long)

/**
 * Applies `GET /api/v1/assets/revoked` (docs/api-reference.md §5b):
 * - pages from the persisted `lastSeq` (0 when there is none yet) and purges each id;
 * - persists the new cursor only after the purge;
 * - `reset:true`, or a `next_seq` lower than `since` (hub data loss, review L6), purges every photo table and cache.
 */
class RevocationSync(
    private val api: () -> HubApi?,
    private val store: VisibilityStore,
    private val purger: AssetPurger,
    private val pageLimit: Int = 1000,
    private val maxPages: Int = 1000,
) {
    private val mutex = Mutex()

    /**
     * Network errors propagate; the cursor is then unchanged. [hubRevokeSeq] is the hub's current `revoke_seq` if
     * known. A cursor above it means the hub rolled back (final review M1): that is handled as a reset, whatever
     * `next_seq` says.
     */
    suspend fun sync(hubRevokeSeq: Long? = null): RevocationResult = mutex.withLock {
        // NEW-3: no cursor may be written (and so no content unblocked) before the startup wipe has completed.
        if (!store.wipeComplete()) throw IllegalStateException("Startup wipe not complete")
        val hub = api() ?: throw NotPairedException()
        var since = store.lastRevokeSeq() ?: 0L
        var purged = 0
        var resets = 0
        if (hubRevokeSeq != null && since > hubRevokeSeq) {
            purger.purgeAll()
            purged = -1
            resets = 1
            since = 0
            store.setLastRevokeSeq(0)
        }
        repeat(maxPages) {
            val page = hub.revoked(since, pageLimit)
            val next = page.nextSeq.coerceAtLeast(0)
            val reset = page.reset || next < since
            if (reset) {
                purger.purgeAll()
                purged = -1
            } else if (page.ids.isNotEmpty()) {
                purger.purge(page.ids)
                if (purged >= 0) purged += page.ids.size
            }
            // Cursor after purge: a crash in between re-applies the page, which is harmless.
            store.setLastRevokeSeq(next)
            val previous = since
            since = next
            if (reset) {
                // Fetch once more from the new cursor; a second reset in a row ends the sync (no reset loop).
                if (++resets > 1) return@withLock RevocationResult(purged, since)
                return@repeat
            }
            // Final review L7: stop only when next_seq no longer advances (a short page is not the end).
            if (next <= previous) return@withLock RevocationResult(purged, since)
        }
        RevocationResult(purged, since)
    }

    /** Forgets the cursor (unpair, new hub): the next start wipes the photo caches before any UI. */
    suspend fun reset() = mutex.withLock { store.setLastRevokeSeq(null) }
}

/**
 * Wires the §5b device obligations together:
 * - [HubAssetEvents] from the pinned client: a `404` on an asset purges it; a `423` marks visibility expired;
 * - entering the blocked state clears the Coil memory cache;
 * - [sync] refreshes `/visibility` and then applies `/assets/revoked`. The result is recorded in the
 *   [VisibilityRepository] revocation generation, so a failure keeps content blocked (review H1).
 */
class VisibilityCoordinator(
    private val visibility: () -> VisibilityRepository,
    private val revocations: () -> RevocationSync,
    private val purger: () -> AssetPurger,
    private val scope: CoroutineScope,
) : HubAssetEvents {
    private val notFound = Channel<Pair<String, AssetRoute>>(Channel.UNLIMITED)
    private val resyncRequests = Channel<Unit>(Channel.CONFLATED)
    private val syncLock = Mutex()

    fun start() {
        scope.launch {
            for ((id, route) in notFound) {
                runCatching {
                    if (route == AssetRoute.THUMB) purger().evictThumb(id) else purger().purge(setOf(id))
                }
                // Final review M4: any asset 404, a thumb one included, asks the revoked feed; if it lists the id, the
                // sync purges it.
                resyncRequests.trySend(Unit)
            }
        }
        scope.launch {
            for (request in resyncRequests) {
                kotlinx.coroutines.delay(RESYNC_DEBOUNCE_MS) // a burst of 404s (scrolling a grid) becomes one sync
                syncRevocations()
            }
        }
        scope.launch {
            visibility().status.map { it.contentBlocked }.distinctUntilChanged().filter { it }
                .collect { runCatching { purger().clearMemory() } }
        }
    }

    override fun onAssetNotFound(id: String, route: AssetRoute) {
        notFound.trySend(id to route)
    }

    override fun onVisibilityExpired() {
        visibility().markExpired()
    }

    /** Refresh visibility, then revocations. Waits for a sync already in progress instead of skipping it. */
    suspend fun sync() {
        syncLock.withLock {
            val freshRevokeSeq = try {
                visibility().refresh().revokeSeq
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null // offline or older hub: the cached snapshot keeps expiring on its own
            }
            syncRevocations(freshRevokeSeq)
        }
    }

    /**
     * Applies `/assets/revoked` and records the outcome for the current generation. Returns false on failure; the
     * failure is not swallowed: content stays blocked until a later sync succeeds.
     */
    suspend fun syncRevocations(freshHubRevokeSeq: Long? = null): Boolean {
        val v = visibility()
        val generation = v.revocationGeneration()
        return try {
            // Rollback detection only against a revoke_seq fetched in this same sync: a cached one may be older than a
            // cursor that legitimately moved ahead, and must not trigger a reset.
            val result = revocations().sync(hubRevokeSeq = freshHubRevokeSeq)
            v.onRevocationsSynced(result.cursor, generation)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            v.onRevocationsFailed(generation)
            false
        }
    }

    companion object {
        const val RESYNC_DEBOUNCE_MS = 500L
    }
}
