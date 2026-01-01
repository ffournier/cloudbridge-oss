// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.editor

import android.net.Uri
import android.view.TextureView
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Redo
import androidx.compose.material.icons.automirrored.outlined.Undo
import androidx.compose.material.icons.automirrored.outlined.VolumeOff
import androidx.compose.material.icons.automirrored.outlined.VolumeUp
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Rotate90DegreesCw
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RangeSlider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import app.cloudbridge.android.core.data.photos.MediaLoad
import app.cloudbridge.android.core.designsystem.SecureDialogProperties
import app.cloudbridge.android.core.edit.VideoPlan
import kotlinx.coroutines.delay
import java.util.Locale

@Composable
internal fun VideoEditorScreen(assetId: String, deps: EditorDependencies, onClose: () -> Unit) {
    val appContext = LocalContext.current.applicationContext
    val vm: VideoEditorViewModel = viewModel(
        key = "video-editor:$assetId",
        factory = viewModelFactory { initializer { VideoEditorViewModel(appContext, assetId, deps) } },
    )
    val load by vm.load.collectAsStateWithLifecycle()
    val info by vm.info.collectAsStateWithLifecycle()
    val save by vm.save.collectAsStateWithLifecycle()
    var confirmDiscard by remember { mutableStateOf(false) }
    val history by vm.history.collectAsStateWithLifecycle()
    val requestClose = { if (history.canUndo && save !is VideoSaveState.Saved) confirmDiscard = true else onClose() }
    androidx.activity.compose.BackHandler(onBack = requestClose)

    Box(Modifier.fillMaxSize().background(Color.Black).safeDrawingPadding()) {
        val l = load
        val file = vm.file
        val i = info
        when {
            l is LoadState.Failed -> Column(Modifier.fillMaxSize().padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                Text(l.message, color = Color.White)
                Spacer(Modifier.height(16.dp))
                Button(onClick = onClose) { Text("Close") }
            }
            l is LoadState.Ready && file != null && i != null -> VideoEditorContent(vm, file, i, requestClose)
            else -> Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                CircularProgressIndicator(color = Color.White)
                Spacer(Modifier.height(16.dp))
                val m = (l as? LoadState.Loading)?.load
                val total = (m as? MediaLoad.Downloading)?.total
                Text(
                    when (m) {
                        is MediaLoad.WaitingForMac -> "The hub is fetching the video from the Mac…"
                        is MediaLoad.Downloading -> if (total != null) "Downloading ${m.bytes * 100 / total.coerceAtLeast(1)}%…" else "Downloading…"
                        else -> "Opening the video editor…"
                    },
                    color = Color.White,
                )
                TextButton(onClick = onClose) { Text("Cancel", color = Color.White) }
            }
        }
    }

    VideoSaveDialogs(save, vm)
    if (confirmDiscard) {
        AlertDialog(
            properties = SecureDialogProperties,
            onDismissRequest = { confirmDiscard = false },
            title = { Text("Discard edits?") },
            text = { Text("Your edits have not been saved as a copy. The original video is never changed.") },
            confirmButton = { TextButton(onClick = { confirmDiscard = false; onClose() }) { Text("Discard") } },
            dismissButton = { TextButton(onClick = { confirmDiscard = false }) { Text("Keep editing") } },
        )
    }
}

