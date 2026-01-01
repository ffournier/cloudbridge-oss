// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.photos

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.material.icons.outlined.MotionPhotosOn
import androidx.compose.material.icons.outlined.RadioButtonUnchecked
import androidx.compose.material.icons.outlined.Search
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshotFlow
import app.cloudbridge.android.core.data.photos.PagingStall
import androidx.compose.ui.geometry.Offset
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.InputChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.paging.LoadState
import androidx.paging.compose.LazyPagingItems
import app.cloudbridge.android.core.data.db.AlbumEntity
import app.cloudbridge.android.core.data.db.AssetEntity
import app.cloudbridge.android.core.data.visibility.HubImageKeys
import app.cloudbridge.android.core.designsystem.Formats
import app.cloudbridge.android.core.designsystem.MessageState
import app.cloudbridge.android.core.designsystem.photoSharedBounds
import app.cloudbridge.android.core.network.AssetFilter
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import java.time.Month
import java.time.format.TextStyle
import java.util.Locale

internal fun AssetFilter.label(): String = when (this) {
    AssetFilter.ALL -> "All"
    AssetFilter.FAVORITES -> "Favorites"
    AssetFilter.VIDEOS -> "Videos"
    AssetFilter.SCREENSHOTS -> "Screenshots"
    AssetFilter.SELFIES -> "Selfies"
    AssetFilter.RAW -> "RAW"
    AssetFilter.LIVE -> "Live"
    AssetFilter.RECENT -> "Last 30 days"
}

@Composable
internal fun FilterBar(
    filter: AssetFilter,
    album: AlbumEntity?,
    onFilter: (AssetFilter) -> Unit,
    onClearAlbum: () -> Unit,
    onOpenAlbums: () -> Unit,
    /** When given, a Search button opens `PhotosSearch`. */
    onOpenSearch: (() -> Unit)? = null,
) {
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (onOpenSearch != null) {
            IconButton(onClick = onOpenSearch) { Icon(Icons.Outlined.Search, contentDescription = "Search photos") }
        }
        TextButton(onClick = onOpenAlbums) {
            Icon(Icons.Outlined.PhotoLibrary, contentDescription = null)
            Text("  Albums")
        }
        if (album != null) {
            InputChip(
                selected = true,
                onClick = onClearAlbum,
                label = { Text(album.title) },
                trailingIcon = { Icon(Icons.Outlined.Close, contentDescription = "Clear album ${album.title}") },
            )
        }
        AssetFilter.entries.forEach { f ->
            FilterChip(selected = f == filter, onClick = { onFilter(f) }, label = { Text(f.label()) })
        }
    }
}

/**
 * Pinch on the grid changes density without blocking one-finger scrolling: only multi-touch gestures are consumed.
 */
