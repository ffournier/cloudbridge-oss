// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.backup

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.cloudbridge.android.core.data.settings.BackupScope
import app.cloudbridge.android.core.designsystem.BackupScopeDialog
import app.cloudbridge.android.core.designsystem.SecureDialogProperties
import app.cloudbridge.android.core.designsystem.Formats
import app.cloudbridge.android.core.sync.BackupWaiting
import app.cloudbridge.android.core.sync.WaitingInputs
import app.cloudbridge.android.core.sync.WaitingReason
import app.cloudbridge.android.core.designsystem.Health
import app.cloudbridge.android.core.designsystem.Metric
import app.cloudbridge.android.core.designsystem.LayoutTokens
import app.cloudbridge.android.core.designsystem.PageHeader
import app.cloudbridge.android.core.designsystem.Panel
import app.cloudbridge.android.core.designsystem.Spacing
import app.cloudbridge.android.core.designsystem.pageMargin
import app.cloudbridge.android.core.designsystem.SectionTitle
import app.cloudbridge.android.core.designsystem.StatusLine
import app.cloudbridge.android.core.sync.MediaAccess
import app.cloudbridge.android.core.sync.MediaPermissions

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun BackupScreen(viewModel: BackupViewModel, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val counts by viewModel.counts.collectAsStateWithLifecycle()
    val active by viewModel.active.collectAsStateWithLifecycle()
    val failed by viewModel.failed.collectAsStateWithLifecycle()
    val prefs by viewModel.prefs.collectAsStateWithLifecycle()
    val hub by viewModel.hub.collectAsStateWithLifecycle()
    val storage by viewModel.storage.collectAsStateWithLifecycle()
    var access by rememberSaveable { mutableStateOf(MediaPermissions.access(context)) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { access = MediaPermissions.access(context) }

    val conditions by viewModel.conditions.collectAsStateWithLifecycle()
    val inventory by viewModel.inventory.collectAsStateWithLifecycle()
    val counting by viewModel.counting.collectAsStateWithLifecycle()
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { viewModel.refreshConditions() }

    var showScope by rememberSaveable { mutableStateOf(false) }
    /** "Not now" on the automatic prompt: don't ask again until the screen is opened again. */
    var scopeDeferred by rememberSaveable { mutableStateOf(false) }
    var showFailed by rememberSaveable { mutableStateOf(false) }
    val openScope = {
        viewModel.loadInventory()
        showScope = true
    }

    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        access = MediaPermissions.access(context)
        // Requirement: turning backup on asks what to include (everything already on the phone is the default).
        if (access != MediaAccess.NONE && (prefs?.enabled != true || prefs?.needsInitialChoice == true)) openScope()
    }
    // Backup on but never asked (e.g. enabled from Settings, or upgraded from 0.2.0): ask now.
    LaunchedEffect(prefs?.needsInitialChoice, access) {
        if (prefs?.needsInitialChoice == true && access != MediaAccess.NONE && !scopeDeferred && !showScope) openScope()
    }
    val requestAll = {
        val perms = MediaPermissions.required().toMutableList()
        if (Build.VERSION.SDK_INT >= 33) perms += Manifest.permission.POST_NOTIFICATIONS
        permissionLauncher.launch(perms.toTypedArray())
    }

    Box(modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        Column(
            Modifier.widthIn(max = LayoutTokens.readableWidth).fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(horizontal = pageMargin(), vertical = Spacing.xl),
            verticalArrangement = Arrangement.spacedBy(Spacing.m),
        ) {
            PageHeader("Camera backup", supporting = "Photos and videos from this phone, saved to Apple Photos through your hub.")
            val p = prefs ?: return@Column

            if (!p.enabled || access == MediaAccess.NONE) {
                Panel {
                    Text("Send the photos and videos on this phone to Apple Photos, through your hub.", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "CloudBridge reads your Camera folder and uploads each item to the hub on your network. The Mac then imports it into Photos. " +
                            "Nothing on this phone is ever deleted or changed. When you turn it on you choose whether everything already on the phone is included; new photos and videos are then backed up automatically.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        "Android will ask for access to photos and videos, location data in photos (so the copy keeps where it was taken), and notifications (to show upload progress).",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Button(onClick = requestAll, modifier = Modifier.padding(top = 8.dp)) { Text("Turn on camera backup") }
                }
                return@Column
            }

            if (access == MediaAccess.PARTIAL) {
                Panel {
                    Text("Limited photo access", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "You allowed only selected photos. Only those can be backed up. Choose \"Allow all\" to back up the whole Camera folder.",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    TextButton(onClick = requestAll) { Text("Change access") }
                }
            }

            Panel {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(32.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Metric(Formats.count(counts.queued), "Queued")
                    Metric(Formats.count(counts.uploading), "Uploading")
                    Metric(Formats.count(counts.awaitingImport), "On hub, waiting for Mac")
                    Metric(Formats.count(counts.confirmedTotal), "Backed up to Apple Photos")
                    Metric(Formats.count(counts.failed), "Failed")
                }
                if (counts.pendingTotal > 0) {
                    Text(
                        "${Formats.bytes(counts.bytesRemaining)} left to send",
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
                Text(
                    "In Apple Photos: ${Formats.count(counts.photosConfirmed)} photos, ${Formats.count(counts.videosConfirmed)} videos",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                val reasons = BackupWaiting.reasons(
                    WaitingInputs(
                        access = access,
                        paired = viewModel.isPairedNow(),
                        hubReachable = hub.reachable,
                        prefs = p,
                        device = conditions,
                        counts = counts,
                    ),
                )
                reasons.forEach { reason ->
                    val serious = reason != WaitingReason.WAITING_FOR_MAC && reason != WaitingReason.PARTIAL_MEDIA_ACCESS
                    Text(
                        reason.message,
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (serious) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
                if (reasons.isEmpty() && counts.pendingTotal > 0 && active == null) {
                    Text(
                        "Queued: Android starts the upload shortly (it may wait for its own battery limits).",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
                active?.let { item ->
                    val fraction = if (item.sizeBytes > 0) item.receivedBytes.toFloat() / item.sizeBytes else 0f
                    Text(
                        "Uploading: ${Formats.bytes(item.receivedBytes)} of ${Formats.bytes(item.sizeBytes)}",
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(top = 12.dp),
                    )
                    LinearProgressIndicator(progress = { fraction.coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                }
                Text(
                    counts.lastConfirmedAtMs?.let { "Last confirmed in Apple Photos: ${Formats.relative(it)}" } ?: "Nothing confirmed in Apple Photos yet",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp),
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 8.dp)) {
                    OutlinedButton(onClick = { viewModel.backUpNow() }) { Text("Back up now") }
                    if (counts.failed > 0) {
                        OutlinedButton(onClick = { showFailed = true }) { Text("Review failed") }
                        Button(onClick = { viewModel.retryAll() }) { Text("Retry failed") }
                    }
                }
            }

            SectionTitle("What is backed up")
            Panel {
                val scope = p.scope
                Text(
                    when (scope) {
                        BackupScope.Everything -> "Everything already on this phone, plus every new photo and video"
                        BackupScope.OnlyNew -> "Only photos and videos added since you turned backup on"
                        is BackupScope.FromDate -> "Everything added since ${Formats.dateTime(scope.fromEpochMs)}, plus every new photo and video"
                        null -> "Not chosen yet: only new photos and videos are sent until you choose"
                    },
                    style = MaterialTheme.typography.bodyLarge,
                )
                if (scope != BackupScope.Everything) {
                    Button(onClick = openScope, modifier = Modifier.padding(top = 8.dp)) { Text("Back up existing photos") }
                } else {
                    OutlinedButton(onClick = openScope, modifier = Modifier.padding(top = 8.dp)) { Text("Change") }
                }
            }

            SectionTitle("Hub and Mac")
            Panel {
                val s = hub.status
                StatusLine(
                    "Hub",
                    when (hub.reachable) { true -> "Reachable"; false -> "Unreachable"; null -> "Checking…" },
                    when (hub.reachable) { true -> Health.GOOD; false -> Health.BAD; null -> Health.UNKNOWN },
                )
                StatusLine(
                    "Mac connector",
                    when { s == null -> "Unknown"; s.connector.online -> "Online"; else -> "Offline (uploads wait on the hub)" },
                    when { s == null -> Health.UNKNOWN; s.connector.online -> Health.GOOD; else -> Health.WARN },
                )
                if (s != null) {
                    StatusLine("Hub backup queue", "${Formats.bytes(s.storage.backupQueueBytes)} of ${Formats.bytes(s.storage.backupQueueLimit)}", Health.UNKNOWN)
                }
                StatusLine("iCloud", "Not verifiable from here", Health.UNKNOWN)
                Text(
                    "\"In Apple Photos\" means the Mac imported the item and found it again in the library. Whether iCloud has finished uploading it cannot be checked from this phone.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            SectionTitle("This phone")
            Panel {
                val st = storage
                StatusLine("Network", if (p.wifiOnly) "Wi-Fi only" else "Wi-Fi or mobile data", Health.UNKNOWN)
                StatusLine("Charging", if (p.chargingOnly) "Only while charging" else "Any time", Health.UNKNOWN)
                StatusLine("Videos", if (p.sources.videos) "Included" else "Not included", Health.UNKNOWN)
                StatusLine("CloudBridge cache", st?.let { Formats.bytes(it.cacheBytes) } ?: "…", Health.UNKNOWN)
                StatusLine("Free space", st?.let { Formats.bytes(it.freeBytes) } ?: "…", Health.UNKNOWN)
            }

            SectionTitle("About background backup")
            Panel {
                Text(
                    "Android starts backups when new photos appear and also checks every 15 minutes, within the limits it sets. " +
                        "Android and Samsung battery management can delay this, sometimes for hours, so backup is not instant. " +
                        "To make it more reliable, set CloudBridge's battery usage to \"Unrestricted\" in system settings.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                TextButton(onClick = { openBatterySettings(context) }) { Text("Open battery settings") }
            }
        }
    }

    if (showScope) {
        BackupScopeDialog(
            inventory = inventory?.toSummary(),
            counting = counting,
            onAnswer = { answer ->
                viewModel.chooseScope(answer)
                showScope = false
            },
            onDismiss = {
                showScope = false
                scopeDeferred = true
            },
        )
    }

    if (showFailed) {
        AlertDialog(
            properties = SecureDialogProperties,
            onDismissRequest = { showFailed = false },
            title = { Text("Failed items") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    failed.take(50).forEach { item ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(item.displayName, style = MaterialTheme.typography.bodyMedium)
                                Text(item.error ?: "Unknown error", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                            }
                            TextButton(onClick = { viewModel.retry(item.id) }) { Text("Retry") }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showFailed = false }) { Text("Close") } },
        )
    }
}

private fun openBatterySettings(context: Context) {
    val intents = listOf(
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.fromParts("package", context.packageName, null)),
        Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
    )
    for (i in intents) {
        try {
            context.startActivity(i)
            return
        } catch (_: ActivityNotFoundException) {
        }
    }
}