@OptIn(UnstableApi::class, ExperimentalMaterial3Api::class)
@Composable
private fun VideoEditorContent(vm: VideoEditorViewModel, file: java.io.File, info: VideoInfo, onClose: () -> Unit) {
    val context = LocalContext.current
    val history by vm.history.collectAsStateWithLifecycle()
    val recipe = history.current
    val video = recipe.video
    val startMs = video?.trimStartMs ?: 0L
    val endMs = video?.trimEndMs ?: info.durationMs
    val muted = video?.mute == true
    val rotation = recipe.geometry.rotate90

    val player = remember(file) {
        ExoPlayer.Builder(context).build().apply {
            setMediaItem(MediaItem.fromUri(Uri.fromFile(file)))
            repeatMode = Player.REPEAT_MODE_OFF
            prepare()
        }
    }
    DisposableEffect(player) { onDispose { player.release() } }
    // No playback in the background (Home, lock screen).
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { player.pause() }
    var playing by remember { mutableStateOf(false) }
    var position by remember { mutableLongStateOf(0L) }
    LaunchedEffect(muted) { player.volume = if (muted) 0f else 1f }
    val rangeStart by rememberUpdatedState(startMs)
    val rangeEnd by rememberUpdatedState(endMs)
    LaunchedEffect(player) {
        // Keep playback inside the trimmed range (read through updated state: the range changes while this runs).
        while (true) {
            val now = player.currentPosition
            if (player.isPlaying && now >= rangeEnd) player.seekTo(rangeStart)
            // Write state only when it changes (whole tenths for the clock) to avoid recomposing 20× a second.
            if (now / 100 != position / 100) position = now
            if (playing != player.isPlaying) playing = player.isPlaying
            delay(50)
        }
    }

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onClose) { Icon(Icons.Outlined.Close, contentDescription = "Close editor", tint = Color.White) }
            Spacer(Modifier.weight(1f))
            IconButton(onClick = vm::undo, enabled = history.canUndo) {
                Icon(Icons.AutoMirrored.Outlined.Undo, contentDescription = "Undo", tint = if (history.canUndo) Color.White else Color.Gray)
            }
            IconButton(onClick = vm::redo, enabled = history.canRedo) {
                Icon(Icons.AutoMirrored.Outlined.Redo, contentDescription = "Redo", tint = if (history.canRedo) Color.White else Color.Gray)
            }
            Button(onClick = { player.pause(); vm.saveCopy() }, enabled = !recipe.isIdentity, modifier = Modifier.padding(start = 4.dp, end = 8.dp)) {
                Text("Save copy")
            }
        }

        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth().padding(12.dp), contentAlignment = Alignment.Center) {
            // Displayed size of the stored frame (its own rotation applied), then the edit's rotation on top.
            val storedSwap = info.rotation % 180 != 0
            val vw = (if (storedSwap) info.height else info.width).coerceAtLeast(1).toFloat()
            val vh = (if (storedSwap) info.width else info.height).coerceAtLeast(1).toFloat()
            val editSwap = rotation % 180 != 0
            val maxW = constraints.maxWidth.toFloat()
            val maxH = constraints.maxHeight.toFloat()
            // Fit the rotated picture: the view keeps the unrotated aspect and is scaled so its rotated bounds fit.
            val fitW = if (editSwap) maxH else maxW
            val fitH = if (editSwap) maxW else maxH
            val scale = minOf(fitW / vw, fitH / vh)
            val density = LocalDensity.current
            Box(
                // requiredSize: before rotation the box may be wider than the area it fits after rotation.
                with(density) { Modifier.requiredSize((vw * scale).toDp(), (vh * scale).toDp()) }
                    .graphicsLayer { rotationZ = rotation.toFloat() }
                    .semantics { contentDescription = "Video preview" },
            ) {
                AndroidView(
                    factory = { ctx -> TextureView(ctx).also { player.setVideoTextureView(it) } },
                    onRelease = { player.clearVideoTextureView(it) },
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }

        Surface(color = MaterialTheme.colorScheme.surfaceContainer, modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    FilledTonalIconButton(onClick = {
                        if (player.isPlaying) player.pause() else {
                            if (player.currentPosition !in startMs until endMs) player.seekTo(startMs)
                            player.play()
                        }
                    }) {
                        Icon(if (playing) Icons.Filled.Pause else Icons.Filled.PlayArrow, contentDescription = if (playing) "Pause" else "Play")
                    }
                    Spacer(Modifier.width(12.dp))
                    Text("${time(startMs)} – ${time(endMs)}  ·  ${time(endMs - startMs)} kept", style = MaterialTheme.typography.bodyMedium)
                    Spacer(Modifier.weight(1f))
                    Text(time(position), style = MaterialTheme.typography.bodySmall)
                }
                RangeSlider(
                    value = startMs.toFloat()..endMs.toFloat(),
                    onValueChange = { r ->
                        val movedStart = r.start.toLong() != startMs
                        vm.trim(r.start.toLong(), r.endInclusive.toLong(), preview = true)
                        player.pause()
                        player.seekTo(if (movedStart) r.start.toLong() else (r.endInclusive.toLong() - 1).coerceAtLeast(0))
                    },
                    onValueChangeFinished = { vm.commit(); player.seekTo(vm.recipe.video?.trimStartMs ?: 0L) },
                    valueRange = 0f..info.durationMs.toFloat(),
                    modifier = Modifier.semantics { contentDescription = "Trim range" },
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = vm::rotateClockwise) {
                        Icon(Icons.Outlined.Rotate90DegreesCw, contentDescription = null); Spacer(Modifier.width(6.dp)); Text("Rotate")
                    }
                    OutlinedButton(onClick = vm::toggleMute) {
                        Icon(if (muted) Icons.AutoMirrored.Outlined.VolumeOff else Icons.AutoMirrored.Outlined.VolumeUp, contentDescription = null)
                        Spacer(Modifier.width(6.dp))
                        Text(if (muted) "Muted" else "Sound on")
                    }
                    TextButton(onClick = vm::resetAll, enabled = !recipe.isIdentity) { Text("Reset") }
                }
                if (info.durationMs < VideoPlan.MIN_DURATION_MS * 2) {
                    Text("This video is too short to trim.", style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

@Composable
private fun VideoSaveDialogs(save: VideoSaveState, vm: VideoEditorViewModel) {
    when (save) {
        VideoSaveState.Idle -> Unit
        is VideoSaveState.Exporting, VideoSaveState.Writing -> AlertDialog(
            properties = SecureDialogProperties,
            onDismissRequest = {},
            title = { Text("Saving a copy") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (save is VideoSaveState.Exporting) {
                        Text("Processing the video on this phone… ${save.percent}%")
                        LinearProgressIndicator(progress = { save.percent / 100f }, modifier = Modifier.fillMaxWidth())
                    } else {
                        Text("Writing to Movies/CloudBridge…")
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                }
            },
            confirmButton = { TextButton(onClick = vm::cancelSave) { Text("Cancel") } },
        )
        is VideoSaveState.Saved -> AlertDialog(
            properties = SecureDialogProperties,
            onDismissRequest = vm::dismissSaveResult,
            title = { Text("Copy saved") },
            text = { Text("Saved to Movies/CloudBridge on this phone. The video in your Apple library was not changed.") },
            confirmButton = { TextButton(onClick = vm::dismissSaveResult) { Text("OK") } },
        )
        is VideoSaveState.Failed -> AlertDialog(
            properties = SecureDialogProperties,
            onDismissRequest = vm::dismissSaveResult,
            title = { Text("Copy not saved") },
            text = { Text(save.message) },
            confirmButton = { TextButton(onClick = vm::dismissSaveResult) { Text("OK") } },
        )
    }
}

private fun time(ms: Long): String {
    val total = (ms / 1000).coerceAtLeast(0)
    val tenths = (ms % 1000) / 100
    return String.format(Locale.ROOT, "%d:%02d.%d", total / 60, total % 60, tenths)
}
