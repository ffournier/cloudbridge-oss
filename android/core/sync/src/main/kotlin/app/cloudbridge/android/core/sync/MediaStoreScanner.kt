// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.sync

import android.Manifest
import android.content.ContentResolver
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import app.cloudbridge.android.core.data.db.UploadDao
import app.cloudbridge.android.core.data.db.UploadFingerprint
import app.cloudbridge.android.core.data.settings.BackupPreferences
import app.cloudbridge.android.core.data.settings.BackupSources
import java.io.InputStream

/** One phone media item as seen in MediaStore. */
data class DeviceMedia(
    val contentUri: String,
    val mediaStoreId: Long,
    val displayName: String,
    val mime: String,
    val isVideo: Boolean,
    val sizeBytes: Long,
    val capturedAtMs: Long,
    val dateAddedMs: Long,
    val relativePath: String?,
    val modifiedAtMs: Long = 0,
    val generation: Long? = null,
)

/** Media read permission state, including Android 14 "selected photos only" access. */
enum class MediaAccess { FULL, PARTIAL, NONE }

object MediaPermissions {
    fun required(): Array<String> = when {
        Build.VERSION.SDK_INT >= 34 -> arrayOf(
            Manifest.permission.READ_MEDIA_IMAGES,
            Manifest.permission.READ_MEDIA_VIDEO,
            Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED,
            Manifest.permission.ACCESS_MEDIA_LOCATION,
        )
        Build.VERSION.SDK_INT >= 33 -> arrayOf(
            Manifest.permission.READ_MEDIA_IMAGES,
            Manifest.permission.READ_MEDIA_VIDEO,
            Manifest.permission.ACCESS_MEDIA_LOCATION,
        )
        else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.ACCESS_MEDIA_LOCATION)
    }

    fun access(context: Context): MediaAccess {
        fun granted(p: String) = ContextCompat.checkSelfPermission(context, p) == PackageManager.PERMISSION_GRANTED
        return when {
            Build.VERSION.SDK_INT >= 33 &&
                granted(Manifest.permission.READ_MEDIA_IMAGES) && granted(Manifest.permission.READ_MEDIA_VIDEO) -> MediaAccess.FULL
            Build.VERSION.SDK_INT >= 34 && granted(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) -> MediaAccess.PARTIAL
            Build.VERSION.SDK_INT >= 33 &&
                (granted(Manifest.permission.READ_MEDIA_IMAGES) || granted(Manifest.permission.READ_MEDIA_VIDEO)) -> MediaAccess.PARTIAL
            Build.VERSION.SDK_INT < 33 && granted(Manifest.permission.READ_EXTERNAL_STORAGE) -> MediaAccess.FULL
            else -> MediaAccess.NONE
        }
    }

    fun hasMediaLocation(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_MEDIA_LOCATION) == PackageManager.PERMISSION_GRANTED
}

/** Queries MediaStore (read-only) and adds newly eligible items to the backup queue. */
class MediaStoreScanner(private val context: Context, private val dao: UploadDao) {

    private val resolver: ContentResolver get() = context.contentResolver

    fun query(sinceMs: Long): List<DeviceMedia> {
        if (MediaPermissions.access(context) == MediaAccess.NONE) return emptyList()
        val volume = MediaStore.VOLUME_EXTERNAL
        return queryCollection(MediaStore.Images.Media.getContentUri(volume), false, sinceMs) +
            queryCollection(MediaStore.Video.Media.getContentUri(volume), true, sinceMs)
    }

