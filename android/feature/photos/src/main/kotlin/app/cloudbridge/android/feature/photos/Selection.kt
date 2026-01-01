// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.photos

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.cloudbridge.android.core.data.photos.MediaRepository
import app.cloudbridge.android.core.data.photos.PhotosRepository
import app.cloudbridge.android.core.data.visibility.PurgeEvent

/**
 * Multi-select state of the grid: long-press starts it, dragging extends it over a range, taps toggle.
 * Survives fold/unfold; dropped with the grid when content is blocked. Ids no longer in the grid (purged) are pruned.
 */
@Stable
class GridSelection(initial: Set<String> = emptySet()) {
    var ids: Set<String> by mutableStateOf(initial)
        private set

    val active: Boolean get() = ids.isNotEmpty()

    fun toggle(id: String) {
        ids = if (id in ids) ids - id else ids + id
    }

    fun add(values: Collection<String>) {
        ids = ids + values
    }

    fun replace(values: Set<String>) {
        ids = values
    }

    fun clear() {
        ids = emptySet()
    }

    /** Keeps only ids still present (a purge or a new filter removes the others). */
    fun retain(present: Set<String>) {
        if (ids.any { it !in present }) ids = ids.filterTo(LinkedHashSet()) { it in present }
    }

    /**
     * A purge removes exactly the purged ids ([PurgeEvent.All]: everything). Ids on pages that are merely not loaded
     * (paging window, process restore) stay selected.
     */
    fun onPurge(event: PurgeEvent) {
        when (event) {
            is PurgeEvent.All -> clear()
            is PurgeEvent.Ids -> if (ids.any { it in event.ids }) ids = ids.filterTo(LinkedHashSet()) { it !in event.ids }
        }
    }

    companion object {
        val Saver: Saver<GridSelection, ArrayList<String>> = Saver(
            save = { ArrayList(it.ids) },
            restore = { GridSelection(it.toSet()) },
        )
    }
}

@Composable
fun rememberGridSelection(): GridSelection = rememberSaveable(saver = GridSelection.Saver) { GridSelection() }

/**
 * Range selection while dragging after a long press: the items between [anchor] and [current] (inclusive, in grid
 * order) are added to what was selected when the drag began ([base]). Pure, for tests.
 */
internal fun dragSelection(orderedIds: List<String>, base: Set<String>, anchor: String, current: String): Set<String> {
    val a = orderedIds.indexOf(anchor)
    val c = orderedIds.indexOf(current)
    if (a < 0 || c < 0) return base
    val range = orderedIds.subList(minOf(a, c), maxOf(a, c) + 1)
    return base + range
}

/**
 * Bar shown above the grid while selecting: count and Share (as shown / original, remove location). Write-back
 * (favourite, add to album) ships disabled in this release with no UI, so no such action is
 * shown. Delete, hide and remove are never offered.
 */
@Composable
fun SelectionActionBar(
    selection: GridSelection,
    photos: PhotosRepository,
    media: MediaRepository,
    modifier: Modifier = Modifier,
    onNotice: (String) -> Unit = {},
) {
    var sharing by remember { mutableStateOf<List<String>?>(null) }
    BackHandler(selection.active) { selection.clear() }
    if (!selection.active) return
    Surface(modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.secondaryContainer) {
        Row(Modifier.padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = selection::clear) { Icon(Icons.Outlined.Close, contentDescription = "Cancel selection") }
            val n = selection.ids.size
            Text(if (n == 1) "1 selected" else "$n selected", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            IconButton(onClick = { sharing = selection.ids.toList() }, enabled = n in 1..MediaRepository.MAX_BATCH) {
                Icon(Icons.Outlined.Share, contentDescription = "Share selected")
            }
        }
    }
    sharing?.let { ids ->
        ShareFlow(ids, photos, media, onFinished = { sharing = null; selection.clear() }, onNotice = onNotice)
    }
}
