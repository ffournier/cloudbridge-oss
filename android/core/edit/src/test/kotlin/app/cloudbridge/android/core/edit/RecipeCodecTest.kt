// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.edit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class RecipeCodecTest {
    private val full = Recipe(
        geometry = Geometry(rotate90 = 90, flipH = true, straighten = 3.5f, crop = CropRect(0.1f, 0.2f, 0.5f, 0.6f), aspect = "4:3"),
        adjust = Adjustments(exposure = 0.7f, contrast = 20f, highlights = -40f, shadows = 35f, whites = 5f, blacks = -10f,
            temperature = 12f, tint = -3f, vibrance = 25f, saturation = -5f, sharpen = 30f, vignette = -20f),
        filter = Filter("cb.film", 65f),
    )

    @Test fun `round trip keeps every field`() {
        val text = RecipeCodec.encode(full)
        assertEquals(full, RecipeCodec.decode(text))
        assertEquals(full, RecipeCodec.decode(RecipeCodec.encode(full, prettyPrint = true)))
    }

    @Test fun `identity recipe is complete and self-describing`() {
        val text = RecipeCodec.encode(Recipe.IDENTITY)
        assertTrue(text.contains("\"format\":\"app.cloudbridge.edit\""))
        assertTrue(text.contains("\"version\":1"))
        assertTrue(text.contains("\"exposure\":0.0"))
        assertFalse("absent filter is omitted, not null", text.contains("filter"))
        assertTrue(RecipeCodec.decode(text).isIdentity)
    }

    @Test fun `minimal document uses defaults`() {
        val r = RecipeCodec.decode("""{"format":"app.cloudbridge.edit","version":1}""")
        assertEquals(Recipe.IDENTITY, r)
    }

    @Test fun `unknown keys are ignored`() {
        val r = RecipeCodec.decode("""{"format":"app.cloudbridge.edit","version":1,"futureThing":{"a":1},"adjust":{"exposure":1.0,"clarity":20}}""")
        assertEquals(1f, r.adjust.exposure)
    }

    @Test fun `wrong format, newer version and garbage are rejected with stable codes`() {
        expect("wrong_format") { RecipeCodec.decode("""{"format":"other","version":1}""") }
        expect("wrong_format") { RecipeCodec.decode("""{"version":1}""") }
        expect("unsupported_version") { RecipeCodec.decode("""{"format":"app.cloudbridge.edit","version":2}""") }
        expect("malformed") { RecipeCodec.decode("""{"format":"app.cloudbridge.edit","version":0}""") }
        expect("malformed") { RecipeCodec.decode("""{"format":"app.cloudbridge.edit"}""") }
        expect("malformed") { RecipeCodec.decode("[1,2]") }
        expect("malformed") { RecipeCodec.decode("not json") }
        expect("malformed") { RecipeCodec.decode("""{"format":"app.cloudbridge.edit","version":1,"adjust":{"exposure":"x"}}""") }
        expect("too_large") { RecipeCodec.decode(" ".repeat(RecipeCodec.MAX_BYTES + 1)) }
    }

    @Test fun `out of range values are errors, not silently clamped`() {
        val bad = listOf(
            """"adjust":{"exposure":5.5}""",
            """"adjust":{"contrast":-101}""",
            """"adjust":{"sharpen":-1}""",
            """"geometry":{"rotate90":45}""",
            """"geometry":{"straighten":46}""",
            """"geometry":{"crop":{"x":0.6,"y":0,"w":0.5,"h":1}}""",
            """"geometry":{"crop":{"x":0,"y":0,"w":0.001,"h":1}}""",
            """"geometry":{"aspect":"7:5"}""",
            """"filter":{"id":"someone-elses-lut","strength":50}""",
            """"filter":{"id":"cb.mono","strength":150}""",
        )
        bad.forEach { body ->
            expect("invalid_value") { RecipeCodec.decode("""{"format":"app.cloudbridge.edit","version":1,$body}""") }
        }
    }

    @Test fun `non-finite numbers are rejected`() {
        expect("malformed") { RecipeCodec.decode("""{"format":"app.cloudbridge.edit","version":1,"adjust":{"exposure":NaN}}""") }
    }

    @Test fun `video recipes may only rotate, trim and mute`() {
        val ok = Recipe(geometry = Geometry(rotate90 = 270), video = VideoEdit(1000, 5000, true))
        assertEquals(ok, RecipeCodec.decode(RecipeCodec.encode(ok)))
        expect("invalid_value") { RecipeCodec.decode(RecipeCodec.encode(ok.copy(adjust = Adjustments(exposure = 1f)))) }
        expect("invalid_value") { RecipeCodec.decode(RecipeCodec.encode(ok.copy(geometry = Geometry(flipH = true)))) }
        expect("invalid_value") { RecipeCodec.decode(RecipeCodec.encode(ok.copy(video = VideoEdit(1000, 1200)))) }
    }

    @Test fun `normalized clamps editor input into range`() {
        val n = Recipe(
            geometry = Geometry(rotate90 = -90, straighten = 99f, crop = CropRect(0.9f, -1f, 0.5f, Float.NaN), aspect = "bogus"),
            adjust = Adjustments(exposure = 9f, contrast = Float.POSITIVE_INFINITY, sharpen = -5f),
            filter = Filter("cb.mono", 500f),
        ).normalized()
        assertEquals(270, n.geometry.rotate90)
        assertEquals(45f, n.geometry.straighten)
        assertEquals(CropRect(0.5f, 0f, 0.5f, 1f), n.geometry.crop)
        assertEquals("free", n.geometry.aspect)
        assertEquals(5f, n.adjust.exposure)
        assertEquals(0f, n.adjust.contrast)
        assertEquals(0f, n.adjust.sharpen)
        assertEquals(100f, n.filter!!.strength)
        assertTrue(RecipeCodec.validate(n).isEmpty())
    }

    @Test fun `a recipe never carries identifying data`() {
        val text = RecipeCodec.encode(full).lowercase()
        listOf("id\":\"", "asset", "filename", "path", "lat", "lon", "gps", "exif").forEach { word ->
            if (word == "id\":\"") {
                // The only "id" key is the filter id.
                assertEquals(1, Regex("\"id\":").findAll(text).count())
            } else {
                assertFalse("recipe must not contain $word", text.contains(word))
            }
        }
    }

    private fun expect(reason: String, block: () -> Unit) {
        try {
            block()
            fail("expected $reason")
        } catch (e: RecipeException) {
            assertEquals(e.message, reason, e.reason)
        }
    }
}
