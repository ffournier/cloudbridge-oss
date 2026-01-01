// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.privategallery

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.provider.Settings
import android.view.TextureView
import androidx.activity.ComponentActivity
import androidx.core.app.MultiWindowModeChangedInfo
import androidx.core.app.PictureInPictureModeChangedInfo
import androidx.core.util.Consumer
import android.view.View
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.material.icons.outlined.BrokenImage
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.exoplayer.ExoPlayer
import androidx.paging.LoadState
import androidx.paging.compose.LazyPagingItems
import androidx.paging.compose.collectAsLazyPagingItems
import app.cloudbridge.android.core.designsystem.MessageState
import app.cloudbridge.android.core.designsystem.ZoomableBox
import app.cloudbridge.android.core.security.NoRecentsScreenshot
import app.cloudbridge.android.core.security.SecureScreen
import app.cloudbridge.android.core.security.findActivity
import coil3.ImageLoader
import coil3.compose.AsyncImage
import coil3.compose.AsyncImagePainter
import coil3.request.ImageRequest
import kotlinx.coroutines.delay

const val OFFLINE_MESSAGE =
    "Hidden photos are only available while your Mac is online. They are never stored on the hub or this phone."

/** The album's title everywhere it appears (Beta build only). */
const val HIDDEN_TITLE = "Hidden"

/**
 * Entry point of the Hidden album (CloudBridge Beta only). It owns a ViewModelStore that lives exactly as long as this
 * composable, so leaving the album (back, another tab, app lock, activity recreation) destroys the ViewModel, closes
 * the hub session and drops every private object. Nothing here uses rememberSaveable or SavedStateHandle.
 *
 * While composed: FLAG_SECURE (no screenshots or screen recording), no Recents snapshot, excluded from content
 * capture, and locked on screen off, app background (ON_STOP) and idle/absolute session expiry.
 */
@Composable
fun PrivateGallery(deps: PrivateGalleryDeps, onExit: () -> Unit, modifier: Modifier = Modifier) {
    SecureScreen()
    NoRecentsScreenshot()
    ExcludeFromContentCapture()
    val owner = remember { PrivateStoreOwner() }
    DisposableEffect(owner) { onDispose { owner.viewModelStore.clear() } }
    val appContext = LocalContext.current.applicationContext
    CompositionLocalProvider(LocalViewModelStoreOwner provides owner) {
        val vm: PrivateViewModel = viewModel(
            factory = viewModelFactory { initializer { PrivateViewModel(appContext, deps) } },
        )
        DisposableEffect(vm) { onDispose { vm.onLeave() } }
        LockOnScreenOff(vm)
        LockOnHostChanges(vm)
        PrivateRoute(vm, onExit, modifier)
    }
}

private class PrivateStoreOwner : ViewModelStoreOwner {
    override val viewModelStore = ViewModelStore()
}

/** ACTION_SCREEN_OFF (a protected system broadcast) locks immediately. Registered only while the album is shown. */
@Composable
private fun LockOnScreenOff(vm: PrivateViewModel) {
    val context = LocalContext.current.applicationContext
    DisposableEffect(vm) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, intent: Intent?) = vm.onSystemBroadcast(intent?.action)
        }
        ContextCompat.registerReceiver(
            context, receiver, IntentFilter(Intent.ACTION_SCREEN_OFF), ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        onDispose { runCatching { context.unregisterReceiver(receiver) } }
    }
}

/**
 * The hosting activity's own lifecycle: ON_PAUSE and ON_STOP lock immediately (ProcessLifecycleOwner's ON_STOP is
 * delayed); ON_PAUSE is ignored only while a biometric unlock is in flight (BiometricPrompt pauses the activity on
 * some devices). Entering multi-window or picture-in-picture locks, and the album cannot be unlocked while either is
 * active. Window modes come from the activity's own mode-change callbacks, plus a configuration-keyed check for the
 * state at entry.
 */
