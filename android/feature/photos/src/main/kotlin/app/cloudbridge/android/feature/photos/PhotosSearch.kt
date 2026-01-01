// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.photos

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.paging.compose.collectAsLazyPagingItems
import app.cloudbridge.android.core.data.photos.MediaRepository
import app.cloudbridge.android.core.data.photos.PhotosRepository
import app.cloudbridge.android.core.data.visibility.PurgeEvent
import app.cloudbridge.android.feature.search.SearchScreen
import app.cloudbridge.android.feature.search.SearchViewModel
import kotlinx.coroutines.flow.map

/**
 * Search inside Photos: hosts `:feature:search` with this feature's thumbnails and viewer. Compose it only
 * where Photos content is allowed (inside `PhotosRoute`'s Allowed branch); the search itself also stops and drops its
 * results when visibility becomes blocked, and closes the viewer on a purge of the open item.
 */
@Composable
fun PhotosSearch(
    photosViewModel: PhotosViewModel,
    playback: PlaybackViewModel,
    photos: PhotosRepository,
    media: MediaRepository,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val vm: SearchViewModel = viewModel(
        key = "photos-search",
        factory = viewModelFactory {
            initializer {
                SearchViewModel(
                    search = photos,
                    blocked = photosViewModel.access.map { it !is PhotosAccess.Allowed },
                    purges = photosViewModel.purges,
                )
            }
        },
    )
    val results = vm.results.collectAsLazyPagingItems()
    var openId by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(vm) {
        photosViewModel.purges.collect { e ->
            val id = openId ?: return@collect
            if (e is PurgeEvent.All || (e is PurgeEvent.Ids && id in e.ids)) { playback.stop(); openId = null }
        }
    }
    Box(modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) {
        SearchScreen(
            viewModel = vm,
            results = results,
            thumb = { asset, onClick -> Thumb(asset, photosViewModel.thumbUrl(asset.id), onOpen = { onClick() }) },
            onOpen = { openId = it.id },
            onClose = onClose,
        )
        openId?.let { id ->
            BackHandler { playback.stop(); openId = null }
            Viewer(
                assets = results,
                initialId = id,
                photos = photos,
                media = media,
                playback = playback,
                showBack = true,
                onBack = { playback.stop(); openId = null },
                onPageChanged = { openId = it },
            )
        }
    }
}