private fun Modifier.pinchToChangeColumns(columns: Int, onChange: (Int) -> Unit): Modifier = pointerInput(columns) {
    awaitEachGesture {
        // Initial pass: see multi-touch before the grid's scrollable does, so a pinch never scrolls.
        awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        var accumulated = 1f
        var current = columns
        do {
            val event = awaitPointerEvent(PointerEventPass.Initial)
            val pressed = event.changes.count { it.pressed }
            if (pressed >= 2) {
                accumulated *= event.calculateZoom()
                val next = when {
                    accumulated > 1.25f -> current - 1
                    accumulated < 0.8f -> current + 1
                    else -> current
                }.coerceIn(PhotosViewModel.MIN_COLUMNS, PhotosViewModel.MAX_COLUMNS)
                if (next != current) {
                    current = next
                    accumulated = 1f
                    onChange(next)
                }
                event.changes.forEach { if (it.positionChanged()) it.consume() }
            }
        } while (event.changes.any { it.pressed })
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun PhotoGrid(
    items: LazyPagingItems<GridItem>,
    gridState: LazyGridState,
    columns: Int,
    months: Map<Pair<Int, Int>, Long>,
    showMonthCounts: Boolean,
    thumbUrl: (String) -> String?,
    onColumnsChange: (Int) -> Unit,
    onOpen: (AssetEntity) -> Unit,
    modifier: Modifier = Modifier,
    /** Multi-select: when given, long-press (and drag) selects, and taps toggle while selecting. */
    selection: GridSelection? = null,
    /** Called when the list is stuck at the end of the local rows ([PagingStall]). */
    onStalled: () -> Unit = {},
) {
    val currentColumns by rememberUpdatedState(columns)
    val currentOnStalled by rememberUpdatedState(onStalled)
    LaunchedEffect(items) {
        PagingStall.watch(snapshotFlow { items.loadState }) { currentOnStalled() }
    }
    val refresh = items.loadState.refresh
    val append = items.loadState.append
    // Selection pruning is event-driven in the Photos scaffold (purges, filter/album/jump changes), not derived from
    // the loaded window: ids on pages that are not loaded must stay selected.
    Column(modifier.fillMaxSize()) {
        if (refresh is LoadState.Loading) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (refresh is LoadState.Error && items.itemCount > 0) {
            Row(
                Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainerHigh).padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Outlined.CloudOff, contentDescription = null, modifier = Modifier.size(18.dp))
                Text(
                    "  Hub unreachable. Showing photos saved on this phone.",
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = { items.retry() }) { Icon(Icons.Outlined.Refresh, contentDescription = "Retry") }
            }
        }
        if (items.itemCount == 0 && refresh !is LoadState.Loading) {
            if (refresh is LoadState.Error) {
                MessageState(
                    icon = Icons.Outlined.CloudOff,
                    title = "Hub unreachable",
                    body = "Nothing is saved on this phone for this view yet. Check that you are on the LAN or connected through Twingate.",
                ) { TextButton(onClick = { items.retry() }) { Text("Try again") } }
            } else {
                MessageState(icon = Icons.Outlined.PhotoLibrary, title = "Nothing here", body = "The hub reports no items for this view.")
            }
            return@Column
        }
        LazyVerticalGrid(
            columns = GridCells.Fixed(columns),
            state = gridState,
            modifier = Modifier.fillMaxSize().pinchToChangeColumns(columns) { onColumnsChange(it) }
                .then(if (selection != null) Modifier.dragToSelect(gridState, items, selection) else Modifier),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            items(
                count = items.itemCount,
                key = { i -> items.peek(i)?.key ?: "i$i" },
                span = { i -> if (items.peek(i) is GridItem.Header) GridItemSpan(currentColumns) else GridItemSpan(1) },
                contentType = { i -> if (items.peek(i) is GridItem.Header) "h" else "p" },
            ) { i ->
                when (val item = items[i]) {
                    is GridItem.Header -> MonthHeader(item, months[item.year to item.month].takeIf { showMonthCounts })
                    is GridItem.Photo -> {
                        val selecting = selection?.active == true
                        Thumb(
                            item.asset,
                            thumbUrl(item.asset.id),
                            onOpen = { a -> if (selecting) selection?.toggle(a.id) else onOpen(a) },
                            selected = if (selecting) item.asset.id in selection!!.ids else null,
                        )
                    }
                    null -> Box(Modifier.aspectRatio(1f).background(MaterialTheme.colorScheme.surfaceContainer))
                }
            }
            // A failed APPEND used to stop paging silently; it now says so and offers a retry.
            if (append is LoadState.Error) {
                item(key = "append-error", span = { GridItemSpan(maxLineSpan) }, contentType = "e") {
                    Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Outlined.CloudOff, contentDescription = null, modifier = Modifier.size(18.dp))
                        Text("  Couldn't load more photos.", style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                        TextButton(onClick = { items.retry() }) { Text("Retry") }
                    }
                }
            }
        }
    }
}

