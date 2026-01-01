// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.photos

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.annotation.OptIn
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.VolumeOff
import androidx.compose.material.icons.automirrored.outlined.VolumeUp
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.MotionPhotosOn
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.SlowMotionVideo
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import androidx.paging.compose.LazyPagingItems
import app.cloudbridge.android.core.data.db.AlbumEntity
import app.cloudbridge.android.core.data.db.AssetEntity
import app.cloudbridge.android.core.data.photos.KeysetPageMapper
import app.cloudbridge.android.core.data.photos.MediaLoad
import app.cloudbridge.android.core.data.photos.MediaRepository
import app.cloudbridge.android.core.data.photos.PhotosRepository
import app.cloudbridge.android.core.data.visibility.HubImageKeys
import app.cloudbridge.android.core.designsystem.Formats
import app.cloudbridge.android.core.designsystem.SecurePopupProperties
import app.cloudbridge.android.core.designsystem.SecureSheetProperties
import app.cloudbridge.android.core.designsystem.ZoomableBox
import app.cloudbridge.android.core.designsystem.photoSharedBounds
import app.cloudbridge.android.core.security.SecureScreen
import app.cloudbridge.android.feature.editor.EditRequest
import app.cloudbridge.android.feature.editor.LocalEditorNavigator
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.abs

/** Width from which the info panel sits beside the photo instead of in a bottom sheet (unfolded Fold). */
private val SIDE_PANEL_MIN_WIDTH = 600.dp

/**
 * Full-screen viewer: swipe between items, pinch/double-tap zoom, Live Photos (press and hold, or tap LIVE), video
 * with scrubbing, speed and mute, the info panel (swipe up, or the Info button; beside the photo when unfolded) and
 * Share. FLAG_SECURE covers the viewer and every dialog and sheet it opens.
 *
 * [onOpenAlbum]: optional; when given, album chips in the info panel open that album.
 */
