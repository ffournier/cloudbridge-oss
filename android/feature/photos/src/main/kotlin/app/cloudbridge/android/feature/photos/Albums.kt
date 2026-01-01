// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.photos

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Animation
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.BurstMode
import androidx.compose.material.icons.outlined.CameraFront
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material.icons.outlined.Favorite
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Movie
import androidx.compose.material.icons.outlined.MotionPhotosOn
import androidx.compose.material.icons.outlined.Panorama
import androidx.compose.material.icons.outlined.People
import androidx.compose.material.icons.outlined.PhotoAlbum
import androidx.compose.material.icons.outlined.PhotoCamera
import androidx.compose.material.icons.outlined.Portrait
import androidx.compose.material.icons.outlined.RawOn
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.ScreenshotMonitor
import androidx.compose.material.icons.outlined.SlowMotionVideo
import androidx.compose.material.icons.outlined.Timelapse
import androidx.compose.material.icons.outlined.Videocam
import androidx.compose.material.icons.outlined.ViewInAr
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import app.cloudbridge.android.core.data.db.AlbumEntity
import app.cloudbridge.android.core.data.visibility.HubImageKeys
import app.cloudbridge.android.core.designsystem.Formats
import app.cloudbridge.android.core.designsystem.SecureSheetProperties
import app.cloudbridge.android.core.designsystem.SectionTitle
import coil3.compose.AsyncImage
import coil3.request.ImageRequest

/** Album sections in display order. Titles come localized from the hub; only section names are ours. */
enum class AlbumSection(val title: String) {
    SMART("Media types"),
    ALBUMS("My albums"),
    SHARED("Shared albums"),
    FOLDERS("Folders"),
}

/** Unknown kinds are shown as plain albums so a newer hub never breaks the list. */
fun albumSection(kind: String): AlbumSection = when (kind) {
    "smart" -> AlbumSection.SMART
    "shared" -> AlbumSection.SHARED
    "folder" -> AlbumSection.FOLDERS
    else -> AlbumSection.ALBUMS
}

/**
 * Apple's folder hierarchy (§3a): folders have `count` 0 and are the `parent_id` of what they contain. An item whose
 * parent the phone doesn't know is shown at the top level, so nothing is ever unreachable.
 */
object AlbumTree {
    fun parentOf(album: AlbumEntity, known: Set<String>): String? = album.parentId?.takeIf { it in known && it != album.id }

    /** Direct children of [folderId] (null = top level). */
    fun children(albums: List<AlbumEntity>, folderId: String?): List<AlbumEntity> {
        val known = albums.mapTo(HashSet()) { it.id }
        return albums.filter { parentOf(it, known) == folderId }
    }

    /** Folders first, then albums, each in the hub's order (Apple's own ordering inside a folder). */
    fun folderContents(albums: List<AlbumEntity>, folderId: String): List<AlbumEntity> =
        children(albums, folderId).sortedWith(compareBy<AlbumEntity> { if (it.kind == "folder") 0 else 1 }.thenBy { it.position })

    /** Items directly inside a folder (its own count is always 0 on the wire). */
    fun childCount(albums: List<AlbumEntity>, folderId: String): Int = children(albums, folderId).size

    /** Folder titles from the top level down to [folderId] (breadcrumb), guarding against cycles. */
    fun path(albums: List<AlbumEntity>, folderId: String?): List<AlbumEntity> {
        val byId = albums.associateBy { it.id }
        val out = ArrayDeque<AlbumEntity>()
        var id = folderId
        while (id != null && out.size < 32) {
            val a = byId[id] ?: break
            if (out.any { it.id == a.id }) break
            out.addFirst(a)
            id = a.parentId
        }
        return out.toList()
    }
}

/**
 * Groups the top-level albums by section, keeping the hub's order inside each, and hides empty smart albums.
 * Albums inside folders are reached through their folder.
 */
fun groupAlbums(albums: List<AlbumEntity>): List<Pair<AlbumSection, List<AlbumEntity>>> =
    AlbumTree.children(albums, null)
        .filterNot { albumSection(it.kind) == AlbumSection.SMART && it.count == 0L }
        .groupBy { albumSection(it.kind) }
        .toSortedMap(compareBy { it.ordinal })
        .map { it.key to it.value }

