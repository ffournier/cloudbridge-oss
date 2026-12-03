// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.photos

import androidx.activity.compose.BackHandler
import androidx.activity.compose.PredictiveBackHandler
import androidx.activity.BackEventCompat
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.ViewSidebar
import androidx.compose.material.icons.outlined.ArrowUpward
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.People
import androidx.compose.material.icons.outlined.Photo
import androidx.compose.material.icons.outlined.PhotoAlbum
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material.icons.outlined.CalendarMonth
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.movableContentOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.paging.compose.LazyPagingItems
import androidx.paging.compose.collectAsLazyPagingItems
import app.cloudbridge.android.core.adaptive.AreaInfo
import app.cloudbridge.android.core.adaptive.BackTarget
import app.cloudbridge.android.core.adaptive.GridDensity
import app.cloudbridge.android.core.adaptive.HingeAwareArea
import app.cloudbridge.android.core.adaptive.InfoPlacement
import app.cloudbridge.android.core.adaptive.LocalWindowModel
import app.cloudbridge.android.core.adaptive.WindowModel
import app.cloudbridge.android.core.adaptive.PaneBack
import app.cloudbridge.android.core.adaptive.PaneSpecs
import app.cloudbridge.android.core.adaptive.PaneState
import app.cloudbridge.android.core.adaptive.PhotosPaneInput
import app.cloudbridge.android.core.adaptive.PhotosPaneSpec
import app.cloudbridge.android.core.adaptive.Span
import app.cloudbridge.android.core.data.db.AlbumEntity
import app.cloudbridge.android.core.data.db.AssetEntity
import app.cloudbridge.android.core.data.photos.MediaRepository
import app.cloudbridge.android.core.data.photos.PhotosRepository
import app.cloudbridge.android.core.data.visibility.HubImageKeys
import app.cloudbridge.android.core.designsystem.Formats
import app.cloudbridge.android.core.designsystem.LayoutTokens
import app.cloudbridge.android.core.designsystem.LocalPhotoTransition
import app.cloudbridge.android.core.designsystem.LocalReducedMotion
import app.cloudbridge.android.core.designsystem.MessageState
import app.cloudbridge.android.core.designsystem.MotionTokens
import app.cloudbridge.android.core.designsystem.PhotoStage
import app.cloudbridge.android.core.designsystem.PhotoStageTheme
import app.cloudbridge.android.core.designsystem.PhotoTransitionScope
import app.cloudbridge.android.core.designsystem.SectionTitle
import app.cloudbridge.android.core.designsystem.Spacing
import app.cloudbridge.android.core.designsystem.motionScheme
import app.cloudbridge.android.core.network.AssetFilter
import app.cloudbridge.android.core.security.NoRecentsScreenshot
import app.cloudbridge.android.core.security.SecureScreen
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch

/**
 * Photos destination. The access gate below runs first; only when access is Allowed is the adaptive scaffold
 * ([PhotosContent]) composed, so every pane, window and posture inherits FLAG_SECURE, the no-Recents snapshot and the
 * visibility expiry gate (docs/UX_FOLD.md §Security).
 */
@Composable
fun PhotosRoute(
    viewModel: PhotosViewModel,
    playback: PlaybackViewModel,
    photos: PhotosRepository,
    media: MediaRepository,
    modifier: Modifier = Modifier,
    /** Told when the photo takes the whole window (single-pane or tabletop viewer) so the shell hides navigation. */
    onImmersiveChange: (Boolean) -> Unit = {},
) {
    // Review H2: on every resume, re-evaluate and check the rule synchronously against the clock, so content is never
    // shown for even one frame after deep sleep, a clock change or a missed tick.
    var resumes by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(viewModel) {
        viewModel.onResume()
        resumes++
        onPauseOrDispose { }
    }
    val access = viewModel.access.collectAsStateWithLifecycle().value
    // Reading `resumes` makes every resume recompose and re-run this synchronous check.
    val blockedNow = resumes >= 0 && access is PhotosAccess.Allowed && viewModel.blockedNow()

    // §5b: unless Allowed, nothing below is composed, so no cached thumbnail, preview, filmstrip, album or metadata can
    // be bound. Playback is also stopped by PlaybackViewModel itself (review L11).
    when {
        access is PhotosAccess.Checking -> {
            Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            return
        }
        access is PhotosAccess.Expired -> {
            VisibilityExpiredState(access.lastVerifiedAtMs, modifier, access.reverifying)
            return
        }
        access is PhotosAccess.WipeFailed -> {
            Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                MessageState(Icons.Outlined.VisibilityOff, "Photos are hidden for your privacy", WIPE_FAILED_TEXT)
            }
            return
        }
        access is PhotosAccess.Unconfirmed -> {
            Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                MessageState(Icons.Outlined.VisibilityOff, "Photos are hidden for your privacy", REVOCATIONS_UNCONFIRMED)
            }
            return
        }
        blockedNow -> {
            Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            return
        }
    }
    // Review L10: library content never goes into screenshots or the Recents snapshot. Such copies would escape the
    // revocation purge, so this applies under every policy.
    SecureScreen()
    NoRecentsScreenshot()
    PhotosContent(viewModel, playback, photos, media, modifier, onImmersiveChange)
}

const val REVOCATIONS_UNCONFIRMED =
    "Removed photos couldn't be confirmed with your hub. Reconnect to your hub or Mac to show your library again."

const val REVERIFYING_TEXT = "Re-verifying with your Mac…"

