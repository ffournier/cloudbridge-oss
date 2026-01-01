// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.photos

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CameraAlt
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Map
import androidx.compose.material.icons.outlined.Place
import androidx.compose.material.icons.outlined.PhotoAlbum
import androidx.compose.material3.AssistChip
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.cloudbridge.android.core.data.db.AlbumEntity
import app.cloudbridge.android.core.data.photos.AssetInfo
import app.cloudbridge.android.core.data.photos.KeysetPageMapper
import app.cloudbridge.android.core.data.photos.PhotosRepository
import app.cloudbridge.android.core.designsystem.Formats
import app.cloudbridge.android.core.network.VisibilityExpiredException
import app.cloudbridge.android.core.network.model.AssetDetail
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

/** Formatting of EXIF values, which the contract leaves loosely typed. */
object ExifFormat {
    fun exposure(p: JsonPrimitive?): String? {
        p ?: return null
        val d = p.doubleOrNull ?: return p.content.takeIf { it.isNotBlank() }?.let { if (it.endsWith("s")) it else "$it s" }
        if (d <= 0) return null
        return if (d < 1) "1/${Math.round(1 / d)} s" else String.format(Locale.US, "%.1f s", d)
    }

    fun aperture(p: JsonPrimitive?): String? = p?.doubleOrNull?.takeIf { it > 0 }?.let { String.format(Locale.US, "ƒ%.1f", it) }
    fun focal(p: JsonPrimitive?): String? = p?.doubleOrNull?.takeIf { it > 0 }?.let { String.format(Locale.US, "%.0f mm", it) }
    fun iso(p: JsonPrimitive?): String? = p?.doubleOrNull?.let { "ISO ${it.toInt()}" } ?: p?.content?.takeIf { it.isNotBlank() && it != "null" }

    /** Exposure compensation: "0 ev", "+0.7 ev", "−1.3 ev". */
    fun bias(p: JsonPrimitive?): String? {
        val d = p?.doubleOrNull ?: return null
        if (kotlin.math.abs(d) < 0.05) return "0 ev"
        return (if (d > 0) "+" else "−") + String.format(Locale.US, "%.1f", kotlin.math.abs(d)) + " ev"
    }

    fun format(d: AssetDetail): String? =
        d.filename?.substringAfterLast('.', "")?.uppercase()?.takeIf { it.isNotEmpty() } ?: d.uti
}

/** Pure text of the info panel, so the formatting is unit-tested without Compose. */
object InfoFormat {
    private val SUBTYPE_LABELS = linkedMapOf(
        "live" to "Live Photo", "portrait" to "Portrait", "hdr" to "HDR", "panorama" to "Panorama", "raw" to "RAW",
        "selfie" to "Selfie", "screenshot" to "Screenshot", "slomo" to "Slo-mo", "timelapse" to "Time-lapse",
        "cinematic" to "Cinematic", "screen_recording" to "Screen recording", "animated" to "Animated",
        "spatial" to "Spatial", "long_exposure" to "Long exposure",
    )

    /** "Saturday 1 November 2026" and "10:00" in the device's zone and locale. */
    fun dateLines(createdAt: String, zone: ZoneId = ZoneId.systemDefault(), locale: Locale = Locale.getDefault()): Pair<String, String> {
        val ms = KeysetPageMapper.parseInstantMs(createdAt)
        val t = Instant.ofEpochMilli(ms).atZone(zone)
        return DateTimeFormatter.ofPattern("EEEE d MMMM yyyy", locale).format(t) to
            DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).withLocale(locale).format(t)
    }

    fun camera(d: AssetDetail): String? = app.cloudbridge.android.core.data.photos.SearchSuggestions.cameraLabel(d.exif?.make, d.exif?.model)

    /** "ISO 100 · 26 mm · ƒ1.8 · 1/125 s · −0.7 ev · Flash off". 35 mm equivalent preferred when known. */
    fun exposureLine(d: AssetDetail): String? {
        val e = d.exif ?: return null
        val focal = ExifFormat.focal(e.focalLength35mm)?.let { "$it (35 mm eq.)" } ?: ExifFormat.focal(e.focalLength)
        val flash = e.flash?.let { if (it) "Flash on" else "Flash off" }
        return listOfNotNull(ExifFormat.iso(e.iso), focal, ExifFormat.aperture(e.aperture), ExifFormat.exposure(e.exposure), ExifFormat.bias(e.exposureBias), flash)
            .joinToString("  ·  ").ifBlank { null }
    }

    /** "HEIC · 12.2 MP · 4032 × 3024 · 2.1 MB" (each part only when known). */
    fun fileLine(d: AssetDetail): String? {
        val mp = if (d.width > 0 && d.height > 0) String.format(Locale.US, "%.1f MP", d.width.toLong() * d.height / 1_000_000.0) else null
        val res = if (d.width > 0 && d.height > 0) "${d.width} × ${d.height}" else null
        return listOfNotNull(ExifFormat.format(d), mp.takeIf { d.mediaType == "image" }, res, d.fileSize?.let { Formats.bytes(it) })
            .joinToString("  ·  ").ifBlank { null }
    }

    fun duration(d: AssetDetail): String? = d.durationS?.takeIf { it > 0 }?.let { s ->
        val total = Math.round(s)
        if (total >= 3600) String.format(Locale.US, "%d:%02d:%02d", total / 3600, (total % 3600) / 60, total % 60)
        else String.format(Locale.US, "%d:%02d", total / 60, total % 60)
    }

    /** "Synthville, Synth Region, Synthland" from the hub's offline place (§3a); null without one. */
    fun place(d: AssetDetail): String? {
        val p = d.place ?: return null
        return listOfNotNull(p.name, p.admin1?.takeIf { it != p.name }, p.country ?: p.countryCode).joinToString(", ")
    }

    fun coordinates(d: AssetDetail): String? = d.location?.let { String.format(Locale.US, "%.5f, %.5f", it.lat, it.lon) }

    /** Badges: known subtypes, in Apple's order; unknown subtypes are ignored (§3a). */
    fun badges(d: AssetDetail): List<String> {
        val known = SUBTYPE_LABELS.filterKeys { it in d.subtypes }.values.toMutableList()
        if (d.hasAdjustments == true) known += "Edited"
        if (d.representsBurst == true || d.burstId != null) known += "Burst"
        if (d.sourceType == "cloud_shared") known += "Shared album"
        return known
    }

    /** The asset's albums, using local titles; ids unknown to the phone are not shown. */
    fun albums(d: AssetDetail, known: List<AlbumEntity>): List<AlbumEntity> {
        val byId = known.associateBy { it.id }
        return d.albumIds.mapNotNull { byId[it] }.filter { it.kind != "smart" }
    }
}

