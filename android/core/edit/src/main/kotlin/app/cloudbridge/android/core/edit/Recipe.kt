// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.edit

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.math.abs

/**
 * Edit recipe v1 (docs/EDITING.md). A recipe is a complete, ordered description of a non-destructive edit; it never
 * contains pixels, asset ids, filenames or location. Values are stored in the units the editor shows: exposure in EV,
 * everything else on a -100..100 (or 0..100) scale.
 */
@Serializable
data class Recipe(
    val format: String = FORMAT,
    val version: Int = VERSION,
    val geometry: Geometry = Geometry(),
    val adjust: Adjustments = Adjustments(),
    val filter: Filter? = null,
    val video: VideoEdit? = null,
) {
    /** True when rendering this recipe returns the source unchanged (at full resolution). */
    val isIdentity: Boolean get() = geometry.isIdentity && adjust.isIdentity && (filter == null || filter.strength == 0f) &&
        (video == null || video.isIdentity)

    /** Every value forced into its documented range; non-finite values become the neutral value. */
    fun normalized(): Recipe = copy(
        format = FORMAT,
        version = VERSION,
        geometry = geometry.normalized(),
        adjust = adjust.normalized(),
        filter = filter?.normalized(),
        video = video?.normalized(),
    )

    /** Rotates the visible result 90° clockwise, keeping flips and the crop visually in place. */
    fun rotatedClockwise(): Recipe = copy(geometry = geometry.rotatedClockwise())

    /** Mirrors the visible result left-right. */
    fun flippedHorizontally(): Recipe = copy(geometry = geometry.flippedHorizontally())

    /** Mirrors the visible result top-bottom. */
    fun flippedVertically(): Recipe = copy(geometry = geometry.flippedVertically())

    companion object {
        const val FORMAT = "app.cloudbridge.edit"
        const val VERSION = 1
        val IDENTITY = Recipe()
    }
}

/**
 * Pipeline order: rotate by [rotate90] (clockwise quarter turns) → mirror ([flipH], [flipV]) on the rotated frame →
 * straighten (clockwise degrees about the frame centre) → crop. [crop] is normalised to the rotated (oriented) frame.
 */
@Serializable
data class Geometry(
    val rotate90: Int = 0,
    val flipH: Boolean = false,
    val flipV: Boolean = false,
    val straighten: Float = 0f,
    val crop: CropRect = CropRect.FULL,
    /** UI hint only (does not affect rendering): the aspect preset the crop was made with, see [AspectRatio]. */
    val aspect: String = AspectRatio.FREE.key,
) {
    val isIdentity: Boolean get() = rotate90 == 0 && !flipH && !flipV && straighten == 0f && crop.isFull

    fun normalized(): Geometry = copy(
        rotate90 = Math.floorMod(rotate90 / 90 * 90, 360),
        straighten = Ranges.STRAIGHTEN.clamp(straighten),
        crop = crop.normalized(),
        aspect = AspectRatio.fromKey(aspect).key,
    )

    /**
     * Rotating the visible picture clockwise. With exactly one mirror active the pipeline (rotate, then mirror) needs a
     * counter-clockwise step to give a clockwise visual result; the crop rectangle rotates with the picture.
     */
    fun rotatedClockwise(): Geometry {
        val oneMirror = flipH != flipV
        val step = if (oneMirror) -90 else 90
        val c = crop
        // The visible frame turns clockwise: a point (x, y) in the old frame lands at (1 - y, x) in the new one.
        val rotatedCrop = CropRect(x = 1f - (c.y + c.h), y = c.x, w = c.h, h = c.w)
        return copy(
            rotate90 = Math.floorMod(rotate90 + step, 360),
            crop = rotatedCrop.normalized(),
            aspect = AspectRatio.fromKey(aspect).rotated().key,
        )
    }

    fun flippedHorizontally(): Geometry = copy(
        flipH = !flipH,
        straighten = if (straighten == 0f) 0f else -straighten,
        crop = CropRect(1f - (crop.x + crop.w), crop.y, crop.w, crop.h).normalized(),
    )

    fun flippedVertically(): Geometry = copy(
        flipV = !flipV,
        straighten = if (straighten == 0f) 0f else -straighten,
        crop = CropRect(crop.x, 1f - (crop.y + crop.h), crop.w, crop.h).normalized(),
    )
}

