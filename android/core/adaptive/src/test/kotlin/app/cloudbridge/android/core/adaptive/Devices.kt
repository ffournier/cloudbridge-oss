// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.adaptive

/**
 * Synthetic window profiles for layout tests. Sizes are representative dp values for each class of window (book-style
 * foldable cover and inner displays, split-screen, pop-up, desktop/DeX); they are NOT measurements of a specific
 * device. On-device validation is listed in docs/UX_FOLD.md §Validation.
 */
object Devices {
    private fun verticalFold(w: Float, h: Float, halfOpened: Boolean, gap: Float = 0f) = Hinge(
        bounds = RectDp(w / 2 - gap / 2, 0f, w / 2 + gap / 2, h),
        orientation = HingeOrientation.VERTICAL,
        halfOpened = halfOpened,
        separating = halfOpened,
        occluding = gap > 0f,
    )

    private fun horizontalFold(w: Float, h: Float, halfOpened: Boolean) = Hinge(
        bounds = RectDp(0f, h / 2, w, h / 2),
        orientation = HingeOrientation.HORIZONTAL,
        halfOpened = halfOpened,
        separating = halfOpened,
        occluding = false,
    )

    val cover = WindowModel(384f, 832f)
    val innerFlat = WindowModel(712f, 800f, verticalFold(712f, 800f, halfOpened = false))
    val innerLandscapeFlat = WindowModel(890f, 640f, horizontalFold(890f, 640f, halfOpened = false))
    val tabletop = WindowModel(890f, 640f, horizontalFold(890f, 640f, halfOpened = true))
    val book = WindowModel(712f, 800f, verticalFold(712f, 800f, halfOpened = true))
    val splitScreenHalf = WindowModel(356f, 800f)
    val popUp = WindowModel(320f, 480f)
    val dex = WindowModel(1600f, 900f)
    val tablet = WindowModel(1280f, 800f)

    val all = listOf(cover, innerFlat, innerLandscapeFlat, tabletop, book, splitScreenHalf, popUp, dex, tablet)

    fun input(m: WindowModel, library: Boolean? = null, selected: Boolean = false) = PhotosPaneInput(
        widthDp = m.widthDp,
        heightDp = m.heightDp,
        posture = m.posture,
        localHinge = m.hinge?.localTo(0f, 0f, m.widthDp, m.heightDp),
        libraryRequested = library,
        hasSelection = selected,
    )
}