/**
 * Info panel: date, camera and exposure, file data, place (offline, from the hub), albums and media badges.
 * Shown as a bottom sheet when folded and as a side panel unfolded (see the viewer). Offline it shows the copy saved
 * on the phone, labelled. Nothing is fetched or shown while visibility is blocked.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AssetInfoPanel(
    id: String,
    photos: PhotosRepository,
    modifier: Modifier = Modifier,
    onOpenAlbum: ((AlbumEntity) -> Unit)? = null,
) {
    val context = LocalContext.current
    var result by remember(id) { mutableStateOf<Result<AssetInfo>?>(null) }
    var albums by remember(id) { mutableStateOf<List<AlbumEntity>>(emptyList()) }
    LaunchedEffect(id) {
        val r = runCatching { photos.info(id) }
        result = r
        r.getOrNull()?.let { albums = InfoFormat.albums(it.detail, photos.albumsByIds(it.detail.albumIds)) }
    }
    Column(
        modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 32.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        val r = result
        when {
            r == null -> Row(Modifier.fillMaxWidth().padding(24.dp), horizontalArrangement = Arrangement.Center) { CircularProgressIndicator() }
            r.isFailure -> Text(
                when (r.exceptionOrNull()) {
                    is VisibilityExpiredException -> "Details are hidden until your Mac confirms which photos are visible."
                    else -> "Details are unavailable: the hub can't be reached and nothing is saved on this phone yet."
                },
                style = MaterialTheme.typography.bodyMedium,
            )
            else -> {
                val info = r.getOrThrow()
                val d = info.detail
                val (day, time) = InfoFormat.dateLines(d.createdAt)
                Column {
                    Text(day, style = MaterialTheme.typography.titleLarge, modifier = Modifier.semantics { heading() })
                    Text(
                        listOfNotNull(time, InfoFormat.duration(d)).joinToString("  ·  "),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (info.offline) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Outlined.CloudOff, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.size(6.dp))
                        Text(
                            "Saved on this phone · ${Formats.relative(info.fetchedAtMs)}",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                val badges = InfoFormat.badges(d)
                if (badges.isNotEmpty()) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        badges.forEach { b ->
                            Surface(shape = MaterialTheme.shapes.small, color = MaterialTheme.colorScheme.secondaryContainer) {
                                Text(b, style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp))
                            }
                        }
                    }
                }
                InfoCard(Icons.Outlined.CameraAlt, InfoFormat.camera(d) ?: "Camera not recorded") {
                    d.exif?.lens?.let { InfoText(it) }
                    InfoFormat.exposureLine(d)?.let { InfoText(it) }
                }
                InfoCard(Icons.Outlined.Description, d.filename ?: "File details not reported yet") {
                    InfoFormat.fileLine(d)?.let { InfoText(it) }
                    if (d.hasAdjustments == true) InfoText("Edited in Apple Photos; the original is kept", icon = Icons.Outlined.Edit)
                }
                val place = InfoFormat.place(d)
                val loc = d.location
                InfoCard(Icons.Outlined.Place, place ?: if (loc != null) "Location recorded" else "No location") {
                    InfoFormat.coordinates(d)?.let { InfoText(it) }
                    if (place != null) InfoText("Place name from the offline GeoNames data on your hub (CC BY 4.0)")
                    if (loc != null) {
                        OutlinedButton(onClick = { openInMaps(context, loc.lat, loc.lon) }) {
                            Icon(Icons.Outlined.Map, contentDescription = null)
                            Text("  Open in maps")
                        }
                    }
                }
                if (albums.isNotEmpty()) {
                    InfoCard(Icons.Outlined.PhotoAlbum, if (albums.size == 1) "In 1 album" else "In ${albums.size} albums") {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            albums.forEach { a ->
                                AssistChip(
                                    onClick = { onOpenAlbum?.invoke(a) },
                                    enabled = onOpenAlbum != null,
                                    label = { Text(a.title) },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun InfoCard(icon: ImageVector, title: String, content: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        HorizontalDivider()
        Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.size(10.dp))
            Text(title, style = MaterialTheme.typography.titleSmall)
        }
        Column(Modifier.padding(start = 30.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) { content() }
    }
}

@Composable
private fun InfoText(text: String, icon: ImageVector? = null) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (icon != null) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(14.dp))
            Spacer(Modifier.size(4.dp))
        }
        Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