@Composable
private fun LockOnHostChanges(vm: PrivateViewModel) {
    val host = LocalContext.current.findActivity() as? ComponentActivity
    DisposableEffect(host, vm) {
        if (host == null) return@DisposableEffect onDispose { }
        val multi = Consumer<MultiWindowModeChangedInfo> { info ->
            vm.onWindowMode(info.isInMultiWindowMode, host.isInPictureInPictureMode)
        }
        val pip = Consumer<PictureInPictureModeChangedInfo> { info ->
            vm.onWindowMode(host.isInMultiWindowMode, info.isInPictureInPictureMode)
        }
        host.addOnMultiWindowModeChangedListener(multi)
        host.addOnPictureInPictureModeChangedListener(pip)
        onDispose {
            host.removeOnMultiWindowModeChangedListener(multi)
            host.removeOnPictureInPictureModeChangedListener(pip)
        }
    }
    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner, vm) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_STOP -> vm.onHostEvent(HostEvent.STOP)
                Lifecycle.Event.ON_PAUSE -> vm.onHostEvent(HostEvent.PAUSE)
                else -> Unit
            }
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    val activity = LocalContext.current.findActivity()
    val configuration = LocalConfiguration.current
    val multiWindow = activity?.isInMultiWindowMode == true
    val pip = activity?.isInPictureInPictureMode == true
    LaunchedEffect(configuration, multiWindow, pip) { vm.onWindowMode(multiWindow, pip) }
}

/** Keeps the window's content out of Android content capture (on-device intelligence) while the album is open. */
@Composable
private fun ExcludeFromContentCapture() {
    val view = LocalView.current
    DisposableEffect(view) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val previous = view.importantForContentCapture
            view.importantForContentCapture = View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
            onDispose { view.importantForContentCapture = previous }
        } else {
            onDispose { }
        }
    }
}

@Composable
private fun PrivateRoute(vm: PrivateViewModel, onExit: () -> Unit, modifier: Modifier) {
    // collectAsState (not ...WithLifecycle): a lock while stopped must drop the session from composition too.
    val session by vm.session.collectAsState()

    BackHandler(onBack = onExit) // the viewer registers its own, later (higher priority) handler

    Box(
        modifier
            .fillMaxSize()
            .pointerInput(vm) {
                // Any touch counts as interaction for the idle lock; events are observed, never consumed.
                awaitPointerEventScope {
                    while (true) {
                        awaitPointerEvent(PointerEventPass.Initial)
                        vm.onInteraction()
                    }
                }
            },
    ) {
        val s = session
        if (s == null) {
            LockGate(vm, onExit)
        } else {
            key(s) { UnlockedGallery(vm, s, onExit, onLock = vm::lockNow) }
        }
    }
}

@Composable
private fun Header(onExit: () -> Unit, onLock: (() -> Unit)?) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = onExit) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "Back to Photos") }
        Text(HIDDEN_TITLE, style = MaterialTheme.typography.headlineMedium, modifier = Modifier.weight(1f))
        if (onLock != null) {
            IconButton(onClick = onLock) { Icon(Icons.Outlined.Lock, contentDescription = "Lock hidden photos") }
        }
    }
}

private fun relockText(reason: RelockReason?): String = when (reason) {
    RelockReason.IDLE -> "Locked after five minutes without activity. "
    RelockReason.BACKGROUND -> "Locked when CloudBridge left the screen. "
    RelockReason.SCREEN_OFF -> "Locked when the screen turned off. "
    RelockReason.WINDOW_MODE -> "Locked when CloudBridge left full screen. "
    RelockReason.EXPIRED -> "Locked: sessions last at most 15 minutes. "
    RelockReason.HUB_DENIED -> "Locked because the hub could not confirm access. "
    else -> ""
}