const val WIPE_FAILED_TEXT = "CloudBridge couldn't clear old data — reinstall or clear app storage."

/** "Visibility can't be verified — reconnect your Mac. Last verified: <time or never>." */
fun visibilityExpiredText(lastVerifiedAtMs: Long?): String =
    "Visibility can't be verified — reconnect your Mac. Last verified: " +
        (lastVerifiedAtMs?.let { Formats.dateTime(it) } ?: "never") + "."

@Composable
fun VisibilityExpiredState(lastVerifiedAtMs: Long?, modifier: Modifier = Modifier, reverifying: Boolean = false) {
    Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        MessageState(
            icon = Icons.Outlined.VisibilityOff,
            title = if (reverifying) REVERIFYING_TEXT else "Photos are hidden for your privacy",
            body = if (reverifying) {
                "Your new protection setting is active. Photos come back after your Mac confirms which ones are hidden."
            } else {
                visibilityExpiredText(lastVerifiedAtMs)
            },
        )
    }
}

private val PaneStateSaver = Saver<PaneState, List<Int>>(save = { it.toSaveable() }, restore = { PaneState.fromSaveable(it) })

/**
 * Everything the panes need, gathered once so each layout composes the same pieces (grid, library, viewer, details,
 * filmstrip) and state never depends on which layout is showing.
 */
private class PhotosPaneModel(
    val viewModel: PhotosViewModel,
    val playback: PlaybackViewModel,
    val photos: PhotosRepository,
    val media: MediaRepository,
    val gridState: LazyGridState,
    val gridItems: LazyPagingItems<GridItem>,
    val assets: LazyPagingItems<AssetEntity>,
    val filter: AssetFilter,
    val albumId: String?,
    val albums: List<AlbumEntity>,
    val months: Map<Pair<Int, Int>, Long>,
    val columns: Int,
    val selectedId: String?,
    /** Multi-select; hoisted here so it survives layout changes like the grid scroll state. */
    val selection: GridSelection,
    /** Info panel: an album chip opens that album in the grid. */
    val openAlbum: (AlbumEntity) -> Unit,
    /** Opens (never toggles) the inline details pane: the viewer's swipe-up. */
    val openInfo: () -> Unit,
    /** Timeline navigation (whole library only): scrubber model, current jump, picker. */
    val timeline: Timeline,
    val timelineAvailable: Boolean,
    val jumpMonth: Pair<Int, Int>?,
    val currentFraction: () -> Float,
    val onOpenTimeline: () -> Unit,
)

/**
 * The adaptive scaffold. Slots for the photos feature (lane T2 owns their content):
 * - grid: [GridScope] header, [FilterBar] (with Search), [SelectionActionBar] and [PhotoGrid] (multi-select);
 * - viewer: [Viewer] (its Info button calls back here through `onShowInfo` when an inline panel fits);
 * - details: [AssetInfoPanel] (inline) or the viewer's own side panel / secure sheet (compact);
 * - library: collections and albums ([groupAlbums]);
 * - search: [PhotosSearch], full screen inside this (already gated) scaffold.
 *
 * The selection lives in the ViewModel's SavedStateHandle and the grid scroll state is hoisted here, above every
 * layout, so fold/unfold, posture changes, split-screen resizes and process death keep both.
 */
