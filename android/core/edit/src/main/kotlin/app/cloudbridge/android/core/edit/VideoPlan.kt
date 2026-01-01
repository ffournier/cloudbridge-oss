// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.edit

/**
 * What a video recipe asks the platform exporter (Media3 Transformer on Android) to do. Pure and validated
 * here so the exporter only translates fields.
 */
data class VideoPlan(
    val clipStartMs: Long,
    /** Exclusive end; [Long.MIN_VALUE] keeps the video to its end (Media3's `C.TIME_END_OF_SOURCE`). */
    val clipEndMs: Long,
    /** Clockwise display rotation to add, 0/90/180/270. */
    val rotationDegrees: Int,
    val removeAudio: Boolean,
) {
    val trims: Boolean get() = clipStartMs > 0 || clipEndMs != END_OF_SOURCE
    val isNoOp: Boolean get() = !trims && rotationDegrees == 0 && !removeAudio

    companion object {
        /** The shortest clip that can be saved. */
        const val MIN_DURATION_MS = 500L
        const val END_OF_SOURCE = Long.MIN_VALUE

        /**
         * Resolves [recipe] against a video of [durationMs] (null if unknown). Throws [RecipeException] for a recipe
         * that is not a valid video recipe or a trim outside the video.
         */
        fun from(recipe: Recipe, durationMs: Long?): VideoPlan {
            val problems = RecipeCodec.validate(recipe.copy(video = recipe.video ?: VideoEdit()))
            if (problems.isNotEmpty()) throw RecipeException("invalid_value", problems.joinToString("; "))
            val v = recipe.video ?: VideoEdit()
            val start = v.trimStartMs
            var end = v.trimEndMs
            if (durationMs != null) {
                if (start >= durationMs) throw RecipeException("invalid_value", "trim start is after the end of the video")
                if (end != null && end >= durationMs) end = null // trimming at or past the end keeps the end
                val effectiveEnd = end ?: durationMs
                if (effectiveEnd - start < MIN_DURATION_MS) throw RecipeException("invalid_value", "video trim range too short")
            }
            return VideoPlan(
                clipStartMs = start,
                clipEndMs = end ?: END_OF_SOURCE,
                rotationDegrees = Math.floorMod(recipe.geometry.rotate90, 360),
                removeAudio = v.mute,
            )
        }
    }
}