@kotlin.OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun Viewer(
    assets: LazyPagingItems<AssetEntity>,
    initialId: String,
    photos: PhotosRepository,
    media: MediaRepository,
    playback: PlaybackViewModel,
    showBack: Boolean,
    onBack: () -> Unit,
    onPageChanged: (String) -> Unit,
    onOpenAlbum: ((AlbumEntity) -> Unit)? = null,
    // Scaffold slot: when set, the Info button asks the Photos scaffold to toggle its inline details pane (side/bottom
    // panel, tabletop deck) instead of opening the viewer's own panel or sheet...
    onShowInfo: ((String) -> Unit)? = null,
    // ... and swipe-up asks it to OPEN the pane (never closes it). Falls back to onShowInfo when not given.
    onOpenInfo: ((String) -> Unit)? = null,
) {
    SecureScreen()
    val snapshot = assets.itemSnapshotList
    val initialIndex = remember(initialId) { snapshot.indexOfFirst { it?.id == initialId } }
    var showInfo by rememberSaveable { mutableStateOf(false) }
    // When the scaffold takes over the details (placement changed from sheet to inline), the viewer's own panel closes
    // so the two never show side by side.
    LaunchedEffect(onShowInfo != null) { if (onShowInfo != null) showInfo = false }
    var current by remember(initialId) { mutableStateOf<AssetEntity?>(snapshot.firstOrNull { it?.id == initialId }) }
    val toggleInfo: () -> Unit = {
        val c = current
        if (onShowInfo != null) { if (c != null) onShowInfo(c.id) } else showInfo = !showInfo
    }
    val openInfo: () -> Unit = {
        val c = current
        val open = onOpenInfo ?: onShowInfo
        if (open != null) { if (c != null) open(c.id) } else showInfo = true
    }
    var sharing by remember { mutableStateOf<List<String>?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(notice) { if (notice != null) { delay(5_000); notice = null } }

    BoxWithConstraints(Modifier.fillMaxSize().background(Color.Black)) {
        val wide = maxWidth >= SIDE_PANEL_MIN_WIDTH
        Row(Modifier.fillMaxSize()) {
            Box(Modifier.weight(1f).fillMaxHeight()) {
                if (initialIndex < 0 || assets.itemCount == 0) {
                    // The selected item is not in the loaded pages (e.g. restored after process death): show it alone.
                    SingleAssetById(initialId, photos, media, playback, onSwipeUp = openInfo) { current = it }
                } else {
                    val pagerState = rememberPagerState(initialPage = initialIndex) { assets.itemCount }
                    LaunchedEffect(pagerState) {
                        snapshotFlow { pagerState.settledPage }.collectLatest { page ->
                            val a = assets.peek(page)
                            if (a != null) { current = a; onPageChanged(a.id) }
                            if (a?.isVideo != true) playback.pause()
                            if (a?.id != playback.liveAssetId.value) playback.stopLive()
                        }
                    }
                    HorizontalPager(state = pagerState, key = { i -> assets.peek(i)?.id ?: "p$i" }, beyondViewportPageCount = 1) { page ->
                        val asset = assets[page]
                        if (asset != null) {
                            AssetPage(asset, photos, media, playback, isCurrent = page == pagerState.currentPage, onSwipeUp = openInfo)
                        }
                    }
                }
                ViewerTopBar(current, showBack, onBack, Modifier.align(Alignment.TopStart))
                Row(
                    Modifier.align(Alignment.BottomCenter).safeDrawingPadding().padding(12.dp),
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    FilledTonalIconButton(onClick = toggleInfo) { Icon(Icons.Outlined.Info, contentDescription = "Info") }
                    FilledTonalIconButton(onClick = { current?.let { sharing = listOf(it.id) } }, enabled = current != null) {
                        Icon(Icons.Outlined.Share, contentDescription = "Share")
                    }
                    // Track 4 (docs/EDITING.md §9): present only inside the shell's EditorHost. Save as Copy is the
                    // only save the editor offers; the original is never modified.
                    LocalEditorNavigator.current?.let { editor ->
                        FilledTonalIconButton(
                            onClick = { current?.let { a -> playback.pause(); playback.stopLive(); editor.open(EditRequest(a.id, a.isVideo)) } },
                            enabled = current != null,
                        ) {
                            Icon(Icons.Outlined.Edit, contentDescription = "Edit")
                        }
                    }
                }
                notice?.let { Notice(it, Modifier.align(Alignment.TopCenter)) }
            }
            if (wide && showInfo) {
                Surface(Modifier.width(360.dp).fillMaxHeight(), tonalElevation = 2.dp) {
                    Column(Modifier.safeDrawingPadding()) {
                        Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 4.dp, top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text("Info", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                            IconButton(onClick = { showInfo = false }) { Icon(Icons.Outlined.Close, contentDescription = "Close info") }
                        }
                        current?.let { AssetInfoPanel(it.id, photos, onOpenAlbum = onOpenAlbum) }
                    }
                }
            }
        }
        if (!wide && showInfo) {
            ModalBottomSheet(onDismissRequest = { showInfo = false }, properties = SecureSheetProperties) {
                current?.let { AssetInfoPanel(it.id, photos, onOpenAlbum = onOpenAlbum) }
            }
        }
    }

    sharing?.let { ids -> ShareFlow(ids, photos, media, onFinished = { sharing = null }, onNotice = { notice = it }) }
}

@Composable
private fun ViewerTopBar(asset: AssetEntity?, showBack: Boolean, onBack: () -> Unit, modifier: Modifier) {
    Row(modifier.safeDrawingPadding().padding(8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (showBack) {
            FilledTonalIconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "Back to grid") }
        }
        if (asset != null) {
            Surface(shape = MaterialTheme.shapes.small, color = Color.Black.copy(alpha = 0.45f)) {
                Text(
                    Formats.dateTime(asset.createdAtMs),
                    color = Color.White,
                    style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                )
            }
        }
    }
}

@Composable
private fun Notice(text: String, modifier: Modifier) {
    Surface(modifier.safeDrawingPadding().padding(top = 56.dp, start = 16.dp, end = 16.dp), shape = MaterialTheme.shapes.medium, color = Color.Black.copy(alpha = 0.75f)) {
        Text(text, color = Color.White, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(12.dp))
    }
}

@Composable
private fun SingleAssetById(
    id: String,
    photos: PhotosRepository,
    media: MediaRepository,
    playback: PlaybackViewModel,
    onSwipeUp: () -> Unit,
    onLoaded: (AssetEntity) -> Unit,
) {
    var detail by remember(id) { mutableStateOf<AssetEntity?>(null) }
    LaunchedEffect(id) {
        detail = runCatching { photos.detail(id) }.getOrNull()?.let {
            AssetEntity(
                it.id, it.createdAt, KeysetPageMapper.parseInstantMs(it.createdAt), it.mediaType, it.subtypes.joinToString(","),
                it.width, it.height, it.durationS, it.favorite, it.hasThumb, it.originalCached,
                hasLiveVideo = it.hasLiveVideo == true, playbackStyle = it.playbackStyle, burstId = it.burstId,
            )
        }
        detail?.let(onLoaded)
    }
    val asset = detail
    if (asset == null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
    } else {
        AssetPage(asset, photos, media, playback, isCurrent = true, onSwipeUp = onSwipeUp)
    }
}

