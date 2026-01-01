// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.editor

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.cloudbridge.android.core.data.photos.MediaLoad
import app.cloudbridge.android.core.edit.BuiltInLuts
import app.cloudbridge.android.core.edit.CpuRenderer
import app.cloudbridge.android.core.edit.EditSession
import app.cloudbridge.android.core.edit.GeometryPlan
import app.cloudbridge.android.core.edit.Histogram
import app.cloudbridge.android.core.edit.Recipe
import app.cloudbridge.android.core.edit.RenderCancelledException
import app.cloudbridge.android.core.edit.RgbImage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/** Which renderer draws the live preview. */
enum class PreviewEngine { GPU, CPU }

sealed interface LoadState {
    data class Loading(val load: MediaLoad?) : LoadState
    data object Ready : LoadState
    data class Failed(val message: String) : LoadState
}

/** Progress of "Save as copy". */
sealed interface SaveState {
    data object Idle : SaveState
    data class FetchingOriginal(val load: MediaLoad) : SaveState
    /** The original is framed differently from the preview the user edited (Apple Photos edit): ask. */
    data object ConfirmFraming : SaveState
    data class Rendering(val percent: Int) : SaveState
    data object Writing : SaveState
    data class Saved(val uri: Uri, val width: Int, val height: Int, val fromPreview: Boolean) : SaveState
    data class Failed(val message: String, val canUsePreview: Boolean) : SaveState
}

/**
 * Photo editor state. Pixels exist only in memory while the editor is open: the decoded preview and its
 * proxies, cleared in [onCleared]. The only file written is the saved copy in the phone's gallery.
 */
