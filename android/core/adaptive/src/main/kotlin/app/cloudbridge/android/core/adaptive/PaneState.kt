// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.adaptive

/**
 * User-driven state of the Photos panes that is NOT the selection (the selected asset lives in the feature
 * ViewModel's SavedStateHandle). Immutable and pure so fold/unfold/resize transitions are unit-tested; the route
 * keeps it in rememberSaveable through [toSaveable]/[fromSaveable], so it also survives process death.
 *
 * Choices are kept even while the current layout cannot show them: details opened on the inner display stay
 * "open" while folded (the cover display uses the viewer's sheet instead) and reappear inline when unfolded.
 */
data class PaneState(
    /** null = the layout's default (open on expanded widths), true/false = the user's explicit choice. */
    val libraryRequested: Boolean? = null,
    /** Details panel requested next to (or under) the photo. */
    val infoOpen: Boolean = false,
    /**
     * Bumped when something outside the viewer (filmstrip, tabletop deck) moves to another photo, so the viewer
     * re-centres on the new selection instead of keeping its own pager position.
     */
    val viewerEpoch: Int = 0,
) {
    fun toggleLibrary(currentlyShown: Boolean): PaneState = copy(libraryRequested = !currentlyShown)

    fun toggleInfo(): PaneState = copy(infoOpen = !infoOpen)

    /** A photo was opened from the grid in an area [widthDp] wide. */
    fun onOpenPhoto(widthDp: Float): PaneState =
        if (libraryRequested == true && PaneSpecs.libraryBlocksViewer(widthDp)) copy(libraryRequested = false) else this

    /** Something other than the viewer's own pager chose a new photo. */
    fun onExternalJump(): PaneState = copy(viewerEpoch = viewerEpoch + 1)

    fun toSaveable(): List<Int> = listOf(
        when (libraryRequested) { null -> -1; false -> 0; true -> 1 },
        if (infoOpen) 1 else 0,
        viewerEpoch,
    )

    companion object {
        fun fromSaveable(saved: List<Int>): PaneState = PaneState(
            libraryRequested = when (saved.getOrNull(0)) { 0 -> false; 1 -> true; else -> null },
            infoOpen = saved.getOrNull(1) == 1,
            viewerEpoch = saved.getOrNull(2) ?: 0,
        )
    }
}

/** What the system Back gesture does in the Photos destination, innermost first. */
enum class BackTarget { CLOSE_INFO, CLOSE_VIEWER, NONE }

object PaneBack {
    /**
     * @param infoInline whether the details panel is currently drawn inline (side, bottom or tabletop deck). A
     * details sheet is a dialog and handles Back itself.
     */
    fun target(spec: PhotosPaneSpec, hasSelection: Boolean, infoInline: Boolean): BackTarget = when {
        !hasSelection -> BackTarget.NONE
        infoInline && spec !is PhotosPaneSpec.Single -> BackTarget.CLOSE_INFO
        spec is PhotosPaneSpec.Single && !spec.showViewer -> BackTarget.NONE
        else -> BackTarget.CLOSE_VIEWER
    }
}