/**
 * Viewer gestures that coexist with zoom and the pager: they observe the Main pass after the zoomable child and
 * never consume. A one-finger upward swipe (not consumed by a zoomed pan) opens the info panel; a long press reports
 * its start and its release (Live Photo playback).
 */
private fun Modifier.viewerGestures(onSwipeUp: () -> Unit, onLongPress: (() -> Unit)?, onRelease: () -> Unit): Modifier =
    pointerInput(onLongPress != null) {
        val slop = viewConfiguration.touchSlop
        val swipe = 72.dp.toPx()
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Main)
            var longPressed = false
            var moved = false
            var multi = false
            var total = androidx.compose.ui.geometry.Offset.Zero
            val released = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                while (true) {
                    val e = awaitPointerEvent(PointerEventPass.Main)
                    if (e.changes.count { it.pressed } > 1) multi = true
                    val c = e.changes.firstOrNull { it.id == down.id } ?: return@withTimeoutOrNull true
                    if (!c.pressed) return@withTimeoutOrNull true
                    if (!c.isConsumed) total += c.position - c.previousPosition
                    if (total.getDistance() > slop) moved = true
                    if (moved) return@withTimeoutOrNull false
                }
                @Suppress("UNREACHABLE_CODE") false
            }
            if (released == null && !moved && !multi && onLongPress != null) {
                longPressed = true
                onLongPress()
            }
            // Keep tracking until every finger is up: swipe detection, or the end of the long press.
            if (released != true) {
                while (true) {
                    val e = awaitPointerEvent(PointerEventPass.Main)
                    if (e.changes.count { it.pressed } > 1) multi = true
                    val c = e.changes.firstOrNull { it.id == down.id }
                    if (c != null && !c.isConsumed) total += c.position - c.previousPosition
                    if (e.changes.none { it.pressed }) break
                }
            }
            if (longPressed) onRelease()
            else if (!multi && -total.y > swipe && abs(total.y) > 2 * abs(total.x)) onSwipeUp()
        }
    }

@Composable
private fun AssetPage(
    asset: AssetEntity,
    photos: PhotosRepository,
    media: MediaRepository,
    playback: PlaybackViewModel,
    isCurrent: Boolean,
    onSwipeUp: () -> Unit,
) {
    // Only the settled page is the shared element (grid <-> viewer, Track 3); neighbouring pages must not fly in.
    Box(if (isCurrent) Modifier.fillMaxSize().photoSharedBounds(asset.id) else Modifier.fillMaxSize()) {
        if (asset.isVideo) {
            VideoContent(asset, photos, media, playback, isCurrent, onSwipeUp)
        } else {
            PhotoContent(asset, photos, media, playback, isCurrent, onSwipeUp)
        }
    }
}

@Composable
private fun ThumbUnderlay(asset: AssetEntity, photos: PhotosRepository) {
    val loader = LocalHubImageLoader.current ?: return
    val url = photos.thumbUrl(asset.id) ?: return
    AsyncImage(
        model = ImageRequest.Builder(LocalContext.current).data(url)
            .memoryCacheKey(HubImageKeys.thumb(asset.id)).diskCacheKey(HubImageKeys.thumb(asset.id)).build(),
        imageLoader = loader,
        contentDescription = null,
        contentScale = ContentScale.Fit,
        modifier = Modifier.fillMaxSize(),
    )
}

/** Live Photo state of one page. */
private sealed interface LiveState {
    data object Idle : LiveState
    data object Loading : LiveState
    data object Playing : LiveState
    data class Unavailable(val message: String) : LiveState
}

