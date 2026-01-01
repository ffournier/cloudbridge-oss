// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.photos

import android.content.ClipData
import android.content.Context
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import app.cloudbridge.android.core.data.photos.BatchShare
import app.cloudbridge.android.core.data.photos.MediaLoad
import app.cloudbridge.android.core.data.photos.MediaRepository
import app.cloudbridge.android.core.data.photos.PhotosRepository
import app.cloudbridge.android.core.data.photos.ShareItem
import app.cloudbridge.android.core.data.photos.ShareVariant
import app.cloudbridge.android.core.designsystem.Formats
import app.cloudbridge.android.core.designsystem.SecureDialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.io.File

// Dialog and sheet windows are separate windows: `FLAG_SECURE` on the activity doesn't cover them. Every dialog and
// sheet uses SecureDialogProperties / SecureSheetProperties (core/designsystem SecureWindows.kt; SecureWindowsInvariantTest).

/** Options chosen in the Share dialog. */
data class ShareOptions(val variant: ShareVariant = ShareVariant.AS_SHOWN, val removeLocation: Boolean = true)

/**
 * "Share as shown" (with Apple Photos edits) or "Share original", and "Remove location" (on by default: stripped on
 * the phone before the file leaves the app).
 */
@Composable
internal fun ShareOptionsDialog(count: Int, onDismiss: () -> Unit, onShare: (ShareOptions) -> Unit) {
    var variant by rememberSaveable { mutableStateOf(ShareVariant.AS_SHOWN) }
    var removeLocation by rememberSaveable { mutableStateOf(true) }
    AlertDialog(
        onDismissRequest = onDismiss,
        properties = SecureDialogProperties,
        title = { Text(if (count == 1) "Share" else "Share $count items") },
        text = {
            Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                ShareChoice("As shown", "Includes edits made in Apple Photos", variant == ShareVariant.AS_SHOWN) { variant = ShareVariant.AS_SHOWN }
                ShareChoice("Original", "The unedited original file", variant == ShareVariant.ORIGINAL) { variant = ShareVariant.ORIGINAL }
                Row(
                    Modifier.fillMaxWidth().clickable(role = Role.Switch) { removeLocation = !removeLocation }.padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("Remove location", style = MaterialTheme.typography.bodyLarge)
                        Text(
                            "GPS and place data are removed on this phone. HEIC photos are sent as JPEG.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(checked = removeLocation, onCheckedChange = null)
                }
            }
        },
        confirmButton = { TextButton(onClick = { onShare(ShareOptions(variant, removeLocation)) }) { Text("Share") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun ShareChoice(title: String, body: String, selected: Boolean, onSelect: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().selectable(selected = selected, onClick = onSelect, role = Role.RadioButton).padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null)
        Column(Modifier.padding(start = 12.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(body, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** Share intent for staged files (only the share cache is exposed, through the FileProvider, to the chosen app). */
internal fun shareIntent(context: Context, files: List<File>): Intent {
    val authority = context.packageName + ".fileprovider"
    val uris = files.map { FileProvider.getUriForFile(context, authority, it) }
    val types = uris.map { context.contentResolver.getType(it) ?: "application/octet-stream" }
    val type = when {
        types.distinct().size == 1 -> types.first()
        types.all { it.startsWith("image/") } -> "image/*"
        types.all { it.startsWith("video/") } -> "video/*"
        else -> "*/*"
    }
    val send = if (uris.size == 1) {
        Intent(Intent.ACTION_SEND).apply { putExtra(Intent.EXTRA_STREAM, uris.first()) }
    } else {
        Intent(Intent.ACTION_SEND_MULTIPLE).apply { putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris)) }
    }
    send.type = type
    send.clipData = ClipData.newUri(context.contentResolver, "CloudBridge", uris.first()).apply {
        uris.drop(1).forEach { addItem(ClipData.Item(it)) }
    }
    send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    return Intent.createChooser(send, null)
}

/** Progress text of a staging step. */
internal fun MediaLoad.describe(): String = when (this) {
    is MediaLoad.Requesting -> "Contacting the hub…"
    is MediaLoad.WaitingForMac -> "The hub is fetching the file from the Mac…"
    is MediaLoad.Downloading -> "Downloading ${Formats.bytes(bytes)}" + (total?.let { " of ${Formats.bytes(it)}" } ?: "")
    is MediaLoad.MacOffline -> "The Mac is offline and the hub has no copy of this file. Try again when the Mac is online."
    is MediaLoad.Unsupported -> "Your Mac connector can't provide this file yet."
    is MediaLoad.Failed -> message
    is MediaLoad.Ready -> "Ready"
}

/**
 * The whole Share flow for one or more assets: options, then staging with progress, then the system share sheet.
 * Staged files are deleted when the user comes back from the share sheet. [onNotice] gets the notes (fallback
 * version, location removed, items left out).
 */
@Composable
internal fun ShareFlow(
    ids: List<String>,
    photos: PhotosRepository,
    media: MediaRepository,
    onFinished: () -> Unit,
    onNotice: (String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var options by remember(ids) { mutableStateOf<ShareOptions?>(null) }
    var status by remember(ids) { mutableStateOf<String?>(null) }
    var progress by remember(ids) { mutableStateOf<Float?>(null) }
    var failed by remember(ids) { mutableStateOf(false) }
    var job by remember(ids) { mutableStateOf<Job?>(null) }
    val chooser = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        scope.launch(Dispatchers.IO) { media.clearShared() }
        onFinished()
    }

    if (options == null) {
        ShareOptionsDialog(ids.size, onDismiss = onFinished) { options = it }
        return
    }
    val chosen = options!!
    LaunchedEffect(ids, chosen) {
        job = scope.launch {
            // Filenames come from the detail; an id is used when the hub can't say.
            val items = ids.map { id -> ShareItem(id, runCatching { photos.detail(id).filename }.getOrNull() ?: id) }
            if (items.size == 1) {
                media.share(items[0].id, items[0].filename, chosen.variant, chosen.removeLocation).collect { s ->
                    status = s.describe()
                    progress = (s as? MediaLoad.Downloading)?.let { d -> d.total?.takeIf { it > 0 }?.let { d.bytes.toFloat() / it } }
                    when (s) {
                        is MediaLoad.Ready -> {
                            s.note?.let(onNotice)
                            s.file?.let { chooser.launch(shareIntent(context, listOf(it))) } ?: onFinished()
                        }
                        is MediaLoad.Failed, is MediaLoad.MacOffline, is MediaLoad.Unsupported -> failed = true
                        else -> Unit
                    }
                }
            } else {
                media.shareMany(items, chosen.variant, chosen.removeLocation).collect { b ->
                    when (b) {
                        is BatchShare.Progress -> {
                            status = "Preparing ${b.index + 1} of ${b.total}: ${b.state.describe()}"
                            progress = (b.index.toFloat() / b.total)
                        }
                        is BatchShare.Done -> {
                            val left = if (b.failed > 0) "${b.failed} item(s) couldn't be prepared and were left out." else null
                            listOfNotNull(left, b.notes.distinct().joinToString(" ").ifEmpty { null }).joinToString(" ").ifEmpty { null }?.let(onNotice)
                            if (b.files.isEmpty()) { status = left ?: "Nothing could be prepared."; failed = true }
                            else chooser.launch(shareIntent(context, b.files))
                        }
                    }
                }
            }
        }
    }
    AlertDialog(
        onDismissRequest = { job?.cancel(); scope.launch(Dispatchers.IO) { media.clearShared() }; onFinished() },
        properties = SecureDialogProperties,
        title = { Text(if (ids.size == 1) "Preparing to share" else "Preparing ${ids.size} items") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(status ?: "Contacting the hub…")
                if (!failed) {
                    val p = progress
                    if (p != null) LinearProgressIndicator(progress = { p }, modifier = Modifier.fillMaxWidth())
                    else LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { job?.cancel(); scope.launch(Dispatchers.IO) { media.clearShared() }; onFinished() }) {
                Text(if (failed) "Close" else "Cancel")
            }
        },
    )
}