@Composable
private fun PhotosContent(
    viewModel: PhotosViewModel,
    playback: PlaybackViewModel,
    photos: PhotosRepository,
    media: MediaRepository,
    modifier: Modifier,
    onImmersiveChange: (Boolean) -> Unit,
) {
    // Leaving the scaffold (access gate closes, destination changes) always gives navigation back.
    DisposableEffect(Unit) { onDispose { onImmersiveChange(false) } }
    val gridState = rememberLazyGridState()
    val gridItems = viewModel.gridItems.collectAsLazyPagingItems()
    val filter = viewModel.filter.collectAsStateWithLifecycle().value
    val albumId = viewModel.albumId.collectAsStateWithLifecycle().value
    val months = viewModel.months.collectAsStateWithLifecycle().value
    val anchorMs = viewModel.anchorMs.collectAsStateWithLifecycle().value
    var panes by rememberSaveable(stateSaver = PaneStateSaver) { mutableStateOf(PaneState()) }
    var showAlbumsSheet by rememberSaveable { mutableStateOf(false) }
    var showTimeline by rememberSaveable { mutableStateOf(false) }
    // Timeline navigation is offered for the whole library, where the hub's per-month counts describe the list.
    val timelineAvailable = filter == AssetFilter.ALL && albumId == null
    val timeline = remember(months) { Timeline(months.map { (ym, n) -> TimelineMonth(ym.first, ym.second, n) }) }
    val jumpMonth = remember(anchorMs) {
        anchorMs?.let { java.time.Instant.ofEpochMilli(it - 1).atZone(java.time.ZoneId.systemDefault()) }
            ?.let { it.year to it.monthValue }
    }
    // A jump shows the chosen month at the top; the anchored list then grows both ways from there. Only on a change
    // of anchor (not on first composition, which keeps a restored scroll position).
    var lastAnchor by rememberSaveable { mutableStateOf(anchorMs) }
    LaunchedEffect(anchorMs) {
        if (anchorMs != lastAnchor) {
            lastAnchor = anchorMs
            gridState.scrollToItem(0)
        }
    }
    // "Today" restarted the list (BackToToday): show its top. Only on a change, never on first composition.
    val resetToken = viewModel.resetToken.collectAsStateWithLifecycle().value
    var lastReset by rememberSaveable { mutableStateOf(resetToken) }
    LaunchedEffect(resetToken) {
        if (resetToken != lastReset) {
            lastReset = resetToken
            gridState.scrollToItem(0)
        }
    }
    // The photo at the top of the grid anchors every reload (each saved page starts a new PagingSource generation).
    LaunchedEffect(gridItems) {
        snapshotFlow {
            val first = gridState.firstVisibleItemIndex
            (first until minOf(first + 2, gridItems.itemCount))
                .firstNotNullOfOrNull { i -> (gridItems.peek(i) as? GridItem.Photo)?.asset }
        }.collect { viewModel.onVisibleItem(it) }
    }
    val currentFraction by remember(timeline, gridItems) {
        derivedStateOf {
            val i = gridState.firstVisibleItemIndex
            val ym = if (i < gridItems.itemCount) {
                when (val item = gridItems.peek(i)) {
                    is GridItem.Header -> item.year to item.month
                    is GridItem.Photo -> item.asset.yearMonth()
                    null -> null
                }
            } else {
                null
            }
            ym?.let { timeline.fractionOf(it.first, it.second) } ?: 0f
        }
    }
    val model = PhotosPaneModel(
        viewModel = viewModel,
        playback = playback,
        photos = photos,
        media = media,
        gridState = gridState,
        gridItems = gridItems,
        assets = viewModel.assets.collectAsLazyPagingItems(),
        filter = filter,
        albumId = albumId,
        albums = viewModel.albums.collectAsStateWithLifecycle().value,
        months = months,
        columns = viewModel.columns.collectAsStateWithLifecycle().value,
        selectedId = viewModel.selectedId.collectAsStateWithLifecycle().value,
        selection = rememberGridSelection(),
        openAlbum = { album ->
            playback.stop()
            viewModel.select(null)
            panes = panes.copy(infoOpen = false)
            viewModel.setAlbum(album.id)
            viewModel.setFilter(AssetFilter.ALL)
        },
        openInfo = { panes = panes.copy(infoOpen = true) },
        timeline = timeline,
        timelineAvailable = timelineAvailable,
        jumpMonth = jumpMonth,
        currentFraction = { currentFraction },
        onOpenTimeline = { showTimeline = true },
    )
    // The selection follows purges exactly, and starts over when the list itself changes (filter, album, jump).
    LaunchedEffect(model.selection) { viewModel.purges.collect { model.selection.onPurge(it) } }
    var lastListKey by rememberSaveable { mutableStateOf(listOf(filter.name, albumId ?: "", anchorMs?.toString() ?: "")) }
    LaunchedEffect(filter, albumId, anchorMs) {
        val key = listOf(filter.name, albumId ?: "", anchorMs?.toString() ?: "")
        if (key != lastListKey) {
            lastListKey = key
            model.selection.clear()
        }
    }
    // Metadata search: full screen inside the Allowed branch, with its own Back handling and viewer.
    var showSearch by rememberSaveable { mutableStateOf(false) }
    if (showSearch) {
        LaunchedEffect(Unit) { onImmersiveChange(false) }
        PhotosSearch(viewModel, playback, photos, media, onClose = { showSearch = false }, modifier = modifier.fillMaxSize())
        return
    }
    val openSearch: () -> Unit = {
        // Nothing keeps playing behind the search screen, and the scaffold comes back without a stale viewer or panel.
        playback.stop()
        viewModel.select(null)
        panes = panes.copy(infoOpen = false)
        model.selection.clear()
        showSearch = true
    }
    val selectedId = model.selectedId
    val window = LocalWindowModel.current

    HingeAwareArea(modifier.fillMaxSize()) { area ->
        val spec = PaneSpecs.photos(
            PhotosPaneInput(area.widthDp, area.heightDp, area.posture, area.localHinge, panes.libraryRequested, selectedId != null),
        )
        val open: (AssetEntity) -> Unit = { asset ->
            val switching = selectedId != null && selectedId != asset.id
            if (selectedId != asset.id) playback.stop()
            viewModel.select(asset.id)
            // A different photo tapped while the viewer pane is showing: re-centre the viewer on it.
            panes = panes.onOpenPhoto(area.widthDp).let { if (switching) it.onExternalJump() else it }
        }
        val close: () -> Unit = {
            playback.stop()
            viewModel.select(null)
        }
        val jumpTo: (String) -> Unit = { id ->
            if (id != selectedId) {
                playback.stop()
                viewModel.select(id)
                panes = panes.onExternalJump()
            }
        }
        // Only a compact WINDOW hides navigation for the single-pane viewer: on a 600-680 dp window the rail makes the
        // area compact, and hiding it would widen the area back into columns (and bring the rail back) in a loop.
        val windowCompact = (window?.widthDp ?: area.widthDp) < WindowModel.MEDIUM_MIN_WIDTH
        val immersive = (spec is PhotosPaneSpec.Single && spec.showViewer && windowCompact) || spec is PhotosPaneSpec.Tabletop
        LaunchedEffect(immersive) { onImmersiveChange(immersive) }
        val detailPlacement = (spec as? PhotosPaneSpec.Columns)?.detail?.let { InfoPlacement.of(it.size, area.heightDp) }
        val infoInline = panes.infoOpen && when (spec) {
            is PhotosPaneSpec.Tabletop -> true
            is PhotosPaneSpec.Columns -> detailPlacement != null && detailPlacement != InfoPlacement.SHEET
            is PhotosPaneSpec.Single -> false
        }

        when (spec) {
            is PhotosPaneSpec.Single -> SinglePane(
                model, spec, area, onOpen = open, onClose = close, onOpenAlbums = { showAlbumsSheet = true }, onOpenSearch = openSearch,
            )
            is PhotosPaneSpec.Columns -> ColumnsPane(
                model = model,
                spec = spec,
                area = area,
                infoOpen = panes.infoOpen,
                placement = detailPlacement,
                viewerEpoch = panes.viewerEpoch,
                onOpen = open,
                onToggleLibrary = { panes = panes.toggleLibrary(currentlyShown = spec.library != null) },
                onToggleInfo = { panes = panes.toggleInfo() },
                onOpenAlbums = { showAlbumsSheet = true },
                onOpenSearch = openSearch,
            )
            is PhotosPaneSpec.Tabletop -> TabletopPane(
                model = model,
                spec = spec,
                infoOpen = panes.infoOpen,
                viewerEpoch = panes.viewerEpoch,
                onToggleInfo = { panes = panes.toggleInfo() },
                onJump = jumpTo,
                onClose = close,
            )
        }

        // Back, innermost first. The single-pane viewer registers its own predictive handler (SinglePane).
        when (PaneBack.target(spec, selectedId != null, infoInline)) {
            BackTarget.CLOSE_INFO -> BackHandler { panes = panes.copy(infoOpen = false) }
            BackTarget.CLOSE_VIEWER -> if (spec !is PhotosPaneSpec.Single) BackHandler { close() }
            BackTarget.NONE -> Unit
        }
    }

    if (showAlbumsSheet) {
        AlbumsSheet(
            albums = model.albums,
            thumbUrl = viewModel::thumbUrl,
            onPick = {
                viewModel.setAlbum(it.id)
                viewModel.setFilter(AssetFilter.ALL)
                showAlbumsSheet = false
            },
            onDismiss = { showAlbumsSheet = false },
        )
    }

    if (showTimeline && timelineAvailable) {
        TimelinePickerSheet(
            timeline = timeline,
            onPick = { m ->
                viewModel.jumpTo(m.year, m.month)
                showTimeline = false
            },
            onDismiss = { showTimeline = false },
        )
    }
}