/** Normalised crop rectangle in the oriented frame: (x, y) top-left, (w, h) size, all in 0..1. */
@Serializable
data class CropRect(val x: Float = 0f, val y: Float = 0f, val w: Float = 1f, val h: Float = 1f) {
    val isFull: Boolean get() = x <= EPS && y <= EPS && abs(w - 1f) <= EPS && abs(h - 1f) <= EPS
    val right: Float get() = x + w
    val bottom: Float get() = y + h
    val centerX: Float get() = x + w / 2f
    val centerY: Float get() = y + h / 2f

    fun normalized(): CropRect {
        val nw = finiteOr(w, 1f).coerceIn(MIN_SIZE, 1f)
        val nh = finiteOr(h, 1f).coerceIn(MIN_SIZE, 1f)
        val nx = finiteOr(x, 0f).coerceIn(0f, 1f - nw)
        val ny = finiteOr(y, 0f).coerceIn(0f, 1f - nh)
        return CropRect(nx, ny, nw, nh)
    }

    companion object {
        val FULL = CropRect()
        /** Smallest crop side: 1% of the frame. */
        const val MIN_SIZE = 0.01f
        private const val EPS = 1e-6f
    }
}

@Serializable
data class Adjustments(
    val exposure: Float = 0f,
    val contrast: Float = 0f,
    val highlights: Float = 0f,
    val shadows: Float = 0f,
    val whites: Float = 0f,
    val blacks: Float = 0f,
    val temperature: Float = 0f,
    val tint: Float = 0f,
    val vibrance: Float = 0f,
    val saturation: Float = 0f,
    val sharpen: Float = 0f,
    val vignette: Float = 0f,
) {
    val isIdentity: Boolean get() = this == NEUTRAL

    fun get(key: Adjustment): Float = when (key) {
        Adjustment.EXPOSURE -> exposure
        Adjustment.CONTRAST -> contrast
        Adjustment.HIGHLIGHTS -> highlights
        Adjustment.SHADOWS -> shadows
        Adjustment.WHITES -> whites
        Adjustment.BLACKS -> blacks
        Adjustment.TEMPERATURE -> temperature
        Adjustment.TINT -> tint
        Adjustment.VIBRANCE -> vibrance
        Adjustment.SATURATION -> saturation
        Adjustment.SHARPEN -> sharpen
        Adjustment.VIGNETTE -> vignette
    }

    fun with(key: Adjustment, value: Float): Adjustments {
        val v = key.range.clamp(value)
        return when (key) {
            Adjustment.EXPOSURE -> copy(exposure = v)
            Adjustment.CONTRAST -> copy(contrast = v)
            Adjustment.HIGHLIGHTS -> copy(highlights = v)
            Adjustment.SHADOWS -> copy(shadows = v)
            Adjustment.WHITES -> copy(whites = v)
            Adjustment.BLACKS -> copy(blacks = v)
            Adjustment.TEMPERATURE -> copy(temperature = v)
            Adjustment.TINT -> copy(tint = v)
            Adjustment.VIBRANCE -> copy(vibrance = v)
            Adjustment.SATURATION -> copy(saturation = v)
            Adjustment.SHARPEN -> copy(sharpen = v)
            Adjustment.VIGNETTE -> copy(vignette = v)
        }
    }

    fun normalized(): Adjustments = Adjustment.entries.fold(NEUTRAL) { acc, k -> acc.with(k, get(k)) }

    companion object {
        val NEUTRAL = Adjustments()
    }
}

