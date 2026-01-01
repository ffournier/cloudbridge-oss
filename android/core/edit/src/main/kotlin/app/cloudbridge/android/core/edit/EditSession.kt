// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.edit

/**
 * Editor state machine, platform-free so every editor action is unit-tested. Holds the undo history of recipes for a
 * source of [srcWidth] × [srcHeight] and applies the crop rules ([CropMath]) when geometry changes.
 *
 * Continuous controls (sliders, the straighten dial, crop drags) call the `preview = true` form while moving and the
 * committing form (or [commit]) when released; that makes one gesture one undo step.
 */
data class EditSession(
    val srcWidth: Int,
    val srcHeight: Int,
    val history: EditHistory<Recipe> = EditHistory.of(Recipe.IDENTITY),
    /** True once the user dragged the crop; until then the crop follows the straighten angle and aspect preset. */
    val cropTouched: Boolean = false,
) {
    val recipe: Recipe get() = history.current
    val canUndo: Boolean get() = history.canUndo
    val canRedo: Boolean get() = history.canRedo
    val isEdited: Boolean get() = !recipe.isIdentity
    val frame: FrameSize get() = GeometryPlan(recipe.geometry, srcWidth, srcHeight).frame

    private fun set(r: Recipe, preview: Boolean, touched: Boolean = cropTouched): EditSession =
        copy(history = if (preview) history.preview(r) else history.commit(r), cropTouched = touched)

    fun commit(): EditSession = copy(history = history.commit())
    fun undo(): EditSession = copy(history = history.undo())
    fun redo(): EditSession = copy(history = history.redo())

    fun adjust(key: Adjustment, value: Float, preview: Boolean = false): EditSession =
        set(recipe.copy(adjust = recipe.adjust.with(key, value)), preview)

    fun resetAdjustment(key: Adjustment): EditSession = adjust(key, key.range.neutral)

    fun resetAdjustments(): EditSession = set(recipe.copy(adjust = Adjustments.NEUTRAL), preview = false)

    fun filter(id: String?, strength: Float = recipe.filter?.strength ?: 100f, preview: Boolean = false): EditSession {
        val f = id?.takeIf { BuiltInLuts.byId(it) != null }?.let { Filter(it, Ranges.POSITIVE.clamp(strength)) }
        return set(recipe.copy(filter = f), preview)
    }

    fun straighten(degrees: Float, preview: Boolean = false): EditSession {
        val g = recipe.geometry
        val deg = Ranges.STRAIGHTEN.clamp(degrees)
        val crop = autoOrConstrained(g.crop, deg, AspectRatio.fromKey(g.aspect), frame)
        return set(recipe.copy(geometry = g.copy(straighten = deg, crop = crop)), preview)
    }

    fun aspect(preset: AspectRatio): EditSession {
        val g = recipe.geometry
        val crop = CropMath.withAspect(CropRect.FULL, preset.pixelRatio(frame.width, frame.height), g.straighten, frame)
        return set(recipe.copy(geometry = g.copy(aspect = preset.key, crop = crop)), preview = false, touched = false)
    }

    fun dragCrop(handle: CropMath.Handle, dx: Float, dy: Float, preview: Boolean = true): EditSession {
        val g = recipe.geometry
        val ratio = AspectRatio.fromKey(g.aspect).pixelRatio(frame.width, frame.height)
        val crop = CropMath.drag(g.crop, handle, dx, dy, ratio, g.straighten, frame)
        return set(recipe.copy(geometry = g.copy(crop = crop)), preview, touched = true)
    }

    fun rotateClockwise(): EditSession = set(recipe.rotatedClockwise(), preview = false)
    fun flipHorizontal(): EditSession = set(recipe.flippedHorizontally(), preview = false)
    fun flipVertical(): EditSession = set(recipe.flippedVertically(), preview = false)

    /** Back to the uncropped, unrotated picture; tone, colour and filter are kept. */
    fun resetGeometry(): EditSession = set(recipe.copy(geometry = Geometry()), preview = false, touched = false)

    fun resetAll(): EditSession = set(Recipe.IDENTITY, preview = false, touched = false)

    private fun autoOrConstrained(crop: CropRect, deg: Float, aspect: AspectRatio, frame: FrameSize): CropRect =
        if (!cropTouched) CropMath.withAspect(CropRect.FULL, aspect.pixelRatio(frame.width, frame.height), deg, frame)
        else CropMath.constrain(crop, deg, frame)
}
