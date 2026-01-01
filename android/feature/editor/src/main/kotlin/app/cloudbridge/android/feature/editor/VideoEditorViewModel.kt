// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.editor

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.cloudbridge.android.core.data.photos.MediaLoad
import app.cloudbridge.android.core.edit.EditHistory
import app.cloudbridge.android.core.edit.Recipe
import app.cloudbridge.android.core.edit.RecipeException
import app.cloudbridge.android.core.edit.VideoEdit
import app.cloudbridge.android.core.edit.VideoPlan
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/** Video facts read from the downloaded file. [rotation] is the stored display rotation (clockwise). */
data class VideoInfo(val durationMs: Long, val width: Int, val height: Int, val rotation: Int)

sealed interface VideoSaveState {
    data object Idle : VideoSaveState
    data class Exporting(val percent: Int) : VideoSaveState
    data object Writing : VideoSaveState
    data class Saved(val uri: Uri) : VideoSaveState
    data class Failed(val message: String) : VideoSaveState
}

/**
 * Video editor state: trim, rotate, mute, saved as a new file in Movies/CloudBridge. The downloaded original
 * stays in the purge-covered share cache and is released when the editor closes.
 */
class VideoEditorViewModel(
    private val appContext: Context,
    private val assetId: String,
    private val deps: EditorDependencies,
) : ViewModel() {
    private val _load = MutableStateFlow<LoadState>(LoadState.Loading(null))
    val load: StateFlow<LoadState> = _load.asStateFlow()

    var file: File? = null
        private set

    private val _info = MutableStateFlow<VideoInfo?>(null)
    val info: StateFlow<VideoInfo?> = _info.asStateFlow()

    private val _history = MutableStateFlow(EditHistory.of(Recipe(video = VideoEdit())))
    val history: StateFlow<EditHistory<Recipe>> = _history.asStateFlow()

    private val _save = MutableStateFlow<VideoSaveState>(VideoSaveState.Idle)
    val save: StateFlow<VideoSaveState> = _save.asStateFlow()

    private var exportJob: Job? = null
    private var exportFile: File? = null

    init {
        viewModelScope.launch { loadOriginal() }
    }

    private suspend fun loadOriginal() {
        var ready: File? = null
        deps.original(assetId).catch { e ->
            if (e is CancellationException) throw e
            emit(MediaLoad.Failed("The video could not be downloaded."))
        }.collect { s ->
            when (s) {
                is MediaLoad.Ready -> ready = s.file
                is MediaLoad.Failed -> _load.value = LoadState.Failed(s.message)
                is MediaLoad.MacOffline -> _load.value = LoadState.Failed("The Mac is offline and the hub has no copy of this video.")
                else -> _load.value = LoadState.Loading(s)
            }
        }
        val f = ready ?: run {
            if (_load.value !is LoadState.Failed) _load.value = LoadState.Failed("The video could not be downloaded.")
            return
        }
        val info = try {
            withContext(Dispatchers.IO) { readInfo(f) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
        if (info == null || info.durationMs <= 0) {
            _load.value = LoadState.Failed("This video can't be edited on the phone.")
            return
        }
        file = f
        _info.value = info
        _load.value = LoadState.Ready
    }

    private fun readInfo(f: File): VideoInfo {
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(f.absolutePath)
            fun int(key: Int) = r.extractMetadata(key)?.toIntOrNull() ?: 0
            return VideoInfo(
                durationMs = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L,
                width = int(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH),
                height = int(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT),
                rotation = int(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION),
            )
        } finally {
            r.release()
        }
    }

    val recipe: Recipe get() = _history.value.current

    /** Trim range in ms; [endMs] at the duration means "to the end". */
    fun trim(startMs: Long, endMs: Long, preview: Boolean) {
        val duration = _info.value?.durationMs ?: return
        val min = VideoPlan.MIN_DURATION_MS
        val s = startMs.coerceIn(0, (duration - min).coerceAtLeast(0))
        val e = endMs.coerceIn(s + min, duration)
        val video = (recipe.video ?: VideoEdit()).copy(trimStartMs = s, trimEndMs = if (e >= duration) null else e)
        val next = recipe.copy(video = video)
        _history.update { if (preview) it.preview(next) else it.commit(next) }
    }

    fun commit() = _history.update { it.commit() }

    fun rotateClockwise() = _history.update { it.commit(recipe.copy(geometry = recipe.geometry.copy(rotate90 = (recipe.geometry.rotate90 + 90) % 360))) }

    fun toggleMute() = _history.update {
        val v = recipe.video ?: VideoEdit()
        it.commit(recipe.copy(video = v.copy(mute = !v.mute)))
    }

    fun undo() = _history.update { it.undo() }
    fun redo() = _history.update { it.redo() }
    fun resetAll() = _history.update { it.commit(Recipe(video = VideoEdit())) }

    fun saveCopy() {
        val input = file ?: return
        val duration = _info.value?.durationMs
        if (exportJob?.isActive == true) return
        val plan = try {
            VideoPlan.from(recipe, duration)
        } catch (e: RecipeException) {
            _save.value = VideoSaveState.Failed(e.message ?: "Invalid edit")
            return
        }
        exportJob = viewModelScope.launch {
            if (deps.isBlockedNow()) { _save.value = VideoSaveState.Failed(PhotoEditorViewModel.BLOCKED); return@launch }
            // Unique per export, so a re-save never races the previous export's cleanup.
            val out = File(deps.scratchDir(), "cloudbridge-edit-export-${System.nanoTime()}.mp4")
            exportFile = out
            try {
                _save.value = VideoSaveState.Exporting(0)
                VideoExporter.export(appContext, input, plan, out) { p -> _save.value = VideoSaveState.Exporting(p) }
                if (deps.isBlockedNow()) { _save.value = VideoSaveState.Failed(PhotoEditorViewModel.BLOCKED); return@launch }
                _save.value = VideoSaveState.Writing
                val uri = withContext(Dispatchers.IO) { GallerySaver.saveVideo(appContext, out) }
                _save.value = VideoSaveState.Saved(uri)
            } catch (e: CancellationException) {
                _save.value = VideoSaveState.Idle
                throw e
            } catch (e: IOException) {
                _save.value = VideoSaveState.Failed(e.message ?: "The copy could not be saved.")
            } catch (e: Exception) {
                // Transformer and MediaStore may also throw IllegalState/IllegalArgument/Security exceptions.
                _save.value = VideoSaveState.Failed("The copy could not be saved.")
            } finally {
                withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) { out.delete() }
                exportFile = null
            }
        }
    }

    fun cancelSave() {
        val job = exportJob
        exportJob = null
        viewModelScope.launch {
            job?.cancelAndJoin()
            _save.value = VideoSaveState.Idle
        }
    }

    fun dismissSaveResult() {
        if (_save.value is VideoSaveState.Saved || _save.value is VideoSaveState.Failed) _save.value = VideoSaveState.Idle
    }

    override fun onCleared() {
        exportJob?.cancel()
        exportFile?.delete()
        deps.releaseOriginal()
        file = null
    }
}
