// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.privategallery

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.exoplayer.ExoPlayer
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.paging.cachedIn
import coil3.ImageLoader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.HttpUrl
import okhttp3.OkHttpClient

/** The pinned hub connection of the current pairing (same client and CA on LAN and over Twingate). */
class PrivateConnection(val baseUrl: HttpUrl, val http: OkHttpClient, val clientId: String) {
    override fun toString(): String = "PrivateConnection"
}

/**
 * What the Beta app hands the Hidden album: the pinned connection and the Hidden album key registered at pairing
 * ([PrivateGalleryKeyStore]: strong biometric only, invalidated by a new enrolment). The step-up key is not part of
 * this: it also accepts the device credential and is never used here.
 */
class PrivateGalleryDeps(
    val connection: () -> PrivateConnection?,
    val keyState: () -> PrivateKeyState,
    /** Signs through BiometricPrompt(BIOMETRIC_STRONG) or throws [PrivateKeyUnusableException]; null = cancelled. */
    val sign: suspend (activity: FragmentActivity, payload: ByteArray) -> ByteArray?,
) {
    companion object {
        /** The Beta wiring for [key]; a null key (none created) reads as [PrivateKeyState.MISSING]. */
        fun of(connection: () -> PrivateConnection?, key: PrivateGalleryKeyStore?): PrivateGalleryDeps =
            PrivateGalleryDeps(
                connection = connection,
                keyState = { key?.state() ?: PrivateKeyState.MISSING },
                sign = { activity, payload ->
                    val store = key ?: throw PrivateKeyUnusableException(PrivateKeyState.MISSING)
                    store.sign(activity, payload, title = "Open hidden photos", subtitle = "Confirm with your fingerprint or face")
                },
            )
    }
}

/**
 * Everything private that exists while the gallery is unlocked: the session-bound content client, the paged list,
 * the memory-only image loader, the viewer selection and the current video player. Closed as a whole on lock.
 */
class PrivateSession internal constructor(
    parent: CoroutineScope,
    override val grant: PrivateSessionGrant,
    val content: PrivateContentApi,
    val imageLoader: ImageLoader,
) : PrivateSessionHandle {
    internal val scope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]))

    val items: Flow<PagingData<PrivateItem>> = Pager(
        config = PagingConfig(
            pageSize = PrivatePagingSource.PAGE_SIZE,
            initialLoadSize = PrivatePagingSource.PAGE_SIZE,
            prefetchDistance = PrivatePagingSource.PAGE_SIZE / 2,
            enablePlaceholders = false,
        ),
        pagingSourceFactory = { PrivatePagingSource(content) { reported -> _scope.update { PrivateScope.narrow(it, reported) } } },
    ).flow.cachedIn(scope)

    private val _scope = MutableStateFlow(PrivateScope.initial(grant.scope))
    /**
     * Effective scope: starts at the grant's and only ever NARROWS from list responses (a response can switch the
     * banner to synthetic, never widen beyond the grant). Unknown values are ignored.
     */
    val effectiveScope: StateFlow<String> = _scope.asStateFlow()

    private val _selected = MutableStateFlow<Int?>(null)
    /** Index into the paged list; never an id, and never saved to instance state. */
    val selected: StateFlow<Int?> = _selected.asStateFlow()

    private val players = PlayerSlot<ExoPlayer>(release = ::releaseOnMain)

    /** True once [close] ran: nothing private may be attached any more. */
    val isClosed: Boolean get() = players.isClosed

    fun select(index: Int?) {
        _selected.value = index
    }

    /**
     * The viewer registers its player so a lock from any thread releases it. Returns false, and releases [p] at
     * once, if the session is already closed (review L4).
     */
    fun attachPlayer(p: ExoPlayer?): Boolean = players.attach(p)

    /** Releases [p] if it is the attached player (the viewer's dispose). */
    fun detachPlayer(p: ExoPlayer) = players.detach(p)

    override fun close() {
        _selected.value = null
        scope.cancel()
        players.close()
        PrivateImageLoaderFactory.destroy(imageLoader)
    }

    private fun releaseOnMain(p: ExoPlayer) {
        val release = { runCatching { p.stop(); p.clearMediaItems(); p.release() } }
        if (Looper.myLooper() == Looper.getMainLooper()) release() else Handler(Looper.getMainLooper()).post { release() }
    }
}

/**
 * Holds at most one player for a session (pure Kotlin, unit-tested). Attaching after [close] releases the player
 * immediately; replacing or detaching releases the previous one; [close] releases the current one.
 */
class PlayerSlot<P : Any>(private val release: (P) -> Unit) {
    private var current: P? = null

