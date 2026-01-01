// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.edit

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Golden images: fixed recipes rendered on the synthetic chart must reproduce the reviewed PNGs in
 * `src/test/resources/golden/` to within rounding ([ImageDiff.GOLDEN]). Any intended change to the rendering maths is
 * re-recorded with `./gradlew :core:edit:test -Pcloudbridge.recordGoldens=true` and the PNG diff is reviewed.
 */
class GoldenImageTest {
    private val record = System.getProperty("cloudbridge.recordGoldens") == "true"
    private val dir = File(System.getProperty("cloudbridge.goldenDir") ?: "src/test/resources/golden")
    private val source = Synthetic.chart(96, 64)

    private val cases: Map<String, Recipe> = linkedMapOf(
        "identity" to Recipe.IDENTITY,
        "exposure_plus1" to Recipe(adjust = Adjustments(exposure = 1f)),
        "exposure_minus1" to Recipe(adjust = Adjustments(exposure = -1f)),
        "contrast" to Recipe(adjust = Adjustments(contrast = 60f)),
        "contrast_negative" to Recipe(adjust = Adjustments(contrast = -60f)),
        "highlights_shadows" to Recipe(adjust = Adjustments(highlights = -70f, shadows = 70f)),
        "whites_blacks" to Recipe(adjust = Adjustments(whites = 50f, blacks = -50f)),
        "warm_magenta" to Recipe(adjust = Adjustments(temperature = 60f, tint = 30f)),
        "cool_green" to Recipe(adjust = Adjustments(temperature = -60f, tint = -30f)),
        "vibrance" to Recipe(adjust = Adjustments(vibrance = 80f)),
        "desaturate" to Recipe(adjust = Adjustments(saturation = -100f)),
        "sharpen" to Recipe(adjust = Adjustments(sharpen = 100f)),
        "vignette" to Recipe(adjust = Adjustments(vignette = -80f)),
        "rotate90_flipH" to Recipe(geometry = Geometry(rotate90 = 90, flipH = true)),
        "straighten_crop" to Recipe(geometry = Geometry(straighten = 10f, crop = CropMath.constrain(CropRect.FULL, 10f, FrameSize(96, 64)))),
        "crop_square" to Recipe(geometry = Geometry(crop = CropMath.withAspect(CropRect.FULL, 1f, 0f, FrameSize(96, 64)), aspect = "1:1")),
        "combined" to Recipe(
            geometry = Geometry(rotate90 = 270, flipV = true, straighten = -6f, crop = CropRect(0.1f, 0.15f, 0.75f, 0.7f)),
            adjust = Adjustments(exposure = 0.3f, contrast = 25f, highlights = -20f, shadows = 30f, temperature = 15f,
                vibrance = 20f, sharpen = 40f, vignette = -30f),
            filter = Filter("cb.teal-amber", 80f),
        ),
    ) + BuiltInLuts.all.associate { "lut_${it.id.removePrefix("cb.")}" to Recipe(filter = Filter(it.id)) }

    @Test fun `renders match the golden images`() {
        val failures = mutableListOf<String>()
        cases.forEach { (name, recipe) ->
            val r = recipe.normalized()
            val (w, h) = GeometryPlan(r.geometry, source.width, source.height).let { it.outWidth to it.outHeight }
            val out = CpuRenderer.render(source, r, w, h)
            val file = File(dir, "$name.png")
            if (record) {
                Png.write(out, file)
            } else {
                assertTrue("missing golden ${file.name}; record with -Pcloudbridge.recordGoldens=true", file.exists())
                val golden = Png.read(file)
                if (golden.width != out.width || golden.height != out.height) {
                    failures += "$name: size ${out.width}x${out.height} vs golden ${golden.width}x${golden.height}"
                } else {
                    val d = ImageDiff.of(golden, out, threshold = ImageDiff.GOLDEN.threshold)
                    if (!d.within(ImageDiff.GOLDEN)) failures += "$name: $d"
                }
            }
        }
        assertTrue(failures.joinToString("\n"), failures.isEmpty())
    }

    @Test fun `the source chart itself is a golden`() {
        val file = File(dir, "source_chart.png")
        if (record) Png.write(source, file)
        assertTrue(ImageDiff.of(Png.read(file), source, 0).maxAbs == 0)
    }
}