class PhotoEditorViewModel(
    private val appContext: Context,
    private val assetId: String,
    private val deps: EditorDependencies,
) : ViewModel() {
    private val _load = MutableStateFlow<LoadState>(LoadState.Loading(null))
    val load: StateFlow<LoadState> = _load.asStateFlow()

    private val _session = MutableStateFlow<EditSession?>(null)
    val session: StateFlow<EditSession?> = _session.asStateFlow()

    private val _histogram = MutableStateFlow<Histogram?>(null)
    val histogram: StateFlow<Histogram?> = _histogram.asStateFlow()

    /** CPU-rendered preview (when the GPU path is unavailable). */
    private val _cpuPreview = MutableStateFlow<Bitmap?>(null)
    val cpuPreview: StateFlow<Bitmap?> = _cpuPreview.asStateFlow()

    private val _view = MutableStateFlow(ViewMode())

    private val _engine = MutableStateFlow(PreviewEngine.CPU)
    val engine: StateFlow<PreviewEngine> = _engine.asStateFlow()

    private val _parity = MutableStateFlow<GpuParity.Result?>(null)
    internal val parity: StateFlow<GpuParity.Result?> = _parity.asStateFlow()

    private val _save = MutableStateFlow<SaveState>(SaveState.Idle)
    val save: StateFlow<SaveState> = _save.asStateFlow()

    /** Filter thumbnails (id → small render of the current edit with that look), built once per source. */
    private val _filterThumbs = MutableStateFlow<Map<String, Bitmap>>(emptyMap())
    val filterThumbs: StateFlow<Map<String, Bitmap>> = _filterThumbs.asStateFlow()

    /** Decoded preview the user edits (≤ [PREVIEW_EDGE] px); the GPU samples it directly. */
    var source: Bitmap? = null
        private set
    private var sourceRgb: RgbImage? = null
    private var proxy: RgbImage? = null
    private var tiny: RgbImage? = null
    private var saveJob: Job? = null
    /** Recipe waiting for the framing confirmation. */
    private var pendingSave: Recipe? = null

    init {
        viewModelScope.launch { loadSource() }
    }

    private suspend fun loadSource() {
        var file: File? = null
        deps.preview(assetId).catch { e ->
            if (e is CancellationException) throw e
            emit(MediaLoad.Failed("The preview could not be loaded."))
        }.collect { state ->
            when (state) {
                is MediaLoad.Ready -> file = state.file
                is MediaLoad.Failed -> _load.value = LoadState.Failed(state.message)
                is MediaLoad.MacOffline -> _load.value = LoadState.Failed("The Mac is offline and the hub has no preview of this photo yet.")
                else -> _load.value = LoadState.Loading(state)
            }
        }
        val f = file ?: run {
            if (_load.value !is LoadState.Failed) _load.value = LoadState.Failed("The preview could not be loaded.")
            return
        }
        try {
            withContext(Dispatchers.Default) {
                val bmp = Images.decodeFit(f, PREVIEW_EDGE)
                val rgb = Images.toRgb(bmp)
                source = bmp
                sourceRgb = rgb
                proxy = CpuRenderer.renderFit(rgb, Recipe.IDENTITY, PROXY_EDGE)
                tiny = CpuRenderer.renderFit(rgb, Recipe.IDENTITY, TINY_EDGE)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            _load.value = LoadState.Failed("This photo can't be opened in the editor.")
            return
        }
        val s = source ?: return
        _session.value = EditSession(s.width, s.height)
        _load.value = LoadState.Ready
        viewModelScope.launch(Dispatchers.Default) {
            val result = GpuParity.result()
            _parity.value = result
            _engine.value = if (result.passed && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) PreviewEngine.GPU else PreviewEngine.CPU
        }
        viewModelScope.launch { renderLoop() }
        viewModelScope.launch(Dispatchers.Default) { buildFilterThumbs() }
    }

    /** Re-renders the histogram (always) and the CPU preview (when the GPU is not used) for the latest recipe. */
    private suspend fun renderLoop() {
        kotlinx.coroutines.flow.combine(_session.map { it?.recipe }.distinctUntilChanged(), _engine, _view) { r, e, v -> Triple(r, e, v) }
            .collectLatest { (current, engine, view) ->
                if (current == null) return@collectLatest
                val recipe = view.display(current)
                withContext(Dispatchers.Default) {
                    val p = proxy ?: return@withContext
                    val small = tiny ?: return@withContext
                    try {
                        if (engine == PreviewEngine.CPU) {
                            val img = renderCancellable(p, recipe, PROXY_EDGE)
                            ensureActive()
                            // The previous bitmap may still be on screen: never recycle it here, let it be collected.
                            _cpuPreview.value = Images.toBitmap(img)
                            _histogram.value = Histogram.of(img, step = 2)
                        } else {
                            _histogram.value = Histogram.of(renderCancellable(small, recipe, TINY_EDGE))
                        }
                    } catch (_: RenderCancelledException) {
                    }
                }
            }
    }

    private suspend fun renderCancellable(src: RgbImage, recipe: Recipe, edge: Int): RgbImage {
        val ctx = kotlinx.coroutines.currentCoroutineContext()
        val (w, h) = GeometryPlan(recipe.geometry, src.width, src.height).scaledSize(edge)
        return CpuRenderer.render(src, recipe, w, h, parallel = true, cancelled = { !ctxActive(ctx) })
    }

    private fun ctxActive(ctx: kotlin.coroutines.CoroutineContext): Boolean = ctx[Job]?.isActive != false

    private fun buildFilterThumbs() {
        val small = tiny ?: return
        val thumbs = LinkedHashMap<String, Bitmap>()
        BuiltInLuts.all.forEach { look ->
            val img = CpuRenderer.renderFit(small, Recipe(filter = app.cloudbridge.android.core.edit.Filter(look.id)), THUMB_EDGE)
            thumbs[look.id] = Images.toBitmap(img)
        }
        thumbs["none"] = Images.toBitmap(CpuRenderer.renderFit(small, Recipe.IDENTITY, THUMB_EDGE))
        _filterThumbs.value = thumbs
    }

    // --- editing --------------------------------------------------------------------------------------------------

    fun edit(change: (EditSession) -> EditSession) {
        _session.update { it?.let(change) }
    }

    /** What the preview shows: the crop tool shows the whole straightened frame; "compare" shows the unedited photo. */
    fun setView(cropTool: Boolean, comparing: Boolean) {
        _view.value = ViewMode(cropTool, comparing)
    }

    data class ViewMode(val cropTool: Boolean = false, val comparing: Boolean = false) {
        fun display(recipe: Recipe): Recipe = when {
            comparing -> Recipe.IDENTITY
            cropTool -> recipe.copy(geometry = recipe.geometry.copy(crop = app.cloudbridge.android.core.edit.CropRect.FULL))
            else -> recipe
        }
    }

    // --- save as copy --------------------------------------------------------------------------------------------

    /** Renders the edit from the full-resolution original and writes a new JPEG to Pictures/CloudBridge. */
    fun saveCopy() {
        val recipe = _session.value?.recipe ?: return
        if (saveJob?.isActive == true) return
        saveJob = viewModelScope.launch { saveFromOriginal(recipe, framingConfirmed = false) }
    }

    /** After [SaveState.ConfirmFraming]: render from the original anyway (unedited by Apple Photos). */
    fun confirmOriginal() {
        val recipe = pendingSave ?: return
        pendingSave = null
        saveJob = viewModelScope.launch { saveFromOriginal(recipe, framingConfirmed = true) }
    }

    /** Saves from the preview the user sees (lower resolution, always the framing they edited). */
    fun saveFromPreview() {
        val recipe = pendingSave ?: _session.value?.recipe ?: return
        pendingSave = null
        if (saveJob?.isActive == true) return
        saveJob = viewModelScope.launch {
            val src = sourceRgb ?: return@launch
            renderAndWrite(src, recipe, fromPreview = true)
        }
    }

    fun cancelSave() {
        val job = saveJob
        saveJob = null
        pendingSave = null
        viewModelScope.launch {
            job?.cancelAndJoin()
            _save.value = SaveState.Idle
            deps.releaseOriginal()
        }
    }

    fun dismissSaveResult() {
        if (_save.value is SaveState.Saved || _save.value is SaveState.Failed) _save.value = SaveState.Idle
    }

    private suspend fun saveFromOriginal(recipe: Recipe, framingConfirmed: Boolean) {
        if (deps.isBlockedNow()) { _save.value = SaveState.Failed(BLOCKED, canUsePreview = false); return }
        var file: File? = null
        var failure: String? = null
        deps.original(assetId).catch { e ->
            if (e is CancellationException) throw e
            emit(MediaLoad.Failed("The original could not be downloaded."))
        }.collect { state ->
            when (state) {
                is MediaLoad.Ready -> file = state.file
                is MediaLoad.Failed -> failure = state.message
                is MediaLoad.MacOffline -> failure = "The Mac is offline and the hub has no copy of the original."
                else -> _save.value = SaveState.FetchingOriginal(state)
            }
        }
        val original = file
        if (original == null) {
            _save.value = SaveState.Failed(failure ?: "The original could not be downloaded.", canUsePreview = true)
            return
        }
        try {
            val src = withContext(Dispatchers.IO) {
                val (ow, oh) = Images.size(original)
                val preview = source
                if (!framingConfirmed && preview != null && !ExportPlanning.sameFraming(preview.width, preview.height, ow, oh)) {
                    null
                } else {
                    val rt = Runtime.getRuntime()
                    val budget = ExportPlanning.sourceBudget(rt.maxMemory(), rt.totalMemory() - rt.freeMemory())
                    val target = ExportPlanning.decodeTarget(ow, oh, budget)
                    val bmp = Images.decode(original) { _, _ -> target }
                    Images.toRgb(bmp).also { bmp.recycle() }
                }
            }
            deps.releaseOriginal() // the decoded pixels are in memory; the staged file is no longer needed
            if (src == null) {
                pendingSave = recipe
                _save.value = SaveState.ConfirmFraming
                return
            }
            renderAndWrite(src, recipe, fromPreview = false)
        } catch (e: CancellationException) {
            deps.releaseOriginal()
            throw e
        } catch (e: OutOfMemoryError) {
            deps.releaseOriginal()
            _save.value = SaveState.Failed("Not enough memory to render the original.", canUsePreview = true)
        } catch (e: IOException) {
            deps.releaseOriginal()
            _save.value = SaveState.Failed("This original can't be decoded on the phone (for example RAW).", canUsePreview = true)
        } catch (e: RuntimeException) {
            deps.releaseOriginal()
            _save.value = SaveState.Failed("This original can't be decoded on the phone (for example RAW).", canUsePreview = true)
        }
    }

    private suspend fun renderAndWrite(src: RgbImage, recipe: Recipe, fromPreview: Boolean) {
        try {
            _save.value = SaveState.Rendering(0)
            val ctx = kotlinx.coroutines.currentCoroutineContext()
            val plan = GeometryPlan(recipe.geometry, src.width, src.height)
            val bitmap = withContext(Dispatchers.Default) {
                Images.renderToBitmap(src, recipe, plan.outWidth, plan.outHeight, cancelled = { !ctxActive(ctx) }) { pct ->
                    // Workers still finishing after a cancel must not resurrect the progress dialog.
                    if (ctxActive(ctx)) _save.value = SaveState.Rendering(pct)
                }
            }
            try {
                // §5b: re-check right before anything leaves the app's private storage.
                if (deps.isBlockedNow()) {
                    _save.value = SaveState.Failed(BLOCKED, canUsePreview = false)
                    return
                }
                _save.value = SaveState.Writing
                val uri = withContext(Dispatchers.IO) { GallerySaver.saveJpeg(appContext, bitmap) }
                _save.value = SaveState.Saved(uri, plan.outWidth, plan.outHeight, fromPreview)
            } finally {
                bitmap.recycle()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: RenderCancelledException) {
            _save.value = SaveState.Idle
        } catch (e: OutOfMemoryError) {
            _save.value = SaveState.Failed("Not enough memory to render this photo.", canUsePreview = !fromPreview)
        } catch (e: IOException) {
            _save.value = SaveState.Failed(e.message ?: "The copy could not be saved.", canUsePreview = false)
        } catch (e: Exception) {
            // MediaStore and Bitmap can throw IllegalState/IllegalArgument/Security exceptions: report, never crash.
            _save.value = SaveState.Failed("The copy could not be saved.", canUsePreview = false)
        }
    }

    override fun onCleared() {
        saveJob?.cancel()
        deps.releaseOriginal()
        // Bitmaps may be drawn by a last frame of the closing editor, so they are dropped, not recycled: the GC frees
        // their native memory. Nothing was written to disk.
        _cpuPreview.value = null
        _filterThumbs.value = emptyMap()
        _histogram.value = null
        source = null
        sourceRgb = null
        proxy = null
        tiny = null
    }

    companion object {
        /** Long edge of the decoded preview (the hub preview is ≈1600 px). */
        const val PREVIEW_EDGE = 2048
        /** CPU preview resolution. */
        const val PROXY_EDGE = 1280
        /** Histogram and filter thumbnail source. */
        const val TINY_EDGE = 320
        const val THUMB_EDGE = 112
        const val BLOCKED = "Visibility can't be verified — reconnect your Mac."
    }
}
