// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.data.visibility

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.first

/** Persistence of the visibility snapshot and of the revocation cursor. */
interface VisibilityStore {
    suspend fun load(): VisibilitySnapshot
    suspend fun save(snapshot: VisibilitySnapshot)

    /** Null until a revocation sync has completed once (fresh install, or upgrade from 0.1.0). */
    suspend fun lastRevokeSeq(): Long?

    /** Null forgets the cursor. */
    suspend fun setLastRevokeSeq(seq: Long?)

    /** Review NEW-3: true once a startup wipe has verifiably completed. Cleared by [clear]. */
    suspend fun wipeComplete(): Boolean
    suspend fun setWipeComplete()

    /** Forget everything (unpair, new hub), including the wipe marker: the next start wipes again. */
    suspend fun clear()
}

private val Context.visibilityStore: DataStore<Preferences> by preferencesDataStore(name = "cloudbridge_visibility")

class DataStoreVisibilityStore(context: Context) : VisibilityStore {
    private val store = context.applicationContext.visibilityStore

    private object K {
        val policy = stringPreferencesKey("policy")
        val window = longPreferencesKey("window_s")
        val verifiedAt = longPreferencesKey("verified_at_ms")
        val hubExpired = booleanPreferencesKey("hub_expired")
        val revokeSeq = longPreferencesKey("revoke_seq")
        val hubDate = longPreferencesKey("hub_date_ms")
        val receivedElapsed = longPreferencesKey("received_elapsed_ms")
        val bootCount = intPreferencesKey("boot_count")
        val highWater = longPreferencesKey("age_high_water_ms")
        val anchorBoot = intPreferencesKey("anchor_boot")
        val ageAtAnchor = longPreferencesKey("age_at_anchor_ms")
        val elapsedAtAnchor = longPreferencesKey("elapsed_at_anchor_ms")
        val wallHighWater = longPreferencesKey("wall_high_water_ms")
        val lastSeq = longPreferencesKey("revoked_last_seq")
        val wipeComplete = booleanPreferencesKey("startup_wipe_complete_v1")
    }

    override suspend fun wipeComplete(): Boolean = store.data.first()[K.wipeComplete] == true

    override suspend fun setWipeComplete() {
        store.edit { it[K.wipeComplete] = true }
    }

    override suspend fun load(): VisibilitySnapshot {
        val p = store.data.first()
        return VisibilitySnapshot(
            policy = VisibilityPolicy.fromWire(p[K.policy]),
            windowS = p[K.window],
            verifiedAtMs = p[K.verifiedAt],
            hubExpired = p[K.hubExpired] ?: false,
            revokeSeq = p[K.revokeSeq],
            hubDateMs = p[K.hubDate],
            receivedElapsedMs = p[K.receivedElapsed],
            bootCount = p[K.bootCount],
            ageHighWaterMs = p[K.highWater] ?: 0,
            anchorBoot = p[K.anchorBoot],
            ageAtAnchorMs = p[K.ageAtAnchor],
            elapsedAtAnchorMs = p[K.elapsedAtAnchor],
            wallHighWaterMs = p[K.wallHighWater] ?: 0,
        )
    }

    override suspend fun save(snapshot: VisibilitySnapshot) {
        store.edit { p ->
            fun <T> put(key: Preferences.Key<T>, value: T?) { if (value != null) p[key] = value else p.remove(key) }
            put(K.policy, snapshot.policy?.wire)
            put(K.window, snapshot.windowS)
            put(K.verifiedAt, snapshot.verifiedAtMs)
            p[K.hubExpired] = snapshot.hubExpired
            put(K.revokeSeq, snapshot.revokeSeq)
            put(K.hubDate, snapshot.hubDateMs)
            put(K.receivedElapsed, snapshot.receivedElapsedMs)
            put(K.bootCount, snapshot.bootCount)
            p[K.highWater] = snapshot.ageHighWaterMs
            put(K.anchorBoot, snapshot.anchorBoot)
            put(K.ageAtAnchor, snapshot.ageAtAnchorMs)
            put(K.elapsedAtAnchor, snapshot.elapsedAtAnchorMs)
            p[K.wallHighWater] = snapshot.wallHighWaterMs
        }
    }

    override suspend fun lastRevokeSeq(): Long? = store.data.first()[K.lastSeq]

    override suspend fun setLastRevokeSeq(seq: Long?) {
        store.edit { if (seq != null) it[K.lastSeq] = seq.coerceAtLeast(0) else it.remove(K.lastSeq) }
    }

    override suspend fun clear() {
        store.edit { it.clear() }
    }
}