@OptIn(UnstableApi::class)
@Composable
private fun PhotoContent(
    asset: AssetEntity,
    photos: PhotosRepository,
    media: MediaRepository,
    playback: PlaybackViewModel,
    isCurrent: Boolean,
    onSwipeUp: () -> Unit,
) {
    val loader = LocalHubImageLoader.current
    var state by remember(asset.id) { mutableStateOf<MediaLoad>(MediaLoad.Requesting) }
    LaunchedEffect(asset.id) { media.preview(asset.id).collect { state = it } }

    val scope = rememberCoroutineScope()
    val liveId by playback.liveAssetId.collectAsStateWithLifecycle()
    var live by remember(asset.id) { mutableStateOf<LiveState>(LiveState.Idle) }
    var liveJob by remember(asset.id) { mutableStateOf<Job?>(null) }
    var holding by remember(asset.id) { mutableStateOf(false) }
    val playingHere = liveId == asset.id
    if (!playingHere && live == LiveState.Playing) live = LiveState.Idle

    fun startLive(fromHold: Boolean) {
        liveJob?.cancel()
        liveJob = scope.launch {
            live = LiveState.Loading
            media.liveAvailability(asset.id).collect { s ->
                when (s) {
                    is MediaLoad.Ready -> {
                        val url = photos.liveUrl(asset.id)
                        if (url == null || (fromHold && !holding)) { live = LiveState.Idle; return@collect }
                        live = if (playback.playLive(asset.id, url) != null) LiveState.Playing else LiveState.Unavailable("Playback unavailable")
                    }
                    is MediaLoad.Unsupported -> live = LiveState.Unavailable("Live Photo playback needs a newer Mac connector")
                    is MediaLoad.MacOffline -> live = LiveState.Unavailable("Mac offline: Live Photo video unavailable")
                    is MediaLoad.Failed -> live = LiveState.Unavailable(s.message)
                    else -> Unit
                }
            }
        }
    }
    LaunchedEffect(isCurrent) { if (!isCurrent && playingHere) playback.stopLive() }
    LaunchedEffect(live) { if (live is LiveState.Unavailable) { delay(4_000); live = LiveState.Idle } }

    Box(
        Modifier.fillMaxSize().viewerGestures(
            onSwipeUp = onSwipeUp,
            onLongPress = if (asset.isLive) ({ holding = true; startLive(fromHold = true) }) else null,
            onRelease = { holding = false; liveJob?.cancel(); if (live == LiveState.Loading) live = LiveState.Idle; playback.stopLive() },
        ),
    ) {
        ZoomableBox(Modifier.fillMaxSize().semantics { contentDescription = "Photo from ${Formats.dateTime(asset.createdAtMs)}" }) {
            ThumbUnderlay(asset, photos)
            val ready = state as? MediaLoad.Ready
            if (ready?.file != null && loader != null) {
                AsyncImage(
                    model = ImageRequest.Builder(LocalContext.current).data(ready.file).memoryCacheKey(HubImageKeys.preview(asset.id)).build(),
                    imageLoader = loader,
                    contentDescription = null,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
        AnimatedVisibility(visible = playingHere && isCurrent, enter = fadeIn(), exit = fadeOut()) {
            val player = playback.livePlayer()
            if (player != null) {
                AndroidView(
                    factory = { ctx ->
                        PlayerView(ctx).apply {
                            useController = false
                            resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                            setShutterBackgroundColor(android.graphics.Color.TRANSPARENT)
                        }
                    },
                    update = { it.player = player },
                    onRelease = { it.player = null },
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
        if (asset.isLive) {
            LiveBadge(
                live,
                Modifier.align(Alignment.TopEnd).safeDrawingPadding().padding(12.dp),
                onTap = { if (playingHere) playback.stopLive() else startLive(fromHold = false) },
            )
        }
        PreviewStatus(state)
    }
}

@Composable
private fun LiveBadge(live: LiveState, modifier: Modifier, onTap: () -> Unit) {
    Column(modifier, horizontalAlignment = Alignment.End) {
        Surface(
            shape = MaterialTheme.shapes.small,
            color = Color.Black.copy(alpha = 0.55f),
            modifier = Modifier.clickable(onClickLabel = "Play Live Photo", onClick = onTap),
        ) {
            Row(Modifier.padding(horizontal = 8.dp, vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
                if (live == LiveState.Loading) CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp, color = Color.White)
                else Icon(Icons.Outlined.MotionPhotosOn, contentDescription = null, tint = Color.White, modifier = Modifier.size(16.dp))
                Spacer(Modifier.size(4.dp))
                Text("LIVE", color = Color.White, style = MaterialTheme.typography.labelMedium)
            }
        }
        if (live is LiveState.Unavailable) {
            Spacer(Modifier.size(6.dp))
            Surface(shape = MaterialTheme.shapes.small, color = Color.Black.copy(alpha = 0.7f)) {
                Text(live.message, color = Color.White, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(8.dp))
            }
        }
    }
}

@Composable
private fun PreviewStatus(state: MediaLoad) {
    val text = when (state) {
        is MediaLoad.WaitingForMac -> "Fetching full quality from the Mac…"
        is MediaLoad.MacOffline -> "Mac offline: preview unavailable, thumbnail shown"
        is MediaLoad.Failed -> "Preview unavailable, thumbnail shown. ${state.message}"
        else -> null
    } ?: return
    Box(Modifier.fillMaxSize().safeDrawingPadding().padding(top = 64.dp), contentAlignment = Alignment.TopCenter) {
        Surface(shape = MaterialTheme.shapes.small, color = Color.Black.copy(alpha = 0.6f)) {
            Row(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                if (state is MediaLoad.WaitingForMac) {
                    CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp, color = Color.White)
                    Spacer(Modifier.size(8.dp))
                }
                Text(text, color = Color.White, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@OptIn(UnstableApi::class)
@Composable
private fun VideoContent(
    asset: AssetEntity,
    photos: PhotosRepository,
    media: MediaRepository,
    playback: PlaybackViewModel,
    isCurrent: Boolean,
    onSwipeUp: () -> Unit,
) {
    var requested by rememberSaveable(asset.id) { mutableStateOf(playback.currentAssetId == asset.id) }
    var availability by remember(asset.id) { mutableStateOf<MediaLoad?>(null) }
    var controlsVisible by rememberSaveable(asset.id) { mutableStateOf(true) }
    LaunchedEffect(asset.id, requested) {
        availability = null
        if (requested) media.originalAvailability(asset.id).collect { availability = it }
    }
    val ready = availability is MediaLoad.Ready
    Box(Modifier.fillMaxSize().viewerGestures(onSwipeUp = onSwipeUp, onLongPress = null, onRelease = {}), contentAlignment = Alignment.Center) {
        if (ready && isCurrent) {
            val url = photos.originalUrl(asset.id)
            val player = url?.let { playback.playerFor(asset.id, it) }
            if (player != null) {
                AndroidView(
                    factory = { ctx -> PlayerView(ctx).apply { useController = false; resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT } },
                    update = { it.player = player },
                    onRelease = { it.player = null },
                    modifier = Modifier.fillMaxSize().clickable(onClickLabel = "Show or hide controls") { controlsVisible = !controlsVisible },
                )
                AnimatedVisibility(
                    visible = controlsVisible,
                    enter = fadeIn(),
                    exit = fadeOut(),
                    modifier = Modifier.align(Alignment.BottomCenter).safeDrawingPadding().padding(bottom = 72.dp),
                ) {
                    VideoControls(player, playback, slowMotion = asset.isSlowMotion)
                }
            }
        } else {
            ThumbUnderlay(asset, photos)
            when (availability) {
                null -> FilledTonalIconButton(onClick = { requested = true }, modifier = Modifier.size(72.dp)) {
                    Icon(Icons.Filled.PlayArrow, contentDescription = "Play video", modifier = Modifier.size(40.dp))
                }
                is MediaLoad.Requesting, is MediaLoad.WaitingForMac, is MediaLoad.Downloading -> CircularProgressIndicator()
                else -> Unit
            }
            PreviewStatus(
                when (val a = availability) {
                    is MediaLoad.MacOffline -> a
                    is MediaLoad.Failed -> a
                    is MediaLoad.WaitingForMac -> a
                    else -> MediaLoad.Requesting
                },
            )
            if (asset.isSlowMotion) {
                SlowMotionBadge(Modifier.align(Alignment.TopEnd).safeDrawingPadding().padding(12.dp))
            }
        }
    }
    if (availability is MediaLoad.MacOffline || availability is MediaLoad.Failed) {
        Box(Modifier.fillMaxSize().padding(bottom = 96.dp), contentAlignment = Alignment.BottomCenter) {
            TextButton(onClick = { requested = false }) { Text("Dismiss", color = Color.White) }
        }
    }
}

@Composable
private fun SlowMotionBadge(modifier: Modifier) {
    Surface(modifier, shape = MaterialTheme.shapes.small, color = Color.Black.copy(alpha = 0.55f)) {
        Row(Modifier.padding(horizontal = 8.dp, vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Outlined.SlowMotionVideo, contentDescription = null, tint = Color.White, modifier = Modifier.size(16.dp))
            Spacer(Modifier.size(4.dp))
            Text("SLO-MO", color = Color.White, style = MaterialTheme.typography.labelMedium)
        }
    }
}

/** "1:05" / "1:02:03". */
internal fun formatPlaybackTime(ms: Long): String {
    val s = (ms.coerceAtLeast(0) / 1000)
    return if (s >= 3600) String.format(Locale.US, "%d:%02d:%02d", s / 3600, (s % 3600) / 60, s % 60)
    else String.format(Locale.US, "%d:%02d", s / 60, s % 60)
}

/** "0.25×", "1×", "1.5×". */
internal fun formatSpeed(speed: Float): String =
    (if (speed == speed.toInt().toFloat()) speed.toInt().toString() else speed.toString().trimEnd('0')) + "×"

/**
 * Video controls: play/pause, a scrubber with the time under the finger, playback speed (slow motion
 * first), mute, and the slow-motion indication. The hub has no frame-thumbnail route, so scrubbing shows the time
 * and seeks the video itself.
 */
@Composable
private fun VideoControls(player: Player, playback: PlaybackViewModel, slowMotion: Boolean) {
    var position by remember(player) { mutableLongStateOf(0L) }
    var duration by remember(player) { mutableLongStateOf(0L) }
    var playing by remember(player) { mutableStateOf(player.isPlaying) }
    var scrub by remember(player) { mutableStateOf<Float?>(null) }
    var speedMenu by remember { mutableStateOf(false) }
    val speed by playback.speed.collectAsStateWithLifecycle()
    val muted by playback.muted.collectAsStateWithLifecycle()
    LaunchedEffect(player) {
        while (true) {
            if (scrub == null) position = player.currentPosition
            duration = player.duration.takeIf { it > 0 } ?: 0L
            playing = player.isPlaying
            delay(200)
        }
    }
    Surface(shape = MaterialTheme.shapes.large, color = Color.Black.copy(alpha = 0.6f), modifier = Modifier.padding(horizontal = 16.dp)) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(formatPlaybackTime(scrub?.let { (it * duration).toLong() } ?: position), color = Color.White, style = MaterialTheme.typography.labelMedium)
                val fraction = scrub ?: if (duration > 0) (position.toFloat() / duration).coerceIn(0f, 1f) else 0f
                Slider(
                    value = fraction,
                    onValueChange = { f -> scrub = f; if (duration > 0) player.seekTo((f * duration).toLong()) },
                    onValueChangeFinished = { scrub?.let { playback.seekTo((it * duration).toLong()) }; scrub = null },
                    enabled = duration > 0,
                    colors = SliderDefaults.colors(thumbColor = Color.White, activeTrackColor = Color.White),
                    modifier = Modifier.weight(1f).padding(horizontal = 8.dp).semantics { contentDescription = "Video position" },
                )
                Text(formatPlaybackTime(duration), color = Color.White, style = MaterialTheme.typography.labelMedium)
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                IconButton(onClick = { if (player.isPlaying) playback.pause() else player.play() }) {
                    Icon(if (playing) Icons.Filled.Pause else Icons.Filled.PlayArrow, contentDescription = if (playing) "Pause" else "Play", tint = Color.White)
                }
                Box {
                    TextButton(onClick = { speedMenu = true }) { Text(formatSpeed(speed), color = Color.White) }
                    DropdownMenu(expanded = speedMenu, onDismissRequest = { speedMenu = false }, properties = SecurePopupProperties) {
                        PlaybackViewModel.SPEEDS.forEach { s ->
                            DropdownMenuItem(
                                text = { Text(formatSpeed(s) + if (s < 1f) "  slow motion" else "") },
                                onClick = { playback.setSpeed(s); speedMenu = false },
                            )
                        }
                    }
                }
                IconButton(onClick = { playback.setMuted(!muted) }) {
                    Icon(
                        if (muted) Icons.AutoMirrored.Outlined.VolumeOff else Icons.AutoMirrored.Outlined.VolumeUp,
                        contentDescription = if (muted) "Unmute" else "Mute",
                        tint = Color.White,
                    )
                }
                Spacer(Modifier.weight(1f))
                if (slowMotion) {
                    Icon(Icons.Outlined.SlowMotionVideo, contentDescription = null, tint = Color.White, modifier = Modifier.size(16.dp))
                    Text(
                        if (speed < 1f) " Slo-mo · ${formatSpeed(speed)}" else " Slo-mo video: try 0.25×",
                        color = Color.White,
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            }
        }
    }
}

internal fun openInMaps(context: Context, lat: Double, lon: Double) {
    val uri = Uri.parse("geo:$lat,$lon?q=$lat,$lon")
    try {
        context.startActivity(Intent(Intent.ACTION_VIEW, uri))
    } catch (_: ActivityNotFoundException) {
        // No maps app installed; the coordinates remain visible as text.
    }
}