    private fun queryCollection(collection: Uri, isVideo: Boolean, sinceMs: Long): List<DeviceMedia> {
        val hasGeneration = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
        val projection = listOfNotNull(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_ADDED,
            MediaStore.MediaColumns.DATE_MODIFIED,
            MediaStore.MediaColumns.DATE_TAKEN,
            MediaStore.MediaColumns.RELATIVE_PATH,
            if (hasGeneration) MediaStore.MediaColumns.GENERATION_MODIFIED else null,
        ).toTypedArray()
        val selection = "${MediaStore.MediaColumns.DATE_ADDED} >= ? AND ${MediaStore.MediaColumns.SIZE} > 0"
        val args = arrayOf((sinceMs / 1000).toString())
        val out = ArrayList<DeviceMedia>()
        resolver.query(collection, projection, selection, args, "${MediaStore.MediaColumns.DATE_ADDED} ASC")?.use { c ->
            val idCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
            val nameCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
            val mimeCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.MIME_TYPE)
            val sizeCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
            val addedCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_ADDED)
            val takenCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_TAKEN)
            val pathCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.RELATIVE_PATH)
            val modCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_MODIFIED)
            val genCol = if (hasGeneration) c.getColumnIndex(MediaStore.MediaColumns.GENERATION_MODIFIED) else -1
            while (c.moveToNext()) {
                val id = c.getLong(idCol)
                val addedMs = c.getLong(addedCol) * 1000
                val takenMs = if (c.isNull(takenCol)) 0L else c.getLong(takenCol)
                out += DeviceMedia(
                    contentUri = ContentUris.withAppendedId(collection, id).toString(),
                    mediaStoreId = id,
                    displayName = c.getString(nameCol) ?: "media_$id",
                    mime = c.getString(mimeCol) ?: if (isVideo) "video/mp4" else "image/jpeg",
                    isVideo = isVideo,
                    sizeBytes = c.getLong(sizeCol),
                    capturedAtMs = if (takenMs > 0) takenMs else addedMs,
                    dateAddedMs = addedMs,
                    relativePath = c.getString(pathCol),
                    modifiedAtMs = if (c.isNull(modCol)) 0L else c.getLong(modCol) * 1000,
                    generation = if (genCol >= 0 && !c.isNull(genCol)) c.getLong(genCol) else null,
                )
            }
        }
        return out
    }

    /** Adds eligible items to the queue and invalidates hashes of pending items that changed. Returns new count. */
    suspend fun discover(prefs: BackupPreferences, nowMs: Long): Int {
        if (!prefs.enabled) return 0
        return Discovery.enqueue(query(prefs.discoveryCutoffEpochMs), prefs, RoomDiscoveryStore(dao), nowMs)
    }

    /** Counts (read-only) what is on the phone for [sources]; null without any media permission. */
    fun inventory(sources: BackupSources, sinceMs: Long = 0): MediaInventory? {
        if (MediaPermissions.access(context) == MediaAccess.NONE) return null
        return MediaInventory.of(query(sinceMs), sources, sinceMs)
    }
}

/** Pure selection rules applied to MediaStore rows. */
object DiscoveryPolicy {
    fun select(items: List<DeviceMedia>, prefs: BackupPreferences): List<DeviceMedia> =
        items.filter {
            it.dateAddedMs >= prefs.discoveryCutoffEpochMs &&
                FolderFilter.includes(it.relativePath, it.isVideo, prefs.sources)
        }

    /** A pending row is stale when MediaStore reports a different generation (API 30+) or modification time. */
    fun changed(known: UploadFingerprint, now: DeviceMedia): Boolean =
        if (known.generation != null && now.generation != null) known.generation != now.generation
        else known.modifiedAtMs != 0L && now.modifiedAtMs != 0L && known.modifiedAtMs != now.modifiedAtMs
}

/**
 * Opens media read-only. Asks for the unredacted original (with GPS EXIF) when ACCESS_MEDIA_LOCATION is held, and
 * falls back to the plain URI if the platform refuses the original.
 */
class ContentResolverMediaSource(private val context: Context) : MediaSource {
    private fun <T> withOriginalFallback(contentUri: String, block: (Uri) -> T): T {
        val uri = Uri.parse(contentUri)
        if (MediaPermissions.hasMediaLocation(context)) {
            try {
                return block(MediaStore.setRequireOriginal(uri))
            } catch (_: SecurityException) {
            } catch (_: UnsupportedOperationException) {
            }
        }
        return block(uri)
    }

    override fun open(contentUri: String): InputStream = withOriginalFallback(contentUri) {
        context.contentResolver.openInputStream(it) ?: throw java.io.FileNotFoundException("Media no longer available")
    }

    override fun size(contentUri: String): Long? = runCatching {
        withOriginalFallback(contentUri) { u ->
            context.contentResolver.openAssetFileDescriptor(u, "r")?.use { it.length.takeIf { l -> l >= 0 } }
        }
    }.getOrNull()
}