// ---------------------------------------------------------------------------------------------------------------
// Single pane (cover display, phones, narrow split-screen, pop-up windows)
// ---------------------------------------------------------------------------------------------------------------

/**
 * One pane at a time. Grid -> viewer is a shared-element transition (the tapped cell grows into the photo); Back is
 * predictive: the photo shrinks toward the grid while the gesture is in progress and lands back in its cell.
 */
@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
private fun SinglePane(
    model: PhotosPaneModel,
    spec: PhotosPaneSpec.Single,
    area: AreaInfo,
    onOpen: (AssetEntity) -> Unit,
    onClose: () -> Unit,
    onOpenAlbums: () -> Unit,
    onOpenSearch: () -> Unit,
) {
    val motion = motionScheme()
    val reduced = LocalReducedMotion.current
    val target = model.selectedId.takeIf { spec.showViewer }
    // The asset last shown in the viewer: the grid scrolls it into view on return so the shared element has a home.
    var lastViewed by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(target) { if (target != null) lastViewed = target }

    SharedTransitionLayout(Modifier.fillMaxSize()) {
        AnimatedContent(
            targetState = target,
            contentKey = { it != null },
            transitionSpec = { motion.viewerEnter() togetherWith motion.viewerExit() },
            label = "photos-single",
        ) { id ->
            val transition = if (reduced) null else PhotoTransitionScope(this@SharedTransitionLayout, this@AnimatedContent)
            CompositionLocalProvider(LocalPhotoTransition provides transition) {
                if (id == null) {
                    LaunchedEffect(Unit) { lastViewed?.let { scrollGridTo(model, it) } }
                    GridPane(
                        model, widthDp = area.widthDp, compact = true, libraryShown = null, onToggleLibrary = null,
                        onOpen = onOpen, onOpenAlbums = onOpenAlbums, onOpenSearch = onOpenSearch,
                    )
                } else {
                    PredictiveViewer(model, id, onClose)
                }
            }
        }
    }
}

@Composable
private fun PredictiveViewer(model: PhotosPaneModel, id: String, onClose: () -> Unit) {
    val reduced = LocalReducedMotion.current
    var progress by remember { mutableFloatStateOf(0f) }
    var fromLeftEdge by remember { mutableStateOf(true) }
    PredictiveBackHandler { events: Flow<BackEventCompat> ->
        try {
            events.collect { event ->
                progress = event.progress
                fromLeftEdge = event.swipeEdge == BackEventCompat.EDGE_LEFT
            }
            onClose()
        } catch (e: CancellationException) {
            progress = 0f
            throw e
        }
    }
    val p = if (reduced) 0f else progress
    PhotoStageTheme {
        Box(
            Modifier
                .fillMaxSize()
                .background(PhotoStage.background)
                .graphicsLayer {
                    val scale = 1f - (1f - MotionTokens.BACK_MIN_SCALE) * p
                    scaleX = scale
                    scaleY = scale
                    translationX = (if (fromLeftEdge) 1f else -1f) * 24.dp.toPx() * p
                    shape = androidx.compose.foundation.shape.RoundedCornerShape((MotionTokens.BACK_MAX_CORNER_DP * p).dp)
                    clip = p > 0f
                },
        ) {
            Viewer(
                assets = model.assets,
                initialId = id,
                photos = model.photos,
                media = model.media,
                playback = model.playback,
                showBack = true,
                onBack = onClose,
                onPageChanged = { newId -> if (newId != model.selectedId) model.viewModel.select(newId) },
                onOpenAlbum = model.openAlbum,
            )
        }
    }
}

