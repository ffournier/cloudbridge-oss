// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.photos

import androidx.lifecycle.SavedStateHandle
import app.cloudbridge.android.core.data.visibility.PurgeEvent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/** Speed/mute persistence and the §5b shutdown rules, without a real player (no Android runtime). */
@OptIn(ExperimentalCoroutinesApi::class)
class PlaybackStateTest {
    @Before
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun vm(saved: SavedStateHandle = SavedStateHandle(), blocked: MutableStateFlow<Boolean> = MutableStateFlow(false), purges: MutableSharedFlow<PurgeEvent> = MutableSharedFlow()) =
        PlaybackViewModel(saved, appContext = { error("no player in JVM tests") }, clientProvider = { null }, contentBlocked = blocked, purges = purges)

    @Test
    fun speedAndMute_surviveRecreation_andUnknownSpeedsFallBackToNormal() {
        val saved = SavedStateHandle()
        vm(saved).apply { setSpeed(0.25f); setMuted(true) }
        val again = vm(saved)
        assertEquals(0.25f, again.speed.value)
        assertEquals(true, again.muted.value)
        again.setSpeed(3.7f)
        assertEquals(1f, again.speed.value)
        assertEquals(1f, vm(SavedStateHandle(mapOf("play_speed" to 9f))).speed.value)
    }

    @Test
    fun blockingContent_atConstruction_doesNotCrash_andClearsLive() = runTest {
        // Collectors in init may call shutdown() immediately: every field they touch is initialised first.
        val v = vm(blocked = MutableStateFlow(true))
        assertNull(v.liveAssetId.value)
        assertNull(v.currentAssetId)
    }

    @Test
    fun withoutAClient_noPlayerIsCreated() {
        val v = vm()
        assertNull(v.playLive("A1", "https://hub.test/api/v1/assets/A1/live"))
        assertNull(v.liveAssetId.value)
        assertNull(v.playerFor("A1", "https://hub.test/api/v1/assets/A1/original"))
    }
}
