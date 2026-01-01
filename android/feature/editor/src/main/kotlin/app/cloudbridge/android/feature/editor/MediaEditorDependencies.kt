// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.editor

import app.cloudbridge.android.core.data.photos.MediaLoad
import app.cloudbridge.android.core.data.photos.MediaRepository
import app.cloudbridge.android.core.data.visibility.PurgeEvent
import kotlinx.coroutines.flow.Flow
import java.io.File

/**
 * [EditorDependencies] over the app's existing [MediaRepository] and §5b signals. The editor therefore uses exactly
 * the download paths, caches and purge coverage the viewer uses: previews in `previews/`, originals and the video
 * export scratch file in `shared/` (both wiped at startup and on purge).
 */
class MediaEditorDependencies(
    private val media: MediaRepository,
    override val contentBlocked: Flow<Boolean>,
    private val blockedNow: () -> Boolean,
    override val purges: Flow<PurgeEvent>,
) : EditorDependencies {
    override fun preview(assetId: String): Flow<MediaLoad> = media.preview(assetId)

    // The staged name carries no library filename; decoders identify the format from the bytes.
    override fun original(assetId: String): Flow<MediaLoad> = media.original(assetId, STAGED_NAME)

    override fun releaseOriginal() = media.clearShared()

    override fun scratchDir(): File = media.shareDir

    override fun isBlockedNow(): Boolean = blockedNow()

    private companion object {
        const val STAGED_NAME = "cloudbridge-edit-source"
    }
}