    @Volatile
    var isClosed: Boolean = false
        private set

    @Synchronized
    fun attach(p: P?): Boolean {
        if (isClosed) {
            p?.let(release)
            return false
        }
        val old = current
        current = p
        if (old != null && old !== p) release(old)
        return true
    }

    @Synchronized
    fun detach(p: P) {
        if (current === p) current = null
        release(p)
    }

    @Synchronized
    fun close() {
        isClosed = true
        current?.let(release)
        current = null
    }
}

/**
 * Scoped to the Hidden album's own ViewModelStore (see [PrivateGallery]), so it is cleared when the user leaves.
 * Holds no SavedStateHandle: after process death nothing private is restored, and the gallery starts locked.
 */
class PrivateViewModel(
    private val appContext: Context,
    private val deps: PrivateGalleryDeps,
    clock: () -> Long = SystemClock::elapsedRealtime,
) : ViewModel() {

    private fun client(): PrivateHubClient? = deps.connection()?.let { PrivateHubClient(it.baseUrl, it.http) }

    /** Outlives this ViewModel so the hub session is deleted even when the section closes mid-request. */
    private val closeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val controller = PrivateController(
        clock = clock,
        closeScope = closeScope,
        authApi = ::client,
        newSession = { grant, onDenied ->
            val conn = checkNotNull(deps.connection()) { "unpaired" }
            val content = PrivateHubClient(conn.baseUrl, conn.http).content(grant, onDenied)
            PrivateSession(viewModelScope, grant, content, PrivateImageLoaderFactory.create(appContext, content))
        },
    )

    val session: StateFlow<PrivateSession?> get() = controller.session
    val lastRelock: StateFlow<RelockReason?> get() = controller.lastRelock

    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    private val processObserver = object : DefaultLifecycleObserver {
        override fun onStop(owner: LifecycleOwner) = controller.lock.onBackground()
    }

    init {
        ProcessLifecycleOwner.get().lifecycle.addObserver(processObserver)
        viewModelScope.launch {
            while (isActive) {
                delay(TIMEOUT_CHECK_MS)
                controller.checkTimeouts()
            }
        }
    }

    fun keyState(): PrivateKeyState = runCatching { deps.keyState() }.getOrDefault(PrivateKeyState.MISSING)

    private val _repairRequired = MutableStateFlow(false)
    /** True once an unlock showed that only a new pairing can help (no key here or on the hub, or invalidated). */
    val repairRequired: StateFlow<Boolean> = _repairRequired.asStateFlow()

    /** BiometricPrompt-signed step-up → hub session. Every entry needs a fresh one. */
    fun unlock(activity: FragmentActivity) {
        if (_busy.value || _windowRestricted.value) return
        val conn = deps.connection()
        if (conn == null) {
            _error.value = "This phone is not paired with a hub."
            return
        }
        _busy.value = true
        _error.value = null
        viewModelScope.launch {
            try {
                val opener = PrivateSessionOpener(PrivateHubClient(conn.baseUrl, conn.http), conn.clientId) { payload ->
                    deps.sign(activity, payload)
                }
                when (val r = controller.unlock(opener)) {
                    is UnlockResult.Refused -> {
                        _error.value = r.message
                        if (r.repairRequired) _repairRequired.value = true
                    }
                    UnlockResult.Cancelled -> _error.value = null
                    is UnlockResult.Opened -> _error.value = null
                }
            } finally {
                _busy.value = false
            }
        }
    }

    fun onInteraction() = controller.onInteraction()

    fun lockNow() = controller.lock.lockNow()

    fun onLeave() = controller.lock.onLeave()

    private val _windowRestricted = MutableStateFlow(false)
    /** True while the activity is in multi-window or picture-in-picture: the album stays locked. */
    val windowRestricted: StateFlow<Boolean> = _windowRestricted.asStateFlow()

    fun onHostEvent(event: HostEvent) {
        controller.onHostEvent(event)
    }

    fun onWindowMode(multiWindow: Boolean, pictureInPicture: Boolean) {
        _windowRestricted.value = multiWindow || pictureInPicture
        when {
            pictureInPicture -> onHostEvent(HostEvent.PICTURE_IN_PICTURE)
            multiWindow -> onHostEvent(HostEvent.MULTI_WINDOW)
        }
    }

    fun onSystemBroadcast(action: String?) {
        PrivateSystemEvents.onBroadcast(controller.lock, action)
    }

    override fun onCleared() {
        controller.dispose()
        ProcessLifecycleOwner.get().lifecycle.removeObserver(processObserver)
    }

    companion object {
        private const val TIMEOUT_CHECK_MS = 1_000L
    }
}