@Composable
private fun LockGate(vm: PrivateViewModel, onExit: () -> Unit) {
    val context = LocalContext.current
    val activity = context.findActivity() as? FragmentActivity
    // Re-evaluated when an unlock attempt shows that the key is unusable (e.g. invalidated by a new fingerprint).
    val repair by vm.repairRequired.collectAsState()
    val availability = remember(activity, repair) {
        val local = activity?.let { PrivateAuth.availability(it, vm.keyState()) } ?: PrivateAvailability.UNSUPPORTED
        if (repair && local == PrivateAvailability.AVAILABLE) PrivateAvailability.NO_PRIVATE_KEY else local
    }
    val lastRelock by vm.lastRelock.collectAsState()
    val busy by vm.busy.collectAsState()
    val error by vm.error.collectAsState()
    val restricted by vm.windowRestricted.collectAsState()
    val prompt: () -> Unit = { activity?.let(vm::unlock) }

    // Prompt automatically on entry only; after a lock the user taps Unlock.
    LaunchedEffect(availability, restricted) {
        if (availability == PrivateAvailability.AVAILABLE && lastRelock == null && !restricted) prompt()
    }

    Column(Modifier.fillMaxSize()) {
        Header(onExit, onLock = null)
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            if (restricted) {
                MessageState(
                    Icons.Outlined.Lock,
                    "Hidden photos are locked",
                    "Hidden photos can't be shown in split-screen, pop-up view or picture-in-picture. " +
                        "Use CloudBridge full screen to unlock them.",
                )
                return@Box
            }
            when (availability) {
                PrivateAvailability.AVAILABLE -> MessageState(
                    Icons.Outlined.Lock,
                    "Hidden photos are locked",
                    buildString {
                        append(relockText(lastRelock))
                        append("Hidden photos come live from your Mac. They are never stored on the hub or this phone.")
                        error?.let { append("\n\n").append(it) }
                    },
                ) {
                    if (busy) CircularProgressIndicator() else Button(onClick = prompt) { Text("Unlock") }
                }
                PrivateAvailability.NO_SCREEN_LOCK -> MessageState(
                    Icons.Outlined.Lock,
                    "Set a screen lock first",
                    "Hidden photos open only after a strong biometric (fingerprint or face) confirms it's you. " +
                        "Set a screen lock and enrol a biometric in Android settings.",
                ) {
                    TextButton(onClick = {
                        runCatching { context.startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS)) }
                    }) { Text("Open security settings") }
                }
                PrivateAvailability.UNSUPPORTED -> MessageState(
                    Icons.Outlined.Lock,
                    "Hidden photos unavailable",
                    "They need a strong (class 3) biometric on Android 11 or later.",
                )
                PrivateAvailability.NO_PRIVATE_KEY -> MessageState(
                    Icons.Outlined.Lock,
                    "Pair this phone again",
                    "The Hidden album opens only with a fingerprint or face, using a key created when this phone is " +
                        "paired. This pairing has none (it was made before this version, or no fingerprint or face " +
                        "was set up then). Make sure a fingerprint or face is set up, then unpair and pair this phone " +
                        "again in Settings with a new code from the hub.",
                )
                PrivateAvailability.KEY_INVALIDATED -> MessageState(
                    Icons.Outlined.Lock,
                    "Pair this phone again",
                    "A fingerprint or face was added or removed on this phone, so the Hidden album's key was switched " +
                        "off. If you didn't add it yourself, remove any fingerprint or face you don't recognise " +
                        "first. Then unpair and pair this phone again in Settings to use the Hidden album.",
                )
            }
        }
    }
}

@Composable
private fun UnlockedGallery(vm: PrivateViewModel, session: PrivateSession, onExit: () -> Unit, onLock: () -> Unit) {
    val items = session.items.collectAsLazyPagingItems()
    val selected by session.selected.collectAsState()
    BackHandler(enabled = selected != null) { session.select(null) }
    // Plain remember: grid position is not written to saved instance state.
    val gridState = remember { LazyGridState() }

    Column(Modifier.fillMaxSize()) {
        Header(onExit, onLock)
        val scope by session.effectiveScope.collectAsState()
        if (scope == "synthetic") {
            Text(
                "Test mode: only CloudBridge's synthetic test photos are shown.",
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
        }
        val refresh = items.loadState.refresh
        Box(Modifier.fillMaxSize()) {
            when {
                refresh is LoadState.Error -> ErrorState(classifyPrivateError(refresh.error), onRetry = items::retry)
                items.itemCount == 0 && refresh is LoadState.Loading ->
                    CircularProgressIndicator(Modifier.align(Alignment.Center))
                items.itemCount == 0 && refresh is LoadState.NotLoading -> MessageState(
                    Icons.Outlined.VisibilityOff,
                    "No hidden photos",
                    "Your Mac's Hidden album is empty.",
                )
                else -> PrivateGrid(items, gridState, session.imageLoader, onOpen = session::select)
            }
        }
    }

    val open = selected
    if (open != null && open < items.itemCount) {
        PrivateViewer(vm, session, items, open, onIndex = session::select, onClose = { session.select(null) })
    }
}

@Composable
private fun ErrorState(kind: PrivateErrorKind, onRetry: () -> Unit) {
    val (title, body) = when (kind) {
        PrivateErrorKind.OFFLINE -> "Mac offline" to OFFLINE_MESSAGE
        PrivateErrorKind.TIMEOUT -> "Your Mac didn't answer in time" to "It may be busy or asleep. Try again."
        PrivateErrorKind.UNAVAILABLE -> "Hidden album unavailable" to "Your Mac couldn't read the Hidden album right now. Try again."
        PrivateErrorKind.UNAUTHORIZED -> "Not authorized" to "The hub ended this session. Unlock again."
        PrivateErrorKind.NETWORK -> "Hub unreachable" to "Check that this phone can reach the hub, then try again."
        PrivateErrorKind.OTHER -> "Couldn't load hidden photos" to "Try again."
    }
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        MessageState(Icons.Outlined.CloudOff, title, body) {
            if (kind != PrivateErrorKind.UNAUTHORIZED) Button(onClick = onRetry) { Text("Retry") }
        }
    }
}