private suspend fun scrollGridTo(model: PhotosPaneModel, assetId: String) {
    val index = model.gridItems.itemSnapshotList.indexOfFirst { (it as? GridItem.Photo)?.asset?.id == assetId }
    if (index < 0) return
    val visible = model.gridState.layoutInfo.visibleItemsInfo
    if (visible.none { it.index == index }) model.gridState.scrollToItem(index)
}

// ---------------------------------------------------------------------------------------------------------------
// Columns (inner display, tablets, DeX): library | grid | viewer (+ details)
// ---------------------------------------------------------------------------------------------------------------

@Composable
private fun ColumnsPane(
    model: PhotosPaneModel,
    spec: PhotosPaneSpec.Columns,
    area: AreaInfo,
    infoOpen: Boolean,
    placement: InfoPlacement?,
    viewerEpoch: Int,
    onOpen: (AssetEntity) -> Unit,
    onToggleLibrary: () -> Unit,
    onToggleInfo: () -> Unit,
    onOpenAlbums: () -> Unit,
    onOpenSearch: () -> Unit,
) {
    val motion = motionScheme()
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    // Spans are physical. Without a hinge, RTL mirrors the reading order; a hinge-aligned split keeps its physical
    // sides (mirroring would put a pane across the fold).
    val mirror = rtl && !spec.hingeAligned
    fun Span.x(): Float = if (mirror) area.widthDp - end else start

    val gridX by animateDpAsState(spec.grid.x().dp, motion.spatial(), label = "grid-x")
    val gridW by animateDpAsState(spec.grid.size.dp, motion.spatial(), label = "grid-w")
    var lastLibrary by remember { mutableStateOf(spec.library) }
    if (spec.library != null) lastLibrary = spec.library

    Box(Modifier.fillMaxSize()) {
        AnimatedVisibility(
            visible = spec.library != null,
            enter = motion.paneEnter(fromStart = true),
            exit = motion.paneExit(toStart = true),
            modifier = lastLibrary?.let { Modifier.absoluteOffset(x = it.x().dp).width(it.size.dp).fillMaxHeight() } ?: Modifier,
        ) {
            LibraryPane(model)
        }
        Box(Modifier.absoluteOffset { IntOffset(gridX.roundToPx(), 0) }.width(gridW).fillMaxHeight()) {
            GridPane(
                model,
                widthDp = spec.grid.size,
                compact = false,
                libraryShown = spec.library != null,
                onToggleLibrary = onToggleLibrary,
                onOpen = onOpen,
                onOpenAlbums = onOpenAlbums,
                onOpenSearch = onOpenSearch,
            )
        }
        spec.detail?.let { detail ->
            Box(Modifier.absoluteOffset(x = detail.x().dp).width(detail.size.dp).fillMaxHeight()) {
                DetailPane(model, infoOpen = infoOpen, placement = placement ?: InfoPlacement.SHEET, viewerEpoch = viewerEpoch, onToggleInfo = onToggleInfo)
            }
        }
        if (!spec.hingeAligned) {
            // A hairline at the leading edge of every pane after the first.
            val dividers = listOfNotNull(spec.library?.let { spec.grid }, spec.detail)
            dividers.forEach { span ->
                val x = if (mirror) area.widthDp - span.start else span.start
                Box(
                    Modifier.absoluteOffset(x = x.dp).width(LayoutTokens.paneDivider).fillMaxHeight()
                        .background(MaterialTheme.colorScheme.outlineVariant),
                )
            }
        }
    }
}

@Composable
private fun DetailPane(model: PhotosPaneModel, infoOpen: Boolean, placement: InfoPlacement, viewerEpoch: Int, onToggleInfo: () -> Unit) {
    val id = model.selectedId
    PhotoStageTheme {
        Box(
            Modifier.fillMaxSize().background(PhotoStage.background).semantics { paneTitle = "Photo viewer" },
        ) {
            if (id == null) {
                EmptyViewer()
                return@Box
            }
            val inline = placement != InfoPlacement.SHEET
            val current by rememberUpdatedState(model)
            val toggle by rememberUpdatedState(onToggleInfo)
            // One movable viewer: opening or closing the details panel moves it between the Row/Column/full layouts
            // without recreating it (zoom, pager position, video and Live state survive).
            val movableViewer = remember {
                movableContentOf { m: Modifier, vid: String, inl: Boolean, epoch: Int ->
                    // Recreated (re-centred) only when the grid or filmstrip picks another photo; pager swipes keep it.
                    Box(m) { key(epoch) {
                        Viewer(
                            assets = current.assets,
                            initialId = vid,
                            photos = current.photos,
                            media = current.media,
                            playback = current.playback,
                            showBack = false,
                            onBack = {},
                            onPageChanged = { newId -> if (newId != current.selectedId) current.viewModel.select(newId) },
                            onShowInfo = if (inl) ({ toggle() }) else null,
                            onOpenInfo = if (inl) ({ current.openInfo() }) else null,
                            onOpenAlbum = { current.openAlbum(it) },
                        )
                    } }
                }
            }
            val viewer: @Composable (Modifier) -> Unit = { m -> movableViewer(m, id, inline, viewerEpoch) }
            when {
                infoOpen && placement == InfoPlacement.SIDE -> Row(Modifier.fillMaxSize()) {
                    viewer(Modifier.weight(1f).fillMaxHeight())
                    InfoPanel(model, id, onToggleInfo, Modifier.width(InfoPlacement.SIDE_PANEL_WIDTH.dp).fillMaxHeight())
                }
                infoOpen && placement == InfoPlacement.BOTTOM -> Column(Modifier.fillMaxSize()) {
                    viewer(Modifier.weight(0.58f).fillMaxWidth())
                    InfoPanel(model, id, onToggleInfo, Modifier.weight(0.42f).fillMaxWidth())
                }
                else -> viewer(Modifier.fillMaxSize())
            }
        }
    }
}

