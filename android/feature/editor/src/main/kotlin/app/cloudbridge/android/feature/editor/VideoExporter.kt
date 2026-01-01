// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.editor

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.ScaleAndRotateTransformation
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import app.cloudbridge.android.core.edit.VideoPlan
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Video trim / rotate / mute with Media3 Transformer, entirely on the phone. The output is an MP4 in the
 * scratch directory; the caller copies it to the gallery and deletes it.
 */
@OptIn(UnstableApi::class)
internal object VideoExporter {
    /** Builds the Transformer input for [plan]. Pure translation, no I/O. */
    fun editedItem(input: File, plan: VideoPlan): EditedMediaItem {
        val clipping = MediaItem.ClippingConfiguration.Builder()
            .setStartPositionMs(plan.clipStartMs)
            .setEndPositionMs(if (plan.clipEndMs == VideoPlan.END_OF_SOURCE) C.TIME_END_OF_SOURCE else plan.clipEndMs)
            .build()
        val item = MediaItem.Builder().setUri(Uri.fromFile(input)).setClippingConfiguration(clipping).build()
        val videoEffects = if (plan.rotationDegrees == 0) {
            emptyList()
        } else {
            // ScaleAndRotateTransformation rotates counter-clockwise; recipe rotation is clockwise.
            listOf(ScaleAndRotateTransformation.Builder().setRotationDegrees(((360 - plan.rotationDegrees) % 360).toFloat()).build())
        }
        return EditedMediaItem.Builder(item)
            .setRemoveAudio(plan.removeAudio)
            .setEffects(Effects(emptyList(), videoEffects))
            .build()
    }

    /**
     * iPhone videos are often 10-bit HLG/Dolby Vision; phones without a 10-bit encoder fail with the default "keep
     * HDR" mode, so the copy is tone-mapped to SDR (the editor's copies are SDR, docs/EDITING.md §10).
     */
    fun composition(input: File, plan: VideoPlan): Composition =
        Composition.Builder(EditedMediaItemSequence.Builder(editedItem(input, plan)).build())
            .setHdrMode(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL)
            .build()

    /** Runs the export; [progress] receives 0..100. Cancelling the coroutine cancels the export. */
    suspend fun export(context: Context, input: File, plan: VideoPlan, output: File, progress: (Int) -> Unit) =
        withContext(Dispatchers.Main) {
            // A purge or clearShared may have removed the scratch directory.
            output.parentFile?.mkdirs()
            output.delete()
            coroutineScope {
                val main = Handler(Looper.getMainLooper())
                var transformer: Transformer? = null
                val poller = launch {
                    val holder = ProgressHolder()
                    while (isActive) {
                        val t = transformer
                        if (t != null && t.getProgress(holder) == Transformer.PROGRESS_STATE_AVAILABLE) progress(holder.progress)
                        delay(250)
                    }
                }
                try {
                    suspendCancellableCoroutine { cont ->
                        val t = Transformer.Builder(context)
                            .addListener(object : Transformer.Listener {
                                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                                    if (cont.isActive) cont.resume(Unit)
                                }

                                override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                                    if (cont.isActive) cont.resumeWithException(IOException("Video export failed: ${exportException.errorCodeName}", exportException))
                                }
                            })
                            .build()
                        transformer = t
                        // Transformer must be driven from the thread it was created on.
                        cont.invokeOnCancellation { main.post { t.cancel() } }
                        t.start(composition(input, plan), output.absolutePath)
                    }
                    progress(100)
                } catch (e: Throwable) {
                    output.delete()
                    throw e
                } finally {
                    poller.cancel()
                }
            }
        }
}