@Composable
private fun MonthHeader(header: GridItem.Header, count: Long?) {
    val name = Month.of(header.month).getDisplayName(TextStyle.FULL, Locale.getDefault())
    Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 20.dp, bottom = 8.dp), verticalAlignment = Alignment.Bottom) {
        Text("$name ${header.year}", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.weight(1f))
        if (count != null) {
            Text("${Formats.count(count)} items", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/**
 * Long press on a photo starts selecting it; dragging (without lifting) extends the selection over the range, with
 * auto-scroll near the edges. Runs on the Initial pass so that, once selecting, the drag doesn't scroll the grid and
 * the release doesn't open the photo. A short press is left to the item's click.
 */
private fun Modifier.dragToSelect(gridState: LazyGridState, items: LazyPagingItems<GridItem>, selection: GridSelection): Modifier =
    pointerInput(selection) {
        fun idAt(pos: Offset): String? = gridState.layoutInfo.visibleItemsInfo.firstOrNull { info ->
            pos.x >= info.offset.x && pos.x < info.offset.x + info.size.width && pos.y >= info.offset.y && pos.y < info.offset.y + info.size.height
        }?.key as? String
        fun orderedIds(): List<String> = items.itemSnapshotList.items.mapNotNull { (it as? GridItem.Photo)?.asset?.id }
        val edge = 64.dp.toPx()
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            val start = idAt(down.position)
            val held = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                while (true) {
                    val e = awaitPointerEvent(PointerEventPass.Initial)
                    val c = e.changes.firstOrNull { it.id == down.id } ?: return@withTimeoutOrNull false
                    if (!c.pressed || e.changes.count { it.pressed } > 1) return@withTimeoutOrNull false
                    if ((c.position - down.position).getDistance() > viewConfiguration.touchSlop) return@withTimeoutOrNull false
                }
                @Suppress("UNREACHABLE_CODE") false
            }
            if (held != null || start == null || !orderedIds().contains(start)) return@awaitEachGesture
            // Long press: select the item under the finger; from now on this gesture belongs to the selection.
            val base = if (start in selection.ids) selection.ids else selection.ids + start
            selection.replace(base)
            var last = start
            while (true) {
                val e = awaitPointerEvent(PointerEventPass.Initial)
                val c = e.changes.firstOrNull { it.id == down.id } ?: break
                e.changes.forEach { it.consume() }
                if (!c.pressed) break
                val y = c.position.y
                val viewport = gridState.layoutInfo.viewportSize.height
                val scroll = when {
                    y < edge -> -(edge - y) / 4f
                    y > viewport - edge -> (y - (viewport - edge)) / 4f
                    else -> 0f
                }
                if (scroll != 0f) gridState.dispatchRawDelta(scroll)
                val over = idAt(c.position) ?: continue
                if (over != last) {
                    last = over
                    selection.replace(dragSelection(orderedIds(), base, start, over))
                }
            }
        }
    }

@Composable
internal fun Thumb(asset: AssetEntity, url: String?, onOpen: (AssetEntity) -> Unit, selected: Boolean? = null) {
    val loader = LocalHubImageLoader.current
    val description = buildString {
        append(if (asset.isVideo) "Video" else if (asset.isLive) "Live Photo" else "Photo")
        append(", ").append(Formats.dateTime(asset.createdAtMs))
        if (asset.favorite) append(", favorite")
        if (selected == true) append(", selected")
    }
    Box(
        Modifier
            .aspectRatio(1f)
            .photoSharedBounds(asset.id)
            .background(MaterialTheme.colorScheme.surfaceContainer)
            .clickable(onClickLabel = if (selected != null) "Toggle selection" else "Open") { onOpen(asset) }
            .semantics { contentDescription = description },
    ) {
        if (loader != null && url != null && asset.hasThumb) {
            AsyncImage(
                model = ImageRequest.Builder(androidx.compose.ui.platform.LocalContext.current)
                    .data(url)
                    .memoryCacheKey(HubImageKeys.thumb(asset.id))
                    .diskCacheKey(HubImageKeys.thumb(asset.id))
                    .build(),
                imageLoader = loader,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }
        if (asset.isVideo) {
            Icon(
                Icons.Filled.PlayCircle, contentDescription = null, tint = Color.White.copy(alpha = 0.9f),
                modifier = Modifier.align(Alignment.BottomStart).padding(4.dp).size(18.dp),
            )
        }
        if (asset.favorite) {
            Icon(
                Icons.Filled.Favorite, contentDescription = null, tint = Color.White.copy(alpha = 0.9f),
                modifier = Modifier.align(Alignment.BottomEnd).padding(4.dp).size(16.dp),
            )
        }
        if (asset.isLive && selected == null) {
            Icon(
                Icons.Outlined.MotionPhotosOn, contentDescription = null, tint = Color.White.copy(alpha = 0.9f),
                modifier = Modifier.align(Alignment.TopEnd).padding(4.dp).size(16.dp),
            )
        }
        if (selected != null) {
            if (selected) Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.25f)))
            Icon(
                if (selected) Icons.Filled.CheckCircle else Icons.Outlined.RadioButtonUnchecked,
                contentDescription = null,
                tint = if (selected) MaterialTheme.colorScheme.primary else Color.White,
                modifier = Modifier.align(Alignment.TopEnd).padding(4.dp).size(22.dp)
                    .then(if (selected) Modifier.background(Color.White, CircleShape) else Modifier),
            )
        }
    }
}
