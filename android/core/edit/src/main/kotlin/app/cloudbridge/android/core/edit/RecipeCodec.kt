// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.edit

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Thrown for a document that is not a usable recipe v1. [reason] is a stable machine-readable code. */
class RecipeException(val reason: String, message: String) : Exception(message)

/**
 * Recipe v1 JSON codec (docs/EDITING.md §2, schema `docs/schemas/recipe-v1.schema.json`).
 *
 * Decoding is strict about what matters and lenient about what does not:
 * - `format` must be `app.cloudbridge.edit`, `version` must be 1 (a newer version is `unsupported_version`, never
 *   silently half-applied);
 * - unknown keys are ignored (they come from a newer minor writer and are not rendered);
 * - values out of range are an `invalid_value` error rather than being clamped, so a corrupt recipe is never rendered as
 *   something the user did not make. [Recipe.normalized] exists for editor input.
 */
object RecipeCodec {
    /** Upper bound for a recipe document; a recipe is a few hundred bytes. */
    const val MAX_BYTES = 16 * 1024

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
        prettyPrint = false
    }

    private val pretty = Json(json) { prettyPrint = true }

    fun encode(recipe: Recipe, prettyPrint: Boolean = false): String =
        (if (prettyPrint) pretty else json).encodeToString(Recipe.serializer(), recipe)

    fun decode(text: String): Recipe {
        if (text.length > MAX_BYTES) throw RecipeException("too_large", "Recipe exceeds $MAX_BYTES bytes")
        val root: JsonObject = try {
            json.parseToJsonElement(text).jsonObject
        } catch (e: SerializationException) {
            throw RecipeException("malformed", "Not a JSON object")
        } catch (e: IllegalArgumentException) {
            throw RecipeException("malformed", "Not a JSON object")
        }
        val format = runCatching { root["format"]?.jsonPrimitive?.contentOrNull }.getOrNull()
        if (format != Recipe.FORMAT) throw RecipeException("wrong_format", "Not a CloudBridge edit recipe")
        val version = runCatching { root["version"]?.jsonPrimitive?.intOrNull }.getOrNull()
            ?: throw RecipeException("malformed", "Missing version")
        if (version > Recipe.VERSION) throw RecipeException("unsupported_version", "Recipe version $version is newer than this app")
        if (version < 1) throw RecipeException("malformed", "Invalid version")
        val recipe = try {
            json.decodeFromJsonElement(Recipe.serializer(), root)
        } catch (e: SerializationException) {
            throw RecipeException("malformed", e.message ?: "Malformed recipe")
        } catch (e: IllegalArgumentException) {
            throw RecipeException("malformed", e.message ?: "Malformed recipe")
        }
        val problems = validate(recipe)
        if (problems.isNotEmpty()) throw RecipeException("invalid_value", problems.joinToString("; "))
        return recipe
    }

    /** Every rule of the v1 schema that the type system does not already enforce. Empty when valid. */
    fun validate(recipe: Recipe): List<String> = buildList {
        val g = recipe.geometry
        if (g.rotate90 !in setOf(0, 90, 180, 270)) add("geometry.rotate90 must be 0, 90, 180 or 270")
        if (g.straighten !in Ranges.STRAIGHTEN) add("geometry.straighten out of range")
        val c = g.crop
        val values = listOf(c.x, c.y, c.w, c.h)
        if (values.any { !it.isFinite() }) {
            add("geometry.crop must be finite")
        } else {
            if (c.w < CropRect.MIN_SIZE || c.h < CropRect.MIN_SIZE) add("geometry.crop too small")
            if (c.x < 0f || c.y < 0f || c.right > 1f + EPS || c.bottom > 1f + EPS) add("geometry.crop outside the frame")
        }
        if (AspectRatio.entries.none { it.key == g.aspect }) add("geometry.aspect unknown")
        Adjustment.entries.forEach { a -> if (recipe.adjust.get(a) !in a.range) add("adjust.${a.key} out of range") }
        recipe.filter?.let { f ->
            if (BuiltInLuts.byId(f.id) == null) add("filter.id unknown")
            if (f.strength !in Ranges.POSITIVE) add("filter.strength out of range")
        }
        recipe.video?.let { v ->
            if (v.trimStartMs < 0) add("video.trimStartMs negative")
            val end = v.trimEndMs
            if (end != null && end - v.trimStartMs < VideoPlan.MIN_DURATION_MS) add("video trim range too short")
            if (!recipe.adjust.isIdentity || recipe.filter != null || g.flipH || g.flipV || g.straighten != 0f || !g.crop.isFull) {
                add("a video recipe may only rotate, trim and mute")
            }
        }
    }

    private const val EPS = 1e-4f
}