@Composable
private fun PrivateGrid(
    items: LazyPagingItems<PrivateItem>,
    state: LazyGridState,
    loader: ImageLoader,
    onOpen: (Int) -> Unit,
) {
    val context = LocalContext.current
    LazyVerticalGrid(
        columns = GridCells.Adaptive(104.dp),
        state = state,
        modifier = Modifier.fillMaxSize(),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        // Index keys: offset paging can repeat an item if the album changes mid-scroll, and duplicate keys would crash.
        items(count = items.itemCount) { index ->
            val item = items[index]
            Box(
                Modifier
                    .aspectRatio(1f)
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                    .clickable(enabled = item != null) { onOpen(index) }
                    .semantics { contentDescription = if (item?.isVideo == true) "Hidden video" else "Hidden photo" },
            ) {
                if (item != null) {
                    AsyncImage(
                        model = ImageRequest.Builder(context).data(PrivateImage(item.id, PrivateImage.Kind.THUMB)).build(),
                        imageLoader = loader,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                    if (item.isVideo) {
                        Icon(
                            Icons.Filled.PlayCircle,
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.align(Alignment.BottomEnd).padding(6.dp).size(20.dp),
                        )
                    }
                }
            }
        }
        val append = items.loadState.append
        if (append is LoadState.Error) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                val kind = classifyPrivateError(append.error)
                Column(Modifier.fillMaxWidth().padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(if (kind == PrivateErrorKind.OFFLINE) OFFLINE_MESSAGE else "Couldn't load more.", style = MaterialTheme.typography.bodyMedium)
                    TextButton(onClick = items::retry) { Text("Retry") }
                }
            }
        }
    }
}

/** Full-resolution photos with zoom, and video playback. No share, export, download, edit or metadata. */
@Composable
private fun PrivateViewer(
    vm: PrivateViewModel,
    session: PrivateSession,
    items: LazyPagingItems<PrivateItem>,
    start: Int,
    onIndex: (Int) -> Unit,
    onClose: () -> Unit,
) {
    // PagerState(...) instead of rememberPagerState: the page index is not written to saved instance state.
    val pagerState = remember { PagerState(currentPage = start) { items.itemCount } }
    LaunchedEffect(pagerState) { snapshotFlow { pagerState.currentPage }.collect(onIndex) }

    Surface(Modifier.fillMaxSize(), color = Color.Black) {
        Box(Modifier.fillMaxSize()) {
            HorizontalPager(state = pagerState, beyondViewportPageCount = 0, modifier = Modifier.fillMaxSize()) { page ->
                val item = items[page]
                if (item != null) {
                    if (item.isVideo) {
                        VideoPage(vm, session, item, isCurrent = page == pagerState.currentPage)
                    } else {
                        PhotoPage(item, session.imageLoader)
                    }
                }
            }
            IconButton(onClick = onClose, modifier = Modifier.align(Alignment.TopStart).padding(8.dp)) {
                Icon(Icons.Outlined.Close, contentDescription = "Close", tint = Color.White)
            }
        }
    }
}

@Composable
private fun PhotoPage(item: PrivateItem, loader: ImageLoader) {
    val context = LocalContext.current
    var attempt by remember { mutableIntStateOf(0) }
    var error by remember { mutableStateOf<PrivateErrorKind?>(null) }

    Box(Modifier.fillMaxSize()) {
        ZoomableBox(Modifier.fillMaxSize(), maxScale = 8f, saveState = false) {
            Box(Modifier.fillMaxSize().semantics { contentDescription = "Hidden photo" }, contentAlignment = Alignment.Center) {
                // Thumbnail at once, then the ≈1600 px preview, then the full-resolution original on top.
                for (kind in listOf(PrivateImage.Kind.THUMB, PrivateImage.Kind.PREVIEW)) {
                    AsyncImage(
                        model = ImageRequest.Builder(context).data(PrivateImage(item.id, kind)).build(),
                        imageLoader = loader,
                        contentDescription = null,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
                key(attempt) {
                    AsyncImage(
                        model = ImageRequest.Builder(context).data(PrivateImage(item.id, PrivateImage.Kind.ORIGINAL)).build(),
                        imageLoader = loader,
                        contentDescription = null,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.fillMaxSize(),
                        onState = { st ->
                            error = (st as? AsyncImagePainter.State.Error)?.let { classifyPrivateError(it.result.throwable) }
                        },
                    )
                }
            }
        }
        val e = error
        if (e != null) {
            Surface(color = Color.Black.copy(alpha = 0.7f), modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth()) {
                Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Outlined.BrokenImage, contentDescription = null, tint = Color.White)
                    Text(
                        when (e) {
                            PrivateErrorKind.OFFLINE -> OFFLINE_MESSAGE
                            PrivateErrorKind.TIMEOUT -> "Your Mac didn't answer in time. Preview shown."
                            else -> "Full resolution unavailable. Preview shown."
                        },
                        color = Color.White,
                        modifier = Modifier.weight(1f).padding(horizontal = 8.dp),
                    )
                    TextButton(onClick = { error = null; attempt++ }) { Text("Retry") }
                }
            }
        }
    }
}

