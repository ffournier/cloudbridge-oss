// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.photos

import android.content.Context
import androidx.annotation.OptIn
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import app.cloudbridge.android.core.data.visibility.PurgeEvent
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient

/**
 * Owns the ExoPlayer so playback survives fold/unfold (configuration changes) without a restart. The position is
 * also kept in [SavedStateHandle] for process death. Streaming uses the pinned OkHttp client with Range requests.
 */
class PlaybackViewModel(
    private val savedState: SavedStateHandle,
    private val appContext: () -> Context,
    private val clientProvider: () -> OkHttpClient?,
    /** §5b review L11: playback stops and the player is released whenever content becomes blocked, even off-tab. */
    contentBlocked: Flow<Boolean> = emptyFlow(),
    /** …and when the playing asset is purged. */
    purges: Flow<PurgeEvent> = emptyFlow(),
) : ViewModel() {

    // Declared before `init`: the collectors there may call shutdown() immediately.
    private var player: ExoPlayer? = null
    private var tracker: Job? = null
    private var livePlayer: ExoPlayer? = null
    private val _liveAssetId = MutableStateFlow<String?>(null)

    /** The Live Photo currently playing (press-and-hold or the LIVE badge), or null. */
    val liveAssetId: StateFlow<String?> = _liveAssetId.asStateFlow()

    private val _speed = MutableStateFlow(savedState.get<Float>(KEY_SPEED)?.takeIf { it in SPEEDS } ?: 1f)

    /** Video playback speed. */
    val speed: StateFlow<Float> = _speed.asStateFlow()

    private val _muted = MutableStateFlow(savedState.get<Boolean>(KEY_MUTED) ?: false)
    val muted: StateFlow<Boolean> = _muted.asStateFlow()

    init {
        viewModelScope.launch {
            contentBlocked.distinctUntilChanged().collect { blocked -> if (blocked) shutdown() }
        }
        viewModelScope.launch {
            purges.collect { event ->
                val ids = listOfNotNull(currentAssetId, _liveAssetId.value)
                if (ids.isEmpty()) return@collect
                if (event is PurgeEvent.All || (event is PurgeEvent.Ids && ids.any { it in event.ids })) shutdown()
            }
        }
    }

    /** Stops playback, forgets the asset and releases the players (their buffers go with them). */
    fun shutdown() {
        stop()
        player?.release()
        player = null
        stopLive()
        livePlayer?.release()
        livePlayer = null
    }

    // --- Video controls: speed and mute survive fold/unfold and process death ---

    fun setSpeed(value: Float) {
        val v = value.takeIf { it in SPEEDS } ?: 1f
        _speed.value = v
        savedState[KEY_SPEED] = v
        player?.setPlaybackSpeed(v)
    }

    fun setMuted(value: Boolean) {
        _muted.value = value
        savedState[KEY_MUTED] = value
        player?.volume = if (value) 0f else 1f
    }

    fun seekTo(positionMs: Long) {
        player?.let {
            it.seekTo(positionMs.coerceAtLeast(0))
            savedState[KEY_POSITION] = it.currentPosition
        }
    }

    // --- Live Photos: a second, short-lived player for the paired video ---

    /** Starts the Live Photo video of [assetId] from the beginning, with sound unless muted; plays once. */
    @OptIn(UnstableApi::class)
    fun playLive(assetId: String, url: String): ExoPlayer? {
        val client = clientProvider() ?: return null
        val p = livePlayer ?: ExoPlayer.Builder(appContext())
            .setMediaSourceFactory(DefaultMediaSourceFactory(OkHttpDataSource.Factory(client)))
            .build()
            .also { lp ->
                lp.addListener(object : Player.Listener {
                    override fun onPlaybackStateChanged(state: Int) {
                        if (state == Player.STATE_ENDED) stopLive()
                    }
                })
                livePlayer = lp
            }
        p.volume = if (_muted.value) 0f else 1f
        p.repeatMode = Player.REPEAT_MODE_OFF
        p.setMediaItem(MediaItem.fromUri(url))
        p.prepare()
        p.playWhenReady = true
        _liveAssetId.value = assetId
        return p
    }

    fun livePlayer(): ExoPlayer? = livePlayer

    fun stopLive() {
        livePlayer?.let {
            it.stop()
            it.clearMediaItems()
        }
        _liveAssetId.value = null
    }

    val currentAssetId: String? get() = savedState[KEY_ASSET]

    @OptIn(UnstableApi::class)
    fun playerFor(assetId: String, url: String): ExoPlayer? {
        val client = clientProvider() ?: return null
        val existing = player
        if (existing != null && currentAssetId == assetId) return existing
        val p = existing ?: ExoPlayer.Builder(appContext())
            .setMediaSourceFactory(DefaultMediaSourceFactory(OkHttpDataSource.Factory(client)))
            .build()
            .also { player = it }
        val resumeAt = if (savedState.get<String>(KEY_ASSET) == assetId) savedState.get<Long>(KEY_POSITION) ?: 0L else 0L
        savedState[KEY_ASSET] = assetId
        savedState[KEY_POSITION] = resumeAt
        p.setMediaItem(MediaItem.fromUri(url), resumeAt)
        p.setPlaybackSpeed(_speed.value)
        p.volume = if (_muted.value) 0f else 1f
        p.prepare()
        p.playWhenReady = true
        startTracking(p)
        return p
    }

    private fun startTracking(p: Player) {
        tracker?.cancel()
        tracker = viewModelScope.launch {
            while (isActive) {
                savedState[KEY_POSITION] = p.currentPosition
                delay(1_000)
            }
        }
    }

    fun pause() {
        player?.let {
            it.pause()
            savedState[KEY_POSITION] = it.currentPosition
        }
    }

    fun stop() {
        tracker?.cancel()
        player?.let {
            it.stop()
            it.clearMediaItems()
        }
        savedState.remove<String>(KEY_ASSET)
        savedState.remove<Long>(KEY_POSITION)
    }

    override fun onCleared() {
        tracker?.cancel()
        player?.release()
        player = null
        livePlayer?.release()
        livePlayer = null
    }

    companion object {
        private const val KEY_ASSET = "play_asset"
        private const val KEY_POSITION = "play_position"
        private const val KEY_SPEED = "play_speed"
        private const val KEY_MUTED = "play_muted"

        /** Playback speeds offered by the player (slow motion first). */
        val SPEEDS: List<Float> = listOf(0.25f, 0.5f, 1f, 1.5f, 2f)
    }
}
