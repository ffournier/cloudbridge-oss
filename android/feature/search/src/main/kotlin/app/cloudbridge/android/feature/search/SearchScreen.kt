// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.search

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.SearchOff
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.InputChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.paging.LoadState
import androidx.paging.compose.LazyPagingItems
import app.cloudbridge.android.core.data.db.AssetEntity
import app.cloudbridge.android.core.data.photos.SearchSuggestions
import app.cloudbridge.android.core.data.photos.SearchTerm
import app.cloudbridge.android.core.designsystem.MessageState
import app.cloudbridge.android.core.designsystem.SectionTitle
import app.cloudbridge.android.core.security.SecureScreen

/**
 * Metadata search: a text field (camera, file, album, place, keyword or year words), filter chips (photos,
 * videos, favourites, with location, a year, an album) and suggestion chips built on the phone. Results appear as a
 * grid; [thumb] draws one cell (the photos feature provides it, with its image loader) and [onOpen] opens the viewer
 * over [results].
 *
 * Library content: FLAG_SECURE, and the host composes this only while photos may be shown.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SearchScreen(
    viewModel: SearchViewModel,
    results: LazyPagingItems<AssetEntity>,
    thumb: @Composable (asset: AssetEntity, onClick: () -> Unit) -> Unit,
    onOpen: (AssetEntity) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    SecureScreen()
    BackHandler(onBack = onClose)
    val filters by viewModel.filters.collectAsStateWithLifecycle()
    val suggestions by viewModel.suggestions.collectAsStateWithLifecycle()
    val active by viewModel.activeQuery.collectAsStateWithLifecycle()
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }

    Column(modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onClose) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "Close search") }
            TextField(
                value = filters.text,
                onValueChange = viewModel::setText,
                placeholder = { Text("Places, cameras, albums, years…") },
                leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null) },
                trailingIcon = {
                    if (!filters.isEmpty) IconButton(onClick = viewModel::clear) { Icon(Icons.Outlined.Close, contentDescription = "Clear search") }
                },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { keyboard?.hide() }),
                shape = MaterialTheme.shapes.extraLarge,
                colors = TextFieldDefaults.colors(focusedIndicatorColor = androidx.compose.ui.graphics.Color.Transparent, unfocusedIndicatorColor = androidx.compose.ui.graphics.Color.Transparent),
                modifier = Modifier.weight(1f).padding(end = 8.dp).focusRequester(focus),
            )
        }
        FilterChips(filters, viewModel)
        if (active == null) {
            Suggestions(suggestions, filters, viewModel)
        } else {
            Results(results, thumb, onOpen, onRetry = viewModel::retry)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FilterChips(filters: SearchFilters, vm: SearchViewModel) {
    FlowRow(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilterChip(selected = filters.mediaType == "image", onClick = { vm.toggleMediaType("image") }, label = { Text("Photos") })
        FilterChip(selected = filters.mediaType == "video", onClick = { vm.toggleMediaType("video") }, label = { Text("Videos") })
        FilterChip(selected = filters.favorites, onClick = vm::toggleFavorites, label = { Text("Favorites") })
        FilterChip(selected = filters.withLocation, onClick = vm::toggleLocation, label = { Text("With location") })
        filters.year?.let { y ->
            InputChip(selected = true, onClick = { vm.toggleYear(y) }, label = { Text(y.toString()) },
                trailingIcon = { Icon(Icons.Outlined.Close, contentDescription = "Remove year $y") })
        }
        filters.albumTitle?.let { t ->
            InputChip(selected = true, onClick = { vm.setAlbum(null, null) }, label = { Text(t) },
                trailingIcon = { Icon(Icons.Outlined.Close, contentDescription = "Remove album $t") })
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Suggestions(s: SearchSuggestions, filters: SearchFilters, vm: SearchViewModel) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).padding(bottom = 32.dp)) {
        TermSection("Media types", s.keywords, vm)
        TermSection("Cameras", s.cameras, vm)
        TermSection("Places", s.places, vm)
        if (s.years.isNotEmpty()) {
            SectionTitle("Years")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                s.years.forEach { y -> FilterChip(selected = filters.year == y, onClick = { vm.toggleYear(y) }, label = { Text(y.toString()) }) }
            }
        }
        if (s.albums.isNotEmpty()) {
            SectionTitle("Albums")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                s.albums.forEach { a -> FilterChip(selected = filters.albumId == a.id, onClick = { vm.setAlbum(a.id, a.title) }, label = { Text(a.title) }) }
            }
        }
        if (s.cameras.isEmpty() && s.places.isEmpty()) {
            Text(
                "Camera and place suggestions appear here once you've viewed some photos' details. You can always type them.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 16.dp),
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TermSection(title: String, terms: List<SearchTerm>, vm: SearchViewModel) {
    if (terms.isEmpty()) return
    SectionTitle(title)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        terms.forEach { t -> SuggestionChip(onClick = { vm.addTerm(t.term) }, label = { Text(t.label) }) }
    }
}

@Composable
private fun Results(
    results: LazyPagingItems<AssetEntity>,
    thumb: @Composable (AssetEntity, () -> Unit) -> Unit,
    onOpen: (AssetEntity) -> Unit,
    onRetry: () -> Unit,
) {
    val refresh = results.loadState.refresh
    val gridState = rememberLazyGridState()
    Column(Modifier.fillMaxSize()) {
        if (refresh is LoadState.Loading) LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 8.dp))
        when {
            refresh is LoadState.Error && results.itemCount == 0 -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                MessageState(
                    icon = Icons.Outlined.CloudOff,
                    title = "Search needs your hub",
                    body = "Search runs on the hub. Check that you are on the LAN or connected through Twingate, and that the hub supports search.",
                ) { TextButton(onClick = onRetry) { Text("Try again") } }
            }
            refresh is LoadState.NotLoading && results.itemCount == 0 -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                MessageState(Icons.Outlined.SearchOff, "No results", "Try fewer words, or another place, camera or year.")
            }
            else -> LazyVerticalGrid(
                columns = GridCells.Adaptive(110.dp),
                state = gridState,
                modifier = Modifier.fillMaxSize().padding(top = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(2.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                items(count = results.itemCount, key = { i -> results.peek(i)?.id ?: "r$i" }) { i ->
                    val asset = results[i]
                    if (asset != null) thumb(asset) { onOpen(asset) } else Box(Modifier.aspectRatio(1f))
                }
            }
        }
    }
}
