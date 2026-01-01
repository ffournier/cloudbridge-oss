// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.editor

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.ColorSpace
import android.graphics.HardwareRenderer
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RenderNode
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.hardware.HardwareBuffer
import android.media.ImageReader
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ShaderBrush
import app.cloudbridge.android.core.edit.AgslShaders
import app.cloudbridge.android.core.edit.Calibration
import app.cloudbridge.android.core.edit.CpuRenderer
import app.cloudbridge.android.core.edit.GeometryPlan
import app.cloudbridge.android.core.edit.GpuUniforms
import app.cloudbridge.android.core.edit.ImageDiff
import app.cloudbridge.android.core.edit.Lut3D
import app.cloudbridge.android.core.edit.Recipe
import java.util.IdentityHashMap

/**
 * AGSL preview pipeline (Android 13+): the two [AgslShaders] passes over one source bitmap. Not thread-safe;
 * used from the UI thread (preview) or from the single parity-check thread, each with its own instance.
 */
@RequiresApi(Build.VERSION_CODES.TIRAMISU)
internal class GpuPipeline(source: Bitmap) {
    private val color = RuntimeShader(AgslShaders.COLOR)
    private val spatial = RuntimeShader(AgslShaders.SPATIAL)
    private val image = BitmapShader(source, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply {
        filterMode = BitmapShader.FILTER_MODE_LINEAR
    }
    val sourceWidth = source.width
    val sourceHeight = source.height
    private val luts = IdentityHashMap<Lut3D, BitmapShader>()

    /** The final shader for [recipe] drawn into an output of [outW] × [outH] at the origin. */
    fun shaderFor(recipe: Recipe, outW: Int, outH: Int): Shader {
        val u = GpuUniforms.of(recipe, sourceWidth, sourceHeight, outW, outH)
        u.color.forEach { (name, v) -> setUniform(color, name, v) }
        u.spatial.forEach { (name, v) -> setUniform(spatial, name, v) }
        color.setInputShader("image", image)
        color.setInputShader("lut", lutShader(u.lut ?: GpuUniforms.IDENTITY_LUT))
        // Re-bind after every uniform change: the parent captures the child's current native instance.
        spatial.setInputShader("color", color)
        return spatial
    }

    private fun setUniform(shader: RuntimeShader, name: String, v: FloatArray) {
        when (v.size) {
            1 -> shader.setFloatUniform(name, v[0])
            2 -> shader.setFloatUniform(name, v[0], v[1])
            3 -> shader.setFloatUniform(name, v[0], v[1], v[2])
            else -> shader.setFloatUniform(name, v)
        }
    }

    private fun lutShader(lut: Lut3D): BitmapShader = luts.getOrPut(lut) {
        val atlas = Bitmap.createBitmap(lut.toAtlasArgb(), lut.size * lut.size, lut.size, Bitmap.Config.ARGB_8888)
        BitmapShader(atlas, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply { filterMode = BitmapShader.FILTER_MODE_NEAREST }
    }

    /** Renders offscreen on the GPU and reads the pixels back (parity check). */
    fun renderOffscreen(recipe: Recipe, outW: Int, outH: Int): Bitmap {
        val reader = ImageReader.newInstance(
            outW, outH, PixelFormat.RGBA_8888, 1,
            HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE or HardwareBuffer.USAGE_GPU_COLOR_OUTPUT,
        )
        val node = RenderNode("cloudbridge-parity").apply { setPosition(0, 0, outW, outH) }
        val renderer = HardwareRenderer()
        try {
            val canvas = node.beginRecording(outW, outH)
            canvas.drawPaint(Paint().apply { shader = shaderFor(recipe, outW, outH); isDither = false })
            node.endRecording()
            renderer.setSurface(reader.surface)
            renderer.setContentRoot(node)
            val sync = renderer.createRenderRequest().setWaitForPresent(true).syncAndDraw()
            check(sync == HardwareRenderer.SYNC_OK) { "GPU draw did not complete ($sync)" }
            val frame = reader.acquireNextImage() ?: error("no frame")
            frame.use { img ->
                val hb = img.hardwareBuffer ?: error("no hardware buffer")
                hb.use {
                    val wrapped = Bitmap.wrapHardwareBuffer(it, ColorSpace.get(ColorSpace.Named.SRGB)) ?: error("wrap failed")
                    return wrapped.copy(Bitmap.Config.ARGB_8888, false).also { wrapped.recycle() }
                }
            }
        } finally {
            renderer.destroy()
            node.discardDisplayList()
            reader.close()
        }
    }
}

/** Live AGSL preview filling [modifier]'s bounds (which must have the output's aspect ratio). */
@RequiresApi(Build.VERSION_CODES.TIRAMISU)
@Composable
internal fun GpuPreview(pipeline: GpuPipeline, recipe: Recipe, modifier: Modifier) {
    Canvas(modifier) {
        val w = size.width.toInt()
        val h = size.height.toInt()
        if (w > 0 && h > 0) drawRect(ShaderBrush(pipeline.shaderFor(recipe, w, h)))
    }
}

/**
 * GPU parity contract check, run once per process on the device: renders the generated [Calibration] chart with every
 * calibration recipe on the GPU and on the CPU and compares them against [ImageDiff.GPU_PREVIEW]. The editor uses the
 * GPU preview only when this passes; otherwise it falls back to the CPU preview.
 */
internal object GpuParity {
    data class Case(val name: String, val diff: ImageDiff?, val error: String?) {
        val passed: Boolean get() = diff?.within(ImageDiff.GPU_PREVIEW) == true
    }

    data class Result(val supported: Boolean, val cases: List<Case>) {
        val passed: Boolean get() = supported && cases.isNotEmpty() && cases.all { it.passed }
        fun summary(): String = when {
            !supported -> "GPU preview needs Android 13 or later; using the CPU preview."
            passed -> "GPU preview matches the reference renderer (${cases.size} checks)."
            else -> "GPU preview differs from the reference renderer; using the CPU preview."
        }
    }

    @Volatile private var cached: Result? = null

    @Synchronized
    fun result(): Result = cached ?: run().also { cached = it }

    private fun run(): Result {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return Result(false, emptyList())
        // Any failure, including OOM, means "use the CPU preview", never a crash.
        return try {
            runChecks()
        } catch (e: Throwable) {
            Result(true, listOf(Case("setup", null, e.javaClass.simpleName)))
        }
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun runChecks(): Result {
        val chart = Calibration.chart()
        val source = Images.toBitmap(chart)
        try {
            val pipeline = try {
                GpuPipeline(source)
            } catch (e: Throwable) {
                return Result(true, listOf(Case("compile", null, e.javaClass.simpleName + ": " + e.message)))
            }
            val cases = Calibration.recipes.map { (name, recipe) ->
                try {
                    val (w, h) = GeometryPlan(recipe.geometry, chart.width, chart.height).scaledSize(200)
                    val cpu = CpuRenderer.render(chart, recipe, w, h)
                    val gpuBitmap = pipeline.renderOffscreen(recipe, w, h)
                    val gpu = Images.toRgb(gpuBitmap).also { gpuBitmap.recycle() }
                    Case(name, ImageDiff.of(cpu, gpu, ImageDiff.GPU_PREVIEW.threshold), null)
                } catch (e: Throwable) {
                    Case(name, null, e.javaClass.simpleName + ": " + e.message)
                }
            }
            return Result(true, cases)
        } finally {
            source.recycle()
        }
    }
}
