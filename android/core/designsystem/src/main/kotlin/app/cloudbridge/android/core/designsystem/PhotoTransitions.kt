// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.designsystem

import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.BoundsTransform
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.animation.core.spring
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect

/**
 * Shared-element plumbing for grid <-> viewer (docs/UX_FOLD.md §Transitions). The Photos scaffold provides a
 * [PhotoTransitionScope] only where a shared element makes sense (a single pane switching between grid and viewer,
 * with motion allowed). Feature screens tag their photo with [photoSharedBounds]; without a provider it is a no-op,
 * so the same grid and viewer code works in multi-pane layouts, previews and tests.
 */
@OptIn(ExperimentalSharedTransitionApi::class)
class PhotoTransitionScope(val shared: SharedTransitionScope, val visibility: AnimatedVisibilityScope)

val LocalPhotoTransition = compositionLocalOf<PhotoTransitionScope?> { null }

/** Key of the shared element for an asset. Ids are opaque hub ids; nothing else is put in the key. */
fun photoSharedKey(assetId: String): String = "cb-photo-$assetId"

@OptIn(ExperimentalSharedTransitionApi::class)
private val PhotoBoundsTransform = BoundsTransform { _, _ ->
    spring(
        dampingRatio = MotionTokens.SPATIAL_DAMPING,
        stiffness = MotionTokens.SPATIAL_STIFFNESS,
        visibilityThreshold = Rect.VisibilityThreshold,
    )
}

/**
 * Tags the photo of [assetId] as the shared element between grid cell and viewer. Uses sharedBounds (not
 * sharedElement): the thumbnail is a square crop and the viewer a fitted preview, so both are drawn and
 * cross-faded inside the morphing bounds.
 */
@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
fun Modifier.photoSharedBounds(assetId: String): Modifier {
    val scope = LocalPhotoTransition.current ?: return this
    if (LocalReducedMotion.current) return this
    return with(scope.shared) {
        this@photoSharedBounds.sharedBounds(
            sharedContentState = rememberSharedContentState(photoSharedKey(assetId)),
            animatedVisibilityScope = scope.visibility,
            boundsTransform = PhotoBoundsTransform,
        )
    }
}
