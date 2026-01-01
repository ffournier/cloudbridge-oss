// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.edit

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.float
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The published JSON Schema (docs/schemas/recipe-v1.schema.json) and the Kotlin model must describe the same format. */
class SchemaParityTest {
    private val schema: JsonObject = run {
        // Gradle runs tests with the module directory (android/core/edit) as working directory.
        val file = File("../../../docs/schemas/recipe-v1.schema.json")
        assertTrue("schema not found at ${file.absolutePath}", file.exists())
        Json.parseToJsonElement(file.readText()).jsonObject
    }

    private fun props(vararg path: String): JsonObject {
        var o = schema["properties"]!!.jsonObject
        for (p in path) o = o[p]!!.jsonObject["properties"]!!.jsonObject
        return o
    }

    @Test fun `format and version constants`() {
        val p = props()
        assertEquals(Recipe.FORMAT, p["format"]!!.jsonObject["const"]!!.jsonPrimitive.content)
        assertEquals(Recipe.VERSION, p["version"]!!.jsonObject["const"]!!.jsonPrimitive.content.toInt())
    }

    @Test fun `adjustment keys and ranges match`() {
        val p = props("adjust")
        assertEquals(Adjustment.entries.map { it.key }.toSet(), p.keys)
        Adjustment.entries.forEach { a ->
            val o = p[a.key]!!.jsonObject
            assertEquals(a.key, a.range.min, o["minimum"]!!.jsonPrimitive.float)
            assertEquals(a.key, a.range.max, o["maximum"]!!.jsonPrimitive.float)
        }
        // Every serialised adjustment key is in the schema.
        val encoded = Json.parseToJsonElement(RecipeCodec.encode(Recipe.IDENTITY)).jsonObject["adjust"]!!.jsonObject
        assertEquals(encoded.keys, p.keys)
    }

    @Test fun `geometry keys, aspect presets and straighten range match`() {
        val p = props("geometry")
        val encoded = Json.parseToJsonElement(RecipeCodec.encode(Recipe.IDENTITY)).jsonObject["geometry"]!!.jsonObject
        assertEquals(encoded.keys, p.keys)
        val aspects = p["aspect"]!!.jsonObject["enum"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertEquals(AspectRatio.entries.map { it.key }, aspects)
        assertEquals(Ranges.STRAIGHTEN.min, p["straighten"]!!.jsonObject["minimum"]!!.jsonPrimitive.float)
        assertEquals(Ranges.STRAIGHTEN.max, p["straighten"]!!.jsonObject["maximum"]!!.jsonPrimitive.float)
        assertEquals(CropRect.MIN_SIZE, props("geometry", "crop")["w"]!!.jsonObject["minimum"]!!.jsonPrimitive.float)
    }

    @Test fun `filter ids are exactly the built-in looks`() {
        val ids = props("filter")["id"]!!.jsonObject["enum"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertEquals(BuiltInLuts.all.map { it.id }, ids)
    }

    @Test fun `video keys match`() {
        val encoded = Json.parseToJsonElement(RecipeCodec.encode(Recipe(video = VideoEdit(0, 1000, true)))).jsonObject["video"]!!.jsonObject
        assertEquals(encoded.keys, props("video").keys)
    }
}