@Composable
private fun EmptyViewer() {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(Spacing.m)) {
            Icon(Icons.Outlined.Photo, contentDescription = null, tint = PhotoStage.onStageMuted, modifier = Modifier.size(40.dp))
            Text("Choose a photo", style = MaterialTheme.typography.headlineMedium, color = PhotoStage.onStage)
            Text(
                "Pick something from the grid to see it here.",
                style = MaterialTheme.typography.bodyMedium,
                color = PhotoStage.onStageMuted,
            )
        }
    }
}

@Composable
private fun InfoPanel(model: PhotosPaneModel, id: String, onClose: () -> Unit, modifier: Modifier) {
    Surface(modifier.semantics { paneTitle = "Photo details" }, color = PhotoStage.deck) {
        Box(Modifier.fillMaxSize()) {
            AssetInfoPanel(id, model.photos, Modifier.padding(top = Spacing.l, bottom = Spacing.xl), onOpenAlbum = model.openAlbum)
            IconButton(onClick = onClose, modifier = Modifier.align(Alignment.TopEnd).padding(Spacing.xs)) {
                Icon(Icons.Outlined.Close, contentDescription = "Close details")
            }
        }
    }
}

// ---------------------------------------------------------------------------------------------------------------
// Tabletop: photo above the hinge, control deck below
// ---------------------------------------------------------------------------------------------------------------

@Composable
private fun TabletopPane(
    model: PhotosPaneModel,
    spec: PhotosPaneSpec.Tabletop,
    infoOpen: Boolean,
    viewerEpoch: Int,
    onToggleInfo: () -> Unit,
    onJump: (String) -> Unit,
    onClose: () -> Unit,
) {
    val id = model.selectedId ?: return
    PhotoStageTheme {
        Column(Modifier.fillMaxSize().background(PhotoStage.background)) {
            Box(Modifier.fillMaxWidth().height(spec.stage.size.dp).semantics { paneTitle = "Photo viewer" }) {
                // A filmstrip jump re-centres the viewer on the new photo.
                key(viewerEpoch) {
                    Viewer(
                        assets = model.assets,
                        initialId = id,
                        photos = model.photos,
                        media = model.media,
                        playback = model.playback,
                        showBack = false,
                        onBack = onClose,
                        onPageChanged = { newId -> if (newId != model.selectedId) model.viewModel.select(newId) },
                        onShowInfo = { onToggleInfo() },
                        onOpenInfo = { model.openInfo() },
                        onOpenAlbum = model.openAlbum,
                    )
                }
            }
            Spacer(Modifier.height((spec.deck.start - spec.stage.end).dp))
            TabletopDeck(model, id, infoOpen, onToggleInfo, onJump, onClose, Modifier.fillMaxWidth().height(spec.deck.size.dp))
        }
    }
}

@Composable
private fun TabletopDeck(
    model: PhotosPaneModel,
    id: String,
    infoOpen: Boolean,
    onToggleInfo: () -> Unit,
    onJump: (String) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier,
) {
    val current = model.assets.itemSnapshotList.firstOrNull { it?.id == id }
    Surface(modifier.semantics { paneTitle = "Photo controls" }, color = PhotoStage.deck) {
        Column(Modifier.fillMaxSize().padding(horizontal = Spacing.l, vertical = Spacing.s)) {
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onClose) {
                    Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = null)
                    Text("  Grid")
                }
                Text(
                    current?.let { Formats.dateTime(it.createdAtMs) } ?: "",
                    style = MaterialTheme.typography.titleMedium,
                    color = PhotoStage.onStage,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).padding(horizontal = Spacing.m).semantics { heading() },
                )
                IconToggleButton(
                    checked = infoOpen,
                    onCheckedChange = { onToggleInfo() },
                    modifier = Modifier.semantics { stateDescription = if (infoOpen) "Details shown" else "Filmstrip shown" },
                ) {
                    Icon(Icons.Outlined.Info, contentDescription = "Details")
                }
            }
            if (infoOpen) {
                AssetInfoPanel(id, model.photos, Modifier.weight(1f).padding(bottom = Spacing.s), onOpenAlbum = model.openAlbum)
            } else {
                Filmstrip(model, id, onJump, Modifier.fillMaxWidth().weight(1f))
            }
        }
    }
}