/** Icon of an Apple smart album by its §3a `smart_type`. */
internal fun smartIcon(smartType: String?): ImageVector = when (smartType) {
    "favorites" -> Icons.Outlined.Favorite
    "recently_added" -> Icons.Outlined.Schedule
    "videos" -> Icons.Outlined.Videocam
    "selfies" -> Icons.Outlined.CameraFront
    "live_photos" -> Icons.Outlined.MotionPhotosOn
    "portrait" -> Icons.Outlined.Portrait
    "panoramas" -> Icons.Outlined.Panorama
    "timelapses" -> Icons.Outlined.Timelapse
    "slomo" -> Icons.Outlined.SlowMotionVideo
    "bursts" -> Icons.Outlined.BurstMode
    "screenshots", "screen_recordings" -> Icons.Outlined.ScreenshotMonitor
    "animated" -> Icons.Outlined.Animation
    "long_exposures" -> Icons.Outlined.PhotoCamera
    "raw" -> Icons.Outlined.RawOn
    "cinematic" -> Icons.Outlined.Movie
    "spatial" -> Icons.Outlined.ViewInAr
    "unable_to_upload" -> Icons.Outlined.CloudOff
    else -> Icons.Outlined.AutoAwesome
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AlbumsSheet(
    albums: List<AlbumEntity>,
    thumbUrl: (String) -> String?,
    onPick: (AlbumEntity) -> Unit,
    onDismiss: () -> Unit,
) {
    // Variant entries (LocalLibraryEntries) are supplied by the app shell; stable builds supply none.
    val extras = LocalLibraryEntries.current
    var folderId by rememberSaveable { mutableStateOf<String?>(null) }
    // A folder that disappeared (refresh, purge of its last item) drops back to the top level.
    if (folderId != null && albums.none { it.id == folderId }) folderId = null
    ModalBottomSheet(onDismissRequest = onDismiss, properties = SecureSheetProperties) {
        BackHandler(folderId != null) { folderId = albums.firstOrNull { it.id == folderId }?.parentId?.takeIf { p -> albums.any { it.id == p } } }
        val open: (AlbumEntity) -> Unit = { a -> if (a.kind == "folder") folderId = a.id else onPick(a) }
        val current = folderId
        if (current == null) {
            val groups = groupAlbums(albums)
            if (groups.isEmpty() && extras.isEmpty()) {
                Text("The hub has not reported any albums yet.", modifier = Modifier.padding(24.dp), style = MaterialTheme.typography.bodyMedium)
            }
            LazyColumn(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                items(extras, key = { "x-${it.key}" }) { entry ->
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 64.dp).clip(MaterialTheme.shapes.medium)
                            .clickable {
                                onDismiss()
                                entry.onOpen()
                            }
                            .padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        Box(
                            Modifier.size(52.dp).clip(MaterialTheme.shapes.small).background(MaterialTheme.colorScheme.surfaceContainerHigh),
                            contentAlignment = Alignment.Center,
                        ) { Icon(entry.icon, contentDescription = null) }
                        Text(entry.label, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                        Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, contentDescription = null)
                    }
                }
                groups.forEach { (section, list) ->
                    item(key = "s-${section.name}") { SectionTitle(section.title) }
                    items(list, key = { it.id }) { album -> AlbumRow(album, albums, thumbUrl, open) }
                }
                item { Box(Modifier.padding(bottom = 32.dp)) }
            }
        } else {
            val path = AlbumTree.path(albums, current)
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = { folderId = path.dropLast(1).lastOrNull()?.id }) {
                    Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "Up one folder")
                }
                Text(path.joinToString(" › ") { it.title }, style = MaterialTheme.typography.titleMedium, maxLines = 1)
            }
            val contents = AlbumTree.folderContents(albums, current)
            if (contents.isEmpty()) {
                Text("This folder is empty.", modifier = Modifier.padding(24.dp), style = MaterialTheme.typography.bodyMedium)
            }
            LazyColumn(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                items(contents, key = { it.id }) { album -> AlbumRow(album, albums, thumbUrl, open) }
                item { Box(Modifier.padding(bottom = 32.dp)) }
            }
        }
    }
}

@Composable
private fun AlbumRow(album: AlbumEntity, all: List<AlbumEntity>, thumbUrl: (String) -> String?, onOpen: (AlbumEntity) -> Unit) {
    val loader = LocalHubImageLoader.current
    val coverId = album.coverId
    val cover = coverId?.let(thumbUrl)
    val section = albumSection(album.kind)
    Row(
        Modifier.fillMaxWidth().heightIn(min = 64.dp).clip(MaterialTheme.shapes.medium).clickable { onOpen(album) }.padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Box(
            Modifier.size(52.dp).clip(MaterialTheme.shapes.small).background(MaterialTheme.colorScheme.surfaceContainerHigh),
            contentAlignment = Alignment.Center,
        ) {
            if (loader != null && coverId != null && cover != null && section != AlbumSection.FOLDERS) {
                AsyncImage(
                    model = ImageRequest.Builder(LocalContext.current).data(cover)
                        .memoryCacheKey(HubImageKeys.thumb(coverId)).diskCacheKey(HubImageKeys.thumb(coverId)).build(),
                    imageLoader = loader,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                )
            } else {
                Icon(
                    when (section) {
                        AlbumSection.SMART -> smartIcon(album.smartType)
                        AlbumSection.SHARED -> Icons.Outlined.People
                        AlbumSection.FOLDERS -> Icons.Outlined.Folder
                        AlbumSection.ALBUMS -> Icons.Outlined.PhotoAlbum
                    },
                    contentDescription = null,
                )
            }
        }
        Column(Modifier.weight(1f)) {
            Text(album.title, style = MaterialTheme.typography.titleMedium)
            Text(
                if (album.kind == "folder") {
                    AlbumTree.childCount(all, album.id).let { if (it == 1) "1 item" else "$it items" }
                } else {
                    "${Formats.count(album.count)} items"
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (album.kind == "folder") Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, contentDescription = null)
    }
}