/** Every slider of recipe v1, in UI order, with its JSON key and range. */
enum class Adjustment(val key: String, val label: String, val range: Range, val group: Group) {
    EXPOSURE("exposure", "Exposure", Ranges.EXPOSURE, Group.LIGHT),
    CONTRAST("contrast", "Contrast", Ranges.SIGNED, Group.LIGHT),
    HIGHLIGHTS("highlights", "Highlights", Ranges.SIGNED, Group.LIGHT),
    SHADOWS("shadows", "Shadows", Ranges.SIGNED, Group.LIGHT),
    WHITES("whites", "Whites", Ranges.SIGNED, Group.LIGHT),
    BLACKS("blacks", "Blacks", Ranges.SIGNED, Group.LIGHT),
    TEMPERATURE("temperature", "Warmth", Ranges.SIGNED, Group.COLOR),
    TINT("tint", "Tint", Ranges.SIGNED, Group.COLOR),
    VIBRANCE("vibrance", "Vibrance", Ranges.SIGNED, Group.COLOR),
    SATURATION("saturation", "Saturation", Ranges.SIGNED, Group.COLOR),
    SHARPEN("sharpen", "Sharpen", Ranges.POSITIVE, Group.DETAIL),
    VIGNETTE("vignette", "Vignette", Ranges.SIGNED, Group.DETAIL),
    ;

    enum class Group(val label: String) { LIGHT("Light"), COLOR("Colour"), DETAIL("Detail") }
}

@Serializable
data class Filter(
    /** A built-in LUT id from [BuiltInLuts]; an unknown id is a validation error. */
    val id: String,
    @SerialName("strength") val strength: Float = 100f,
) {
    fun normalized(): Filter = copy(strength = Ranges.POSITIVE.clamp(strength))
}

/** Video-only block. A video recipe may use [Geometry.rotate90] and this block, nothing else (recipe v1). */
@Serializable
data class VideoEdit(
    val trimStartMs: Long = 0,
    /** Exclusive end of the kept range; null keeps the video to its end. */
    val trimEndMs: Long? = null,
    val mute: Boolean = false,
) {
    val isIdentity: Boolean get() = trimStartMs == 0L && trimEndMs == null && !mute

    fun normalized(): VideoEdit {
        val start = trimStartMs.coerceAtLeast(0)
        val end = trimEndMs?.coerceAtLeast(start + VideoPlan.MIN_DURATION_MS)
        return copy(trimStartMs = start, trimEndMs = end)
    }
}

data class Range(val min: Float, val max: Float, val neutral: Float = 0f) {
    fun clamp(v: Float): Float = finiteOr(v, neutral).coerceIn(min, max)
    operator fun contains(v: Float): Boolean = v.isFinite() && v >= min && v <= max
}

object Ranges {
    val EXPOSURE = Range(-5f, 5f)
    val SIGNED = Range(-100f, 100f)
    val POSITIVE = Range(0f, 100f)
    val STRAIGHTEN = Range(-45f, 45f)
}

/** Crop aspect presets. [ratio] is width / height; null means unconstrained. */
enum class AspectRatio(val key: String, val label: String, val ratio: Float?) {
    FREE("free", "Free", null),
    ORIGINAL("original", "Original", null),
    SQUARE("1:1", "Square", 1f),
    R4_5("4:5", "4:5", 4f / 5f),
    R5_4("5:4", "5:4", 5f / 4f),
    R3_4("3:4", "3:4", 3f / 4f),
    R4_3("4:3", "4:3", 4f / 3f),
    R2_3("2:3", "2:3", 2f / 3f),
    R3_2("3:2", "3:2", 3f / 2f),
    R9_16("9:16", "9:16", 9f / 16f),
    R16_9("16:9", "16:9", 16f / 9f),
    ;

    /** The same preset in the other orientation (4:3 ↔ 3:4). */
    fun rotated(): AspectRatio = when (this) {
        R4_5 -> R5_4
        R5_4 -> R4_5
        R3_4 -> R4_3
        R4_3 -> R3_4
        R2_3 -> R3_2
        R3_2 -> R2_3
        R9_16 -> R16_9
        R16_9 -> R9_16
        else -> this
    }

    /** Pixel aspect (width / height) for a frame of [frameW] × [frameH]; null when unconstrained. */
    fun pixelRatio(frameW: Int, frameH: Int): Float? = when (this) {
        FREE -> null
        ORIGINAL -> frameW.toFloat() / frameH.toFloat()
        else -> ratio
    }

    companion object {
        fun fromKey(key: String?): AspectRatio = entries.firstOrNull { it.key == key } ?: FREE
    }
}

internal fun finiteOr(v: Float, fallback: Float): Float = if (v.isFinite()) v else fallback