/**
 * Plays one hidden video through [PrivatePlayerFactory] (memory only, no cache, no media session or notification).
 * Custom controls and a plain TextureView instead of PlayerView: its controller's settings menu opens a PopupWindow
 * outside FLAG_SECURE, and its default SurfaceView is a separate surface.
 */
@androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
@Composable
private fun VideoPage(vm: PrivateViewModel, session: PrivateSession, item: PrivateItem, isCurrent: Boolean) {
    val context = LocalContext.current
    var started by remember { mutableStateOf(false) }
    if (!isCurrent) started = false

    Box(Modifier.fillMaxSize().semantics { contentDescription = "Hidden video" }, contentAlignment = Alignment.Center) {
        if (!started) {
            AsyncImage(
                model = ImageRequest.Builder(context).data(PrivateImage(item.id, PrivateImage.Kind.PREVIEW)).build(),
                imageLoader = session.imageLoader,
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize(),
            )
            IconButton(onClick = { started = true }, modifier = Modifier.size(72.dp)) {
                Icon(Icons.Filled.PlayCircle, contentDescription = "Play", tint = Color.White, modifier = Modifier.size(72.dp))
            }
        } else {
            // The effect owns the player from construction (review L4): it is built inside the effect, attached to
            // the session (released at once if the session is already closed), and released on dispose.
            var player by remember { mutableStateOf<ExoPlayer?>(null) }
            var playing by remember { mutableStateOf(true) }
            var failed by remember { mutableStateOf(false) }
            var position by remember { mutableFloatStateOf(0f) }
            var aspect by remember { mutableFloatStateOf(16f / 9f) }
            DisposableEffect(session, item.id) {
                val p = PrivatePlayerFactory.create(context.applicationContext, session.content, item.id, onTraffic = vm::onInteraction)
                if (!session.attachPlayer(p)) return@DisposableEffect onDispose { }
                val listener = object : Player.Listener {
                    override fun onIsPlayingChanged(isPlaying: Boolean) {
                        playing = isPlaying
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        failed = !PrivatePlayerFactory.isDenial(error)
                    }

                    override fun onVideoSizeChanged(videoSize: VideoSize) {
                        aspect = privateVideoAspect(videoSize.width, videoSize.height, videoSize.pixelWidthHeightRatio)
                    }
                }
                p.addListener(listener)
                p.playWhenReady = true
                player = p
                onDispose {
                    player = null
                    p.removeListener(listener)
                    session.detachPlayer(p) // releases the player (and its in-memory buffer)
                }
            }
            val active = player
            if (active != null) {
                LaunchedEffect(active) {
                    while (true) {
                        val d = active.duration
                        position = if (d > 0) (active.currentPosition.toFloat() / d).coerceIn(0f, 1f) else 0f
                        if (active.isPlaying) vm.onInteraction()
                        delay(500)
                    }
                }
                // A TextureView (composited into the window) rather than a SurfaceView, so FLAG_SECURE coverage
                // does not depend on separate-surface behaviour (review L6).
                AndroidView(
                    factory = { ctx -> TextureView(ctx).also(active::setVideoTextureView) },
                    onRelease = { tv -> active.clearVideoTextureView(tv) },
                    modifier = Modifier.fillMaxWidth().aspectRatio(privateVideoAspect(aspect)),
                )
            }
            Surface(color = Color.Black.copy(alpha = 0.6f), modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth()) {
                Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                    if (failed) Text("This video couldn't be played.", color = Color.White)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = { player?.let { if (it.isPlaying) it.pause() else it.play() } }) {
                            Icon(
                                if (playing) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                                contentDescription = if (playing) "Pause" else "Play",
                                tint = Color.White,
                            )
                        }
                        Slider(
                            value = position,
                            onValueChange = { f ->
                                position = f
                                player?.let { p -> if (p.duration > 0) p.seekTo((f * p.duration).toLong()) }
                            },
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }
    }
}
