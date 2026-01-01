// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.editor

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import app.cloudbridge.android.core.data.photos.MediaLoad
import app.cloudbridge.android.core.data.visibility.PurgeEvent
import app.cloudbridge.android.core.security.SecureScreen
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filter
import java.io.File

/** What to edit. Only the opaque hub asset id is kept (in memory and in the saved instance state). */
data class EditRequest(val assetId: String, val isVideo: Boolean)

/**
 * What the editor needs from the app (wired in `:app` from `AppContainer`). The editor downloads nothing itself and
 * uploads nothing anywhere: it reads the preview and original through the app's existing [MediaLoad] flows, whose
 * files live in purge-covered cache directories (docs/api-reference.md §5b), and it writes only the copy the user saves to the
 * phone's own gallery.
 */
interface EditorDependencies {
    /** The ≈1600 px preview (cached, revalidated, visibility-gated) — `MediaRepository.preview`. */
    fun preview(assetId: String): Flow<MediaLoad>

    /** The original bytes, staged in the share cache — `MediaRepository.original`. */
    fun original(assetId: String): Flow<MediaLoad>

    /** Deletes staged originals and editor scratch files — `MediaRepository.clearShared`. */
    fun releaseOriginal()

    /**
     * Scratch directory for a video export before it is copied to the gallery. Must be wiped by the startup wipe and by
     * purges (the app passes `MediaRepository.shareDir`).
     */
    fun scratchDir(): File

    /** §5b: true while content may not be shown. The editor closes and drops its pixels. */
    val contentBlocked: Flow<Boolean>

    /** §5b: synchronous check right before a copy is written. */
    fun isBlockedNow(): Boolean

    /** §5b purges: the editor closes if its asset is purged. */
    val purges: Flow<PurgeEvent>
}

/**
 * Editor navigation state, scoped to the activity's ViewModelStore so it survives configuration changes (fold/unfold)
 * and the app-lock screen. The editor's own ViewModels live in [sessionStore], cleared when the editor closes, so no
 * decoded pixels outlive the editor.
 */
class EditorNavigator(private val savedState: SavedStateHandle) : ViewModel() {
    var request: EditRequest? by mutableStateOf(restore())
        private set

    internal val sessionStore = ViewModelStore()

    fun open(request: EditRequest) {
        if (this.request == request) return
        sessionStore.clear()
        this.request = request
        savedState[KEY_ID] = request.assetId
        savedState[KEY_VIDEO] = request.isVideo
    }

    fun close() {
        request = null
        savedState.remove<String>(KEY_ID)
        savedState.remove<Boolean>(KEY_VIDEO)
        sessionStore.clear()
    }

    private fun restore(): EditRequest? {
        val id = savedState.get<String>(KEY_ID) ?: return null
        return EditRequest(id, savedState.get<Boolean>(KEY_VIDEO) ?: false)
    }

    override fun onCleared() = sessionStore.clear()

    private companion object {
        const val KEY_ID = "editor.assetId"
        const val KEY_VIDEO = "editor.isVideo"
    }
}

/** Provided by [EditorHost]; null where no editor is available (e.g. in previews or tests). */
val LocalEditorNavigator = staticCompositionLocalOf<EditorNavigator?> { null }

/**
 * Mount point of the editor (the app's navigation registration). Wraps the app content, provides
 * [LocalEditorNavigator], and draws the editor full screen above [content] while a request is open.
 *
 * The viewer's "Edit" action is then one line:
 * `LocalEditorNavigator.current?.open(EditRequest(asset.id, asset.isVideo))`.
 */
@Composable
fun EditorHost(dependencies: EditorDependencies, content: @Composable () -> Unit) {
    val navigator: EditorNavigator = viewModel(
        key = "cloudbridge.editor.navigator",
        factory = viewModelFactory { initializer { EditorNavigator(createSavedStateHandle()) } },
    )
    CompositionLocalProvider(LocalEditorNavigator provides navigator) {
        Box(Modifier.fillMaxSize()) {
            val request = navigator.request
            // The app stays composed underneath, so returning from the editor lands exactly where the user was; while
            // the editor is open it is hidden from accessibility services.
            Box(Modifier.fillMaxSize().then(if (request != null) Modifier.clearAndSetSemantics {} else Modifier)) { content() }
            if (request != null) {
                EditorRoute(request, dependencies, navigator, onClose = navigator::close)
            }
        }
    }
}

/**
 * The editor for one asset, full screen. Usable on its own (e.g. from a dedicated navigation destination) when the
 * caller owns a [navigator].
 */
@Composable
fun EditorRoute(request: EditRequest, dependencies: EditorDependencies, navigator: EditorNavigator, onClose: () -> Unit) {
    // Edited pixels are as private as the photo: no screenshots, blank in Recents.
    SecureScreen()
    val close by rememberUpdatedState(onClose)
    BackHandler { close() }
    // §5b: blocked visibility or a purge of this asset ends the session immediately.
    LaunchedEffect(request) {
        dependencies.contentBlocked.filter { it }.collect { close() }
    }
    LaunchedEffect(request) {
        dependencies.purges.collect { e ->
            if (e is PurgeEvent.All || (e is PurgeEvent.Ids && request.assetId in e.ids)) close()
        }
    }
    val owner = remember(navigator) {
        object : ViewModelStoreOwner {
            override val viewModelStore: ViewModelStore get() = navigator.sessionStore
        }
    }
    CompositionLocalProvider(LocalViewModelStoreOwner provides owner) {
        // The pointer handler makes the editor the hit target, so no touch reaches the app underneath.
        Box(Modifier.fillMaxSize().background(Color.Black).pointerInput(Unit) { detectTapGestures { } }) {
            if (request.isVideo) VideoEditorScreen(request.assetId, dependencies, onClose = close)
            else PhotoEditorScreen(request.assetId, dependencies, onClose = close)
        }
    }
}