@Composable
private fun Filmstrip(model: PhotosPaneModel, selectedId: String, onJump: (String) -> Unit, modifier: Modifier) {
    val listState = rememberLazyListState()
    val loader = LocalHubImageLoader.current
    val context = LocalContext.current
    LaunchedEffect(selectedId) {
        val index = model.assets.itemSnapshotList.indexOfFirst { it?.id == selectedId }
        if (index >= 0) listState.animateScrollToItem((index - 2).coerceAtLeast(0))
    }
    LazyRow(
        state = listState,
        modifier = modifier.semantics { contentDescription = "Filmstrip" },
        horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        items(count = model.assets.itemCount, key = { i -> model.assets.peek(i)?.id ?: "f$i" }) { i ->
            val asset = model.assets[i]
            val selected = asset?.id == selectedId
            val url = asset?.let { model.viewModel.thumbUrl(it.id) }
            Box(
                Modifier
                    .size(64.dp)
                    .clip(MaterialTheme.shapes.extraSmall)
                    .background(PhotoStage.deckRaised)
                    .then(if (selected) Modifier.border(2.dp, MaterialTheme.colorScheme.primary, MaterialTheme.shapes.extraSmall) else Modifier)
                    .clickable(enabled = asset != null) { asset?.let { onJump(it.id) } }
                    .semantics {
                        this.selected = selected
                        contentDescription = asset?.let { (if (it.isVideo) "Video, " else "Photo, ") + Formats.dateTime(it.createdAtMs) } ?: "Loading"
                    },
            ) {
                if (asset != null && loader != null && url != null && asset.hasThumb) {
                    AsyncImage(
                        model = ImageRequest.Builder(context).data(url)
                            .memoryCacheKey(HubImageKeys.thumb(asset.id)).diskCacheKey(HubImageKeys.thumb(asset.id)).build(),
                        imageLoader = loader,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------------------------------------------
// Grid and library panes
// ---------------------------------------------------------------------------------------------------------------

@Composable
private fun GridPane(
    model: PhotosPaneModel,
    widthDp: Float,
    compact: Boolean,
    libraryShown: Boolean?,
    onToggleLibrary: (() -> Unit)?,
    onOpen: (AssetEntity) -> Unit,
    onOpenAlbums: () -> Unit,
    onOpenSearch: () -> Unit,
) {
    val album = model.albums.firstOrNull { it.id == model.albumId }
    // 0.3.1: the header always says what the grid shows (library total, album, or "Filtered: …" + Show all).
    val scope = remember(model.filter, model.albumId, model.albums, model.months, model.jumpMonth) {
        GridScope.of(model.filter, model.albumId, model.albums, model.months, anchor = model.jumpMonth)
    }
    Column(Modifier.fillMaxSize().semantics { paneTitle = "Photo grid" }) {
        Row(
            Modifier.fillMaxWidth().padding(
                start = if (compact) Spacing.pageCompact else Spacing.xl,
                top = Spacing.m,
                end = Spacing.s,
                bottom = Spacing.xs,
            ),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (onToggleLibrary != null && libraryShown != null) {
                IconToggleButton(
                    checked = libraryShown,
                    onCheckedChange = { onToggleLibrary() },
                    modifier = Modifier.semantics { stateDescription = if (libraryShown) "Library shown" else "Library hidden" },
                ) {
                    Icon(Icons.AutoMirrored.Outlined.ViewSidebar, contentDescription = "Library")
                }
            }
            Column(Modifier.weight(1f)) {
                Text(
                    scope.title,
                    style = if (compact) MaterialTheme.typography.headlineMedium else MaterialTheme.typography.headlineLarge,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.semantics { heading() },
                )
                Text(
                    listOfNotNull(scope.subtitle, scope.count?.let { "${Formats.count(it)} items" }).joinToString(" · "),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.labelLarge,
                    color = if (scope.filtered) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (scope.filtered) {
                TextButton(onClick = {
                    model.viewModel.clearJump()
                    model.viewModel.setAlbum(null)
                    model.viewModel.setFilter(AssetFilter.ALL)
                }) { Text("Show all") }
            }
            if (model.timelineAvailable) {
                IconButton(onClick = model.onOpenTimeline) {
                    Icon(Icons.Outlined.CalendarMonth, contentDescription = "Go to a year or month")
                }
            }
            // The chips (and their Search button) are hidden while the library pane is open: keep Search reachable.
            if (libraryShown == true) {
                IconButton(onClick = onOpenSearch) { Icon(Icons.Outlined.Search, contentDescription = "Search") }
            }
        }
        // With the library pane open, collections live there; otherwise the chips and the albums sheet do.
        if (libraryShown != true) {
            FilterBar(
                filter = model.filter,
                album = album,
                onFilter = model.viewModel::setFilter,
                onClearAlbum = { model.viewModel.setAlbum(null) },
                onOpenAlbums = onOpenAlbums,
                onOpenSearch = onOpenSearch,
            )
        }
        model.jumpMonth?.let { (y, m) -> JumpBar(y, m, onClear = model.viewModel::clearJump) }
        // Multi-select: the action bar appears while something is selected.
        SelectionActionBar(model.selection, model.photos, model.media)
        val gridColumns = GridDensity.columns(model.columns, widthDp, PhotosViewModel.MIN_COLUMNS, PhotosViewModel.MAX_COLUMNS)
        val jumped = model.jumpMonth != null
        val showToday by remember(gridColumns, jumped) {
            derivedStateOf { BackToToday.visible(model.gridState.firstVisibleItemIndex, gridColumns, jumped) }
        }
        val coroutines = rememberCoroutineScope()
        Box(Modifier.fillMaxSize()) {
            PhotoGrid(
                items = model.gridItems,
                gridState = model.gridState,
                columns = gridColumns,
                months = model.months,
                showMonthCounts = model.filter == AssetFilter.ALL && model.albumId == null,
                thumbUrl = model.viewModel::thumbUrl,
                onColumnsChange = model.viewModel::setColumns,
                onOpen = onOpen,
                selection = model.selection,
                onStalled = model.viewModel::onPagingStalled,
            )
            if (model.timelineAvailable && !model.timeline.isEmpty) {
                TimelineScrubber(
                    timeline = model.timeline,
                    currentFraction = model.currentFraction(),
                    onJump = { m -> model.viewModel.jumpTo(m.year, m.month) },
                    modifier = Modifier.align(Alignment.TopEnd),
                )
            }
            // "Today": after a long scroll or a month jump, one tap returns to the newest photos. Bottom centre, clear
            // of the scrubber on the right edge and of the selection bar above the grid.
            // Fully qualified: inside this Box the enclosing Column's scoped overload would otherwise be picked.
            androidx.compose.animation.AnimatedVisibility(
                visible = showToday,
                enter = fadeIn() + slideInVertically { it },
                exit = fadeOut() + slideOutVertically { it },
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = Spacing.l),
            ) {
                ExtendedFloatingActionButton(
                    text = { Text("Today") },
                    icon = { Icon(Icons.Outlined.ArrowUpward, contentDescription = null) },
                    onClick = {
                        if (BackToToday.restartsList(model.gridState.firstVisibleItemIndex, gridColumns, jumped)) {
                            // A fresh newest-first Pager; the reset effect in PhotosContent scrolls to the top.
                            model.viewModel.backToToday()
                        } else {
                            coroutines.launch { model.gridState.animateScrollToItem(0) }
                        }
                    },
                )
            }
        }
    }
}

/** The navigation pane: collections (filters) and albums. No entry for the suspended Hidden gallery exists here. */
@Composable
private fun LibraryPane(model: PhotosPaneModel) {
    val groups = groupAlbums(model.albums)
    Surface(Modifier.fillMaxSize().semantics { paneTitle = "Library" }, color = MaterialTheme.colorScheme.surfaceContainerLow) {
        LazyColumn(Modifier.fillMaxSize().padding(horizontal = Spacing.m)) {
            item(key = "lib-title") {
                Text(
                    "Library",
                    style = MaterialTheme.typography.headlineSmall,
                    modifier = Modifier.padding(start = Spacing.s, top = Spacing.l, bottom = Spacing.s).semantics { heading() },
                )
            }
            items(AssetFilter.entries, key = { "f-${it.name}" }) { f ->
                LibraryRow(
                    title = f.label(),
                    selected = model.albumId == null && model.filter == f,
                    onClick = {
                        model.viewModel.setAlbum(null)
                        model.viewModel.setFilter(f)
                    },
                    leading = { Icon(if (f == AssetFilter.ALL) Icons.Outlined.PhotoLibrary else Icons.Outlined.AutoAwesome, contentDescription = null) },
                )
            }
            groups.forEach { (section, list) ->
                item(key = "s-${section.name}") { SectionTitle(section.title, Modifier.padding(start = Spacing.s)) }
                items(list, key = { "a-${it.id}" }) { album ->
                    LibraryRow(
                        title = album.title,
                        subtitle = "${Formats.count(album.count)} items",
                        selected = model.albumId == album.id,
                        onClick = {
                            model.viewModel.setAlbum(album.id)
                            model.viewModel.setFilter(AssetFilter.ALL)
                        },
                        leading = { AlbumCover(album, section, model.viewModel::thumbUrl) },
                    )
                }
            }
            if (groups.isEmpty()) {
                item(key = "no-albums") {
                    Text(
                        "The hub has not reported any albums yet.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(Spacing.s),
                    )
                }
            }
            item(key = "lib-end") { Spacer(Modifier.height(Spacing.xxl)) }
        }
    }
}

@Composable
private fun LibraryRow(
    title: String,
    selected: Boolean,
    onClick: () -> Unit,
    leading: @Composable () -> Unit,
    subtitle: String? = null,
) {
    val container = if (selected) MaterialTheme.colorScheme.secondaryContainer else androidx.compose.ui.graphics.Color.Transparent
    val content = if (selected) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurface
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp)
            .clip(MaterialTheme.shapes.extraLarge)
            .background(container)
            .clickable(onClick = onClick)
            .padding(horizontal = Spacing.m, vertical = Spacing.xs)
            .semantics(mergeDescendants = true) { this.selected = selected },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.m),
    ) {
        CompositionLocalProvider(androidx.compose.material3.LocalContentColor provides content) {
            leading()
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (subtitle != null) {
                    Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun AlbumCover(album: AlbumEntity, section: AlbumSection, thumbUrl: (String) -> String?) {
    val loader = LocalHubImageLoader.current
    val coverId = album.coverId
    val url = coverId?.let(thumbUrl)
    Box(
        Modifier.size(36.dp).clip(MaterialTheme.shapes.extraSmall).background(MaterialTheme.colorScheme.surfaceContainerHigh),
        contentAlignment = Alignment.Center,
    ) {
        if (loader != null && url != null) {
            AsyncImage(
                model = ImageRequest.Builder(LocalContext.current).data(url)
                    .memoryCacheKey(HubImageKeys.thumb(coverId)).diskCacheKey(HubImageKeys.thumb(coverId)).build(),
                imageLoader = loader,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Icon(
                when (section) {
                    AlbumSection.SMART -> Icons.Outlined.AutoAwesome
                    AlbumSection.SHARED -> Icons.Outlined.People
                    AlbumSection.FOLDERS -> Icons.Outlined.Folder
                    AlbumSection.ALBUMS -> Icons.Outlined.PhotoAlbum
                },
                contentDescription = null,
                modifier = Modifier.size(20.dp),
            )
        }
    }
}
