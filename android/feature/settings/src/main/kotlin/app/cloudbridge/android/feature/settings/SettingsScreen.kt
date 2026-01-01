// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.RadioButton
import app.cloudbridge.android.core.data.visibility.VisibilityDisclosure
import app.cloudbridge.android.core.data.visibility.VisibilityPolicy
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import app.cloudbridge.android.core.data.settings.AppPreferences
import app.cloudbridge.android.core.designsystem.BackupScopeDialog
import app.cloudbridge.android.core.designsystem.SecureDialogProperties
import app.cloudbridge.android.core.designsystem.Formats
import app.cloudbridge.android.core.designsystem.InventorySummary
import app.cloudbridge.android.core.designsystem.LayoutTokens
import app.cloudbridge.android.core.designsystem.PageHeader
import app.cloudbridge.android.core.designsystem.Panel
import app.cloudbridge.android.core.designsystem.Spacing
import app.cloudbridge.android.core.designsystem.pageMargin
import app.cloudbridge.android.core.designsystem.SectionTitle

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    viewModel: SettingsViewModel,
    appVersion: String,
    canUseAppLock: Boolean,
    onRepair: () -> Unit,
    /** Step-up signature (BiometricPrompt + Keystore key), required before relaxing the visibility policy. */
    signer: StepUpSigner,
    modifier: Modifier = Modifier,
) {
    val visibility by viewModel.visibility.collectAsStateWithLifecycle()
    val policyUi by viewModel.policyUi.collectAsStateWithLifecycle()
    val inventory by viewModel.inventory.collectAsStateWithLifecycle()
    val counting by viewModel.counting.collectAsStateWithLifecycle()
    var showBackupScope by rememberSaveable { mutableStateOf(false) }
    // Fingerprint/screen lock may have been set up in Android Settings, or the phone re-paired, meanwhile.
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { viewModel.refreshStepUpEnvironment() }
    val consentRequest by viewModel.consentRequest.collectAsStateWithLifecycle()
    val policyMessage by viewModel.policyMessage.collectAsStateWithLifecycle()
    val policyBusy by viewModel.policyBusy.collectAsStateWithLifecycle()
    val creds by viewModel.credentials.collectAsStateWithLifecycle()
    val hubPath by viewModel.hubPath.collectAsStateWithLifecycle()
    val backup by viewModel.backup.collectAsStateWithLifecycle()
    val app by viewModel.app.collectAsStateWithLifecycle()
    var confirmUnpair by rememberSaveable { mutableStateOf(false) }
    var showLicences by rememberSaveable { mutableStateOf(false) }
    var newFolder by rememberSaveable { mutableStateOf("") }
    var folderError by rememberSaveable { mutableStateOf(false) }

    if (showLicences) {
        OpenSourceLicencesScreen(onBack = { showLicences = false }, modifier = modifier)
        return
    }

    Box(modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        Column(
            Modifier.widthIn(max = LayoutTokens.readableWidth).fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(horizontal = pageMargin(), vertical = Spacing.xl),
            verticalArrangement = Arrangement.spacedBy(Spacing.s),
        ) {
            PageHeader("Settings")

            SectionTitle("Hub connection")
            Panel {
                val c = creds
                if (c == null) {
                    Text("Not paired")
                } else {
                    KeyValue("Address", "${c.host}:${c.port}")
                    KeyValue("Network path", hubPath.label)
                    KeyValue("Device ID", c.clientId)
                    KeyValue("Paired", Formats.dateTime(c.pairedAtEpochMs))
                    Text("Pinned CA (SHA-256)", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(c.caFingerprint.chunked(4).joinToString(" "), fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 8.dp)) {
                    OutlinedButton(onClick = onRepair) { Text("Pair again") }
                    if (c != null) TextButton(onClick = { confirmUnpair = true }) { Text("Unpair this phone", color = MaterialTheme.colorScheme.error) }
                }
            }

            SectionTitle("Privacy")
            Panel {
                Text("Hidden photo protection", style = MaterialTheme.typography.titleMedium)
                Text(
                    VisibilityDisclosure.TEXT,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Column(Modifier.selectableGroup().padding(top = 8.dp)) {
                    policyUi.options.forEach { option ->
                        val p = option.policy
                        val selected = policyUi.current == p
                        val enabled = !policyBusy && option.enabled
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .selectable(
                                    selected = selected,
                                    enabled = enabled,
                                    role = Role.RadioButton,
                                    onClick = { viewModel.selectPolicy(p, signer) },
                                ),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(selected = selected, onClick = null, enabled = enabled)
                            Text(
                                "  ${p.label} (${p.windowLabel})",
                                style = MaterialTheme.typography.bodyLarge,
                                color = if (option.enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        option.unavailable?.let { why ->
                            Text(
                                why.message,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(start = 48.dp, bottom = 4.dp),
                            )
                            if (why.offersRepair) {
                                TextButton(onClick = onRepair, modifier = Modifier.padding(start = 40.dp)) { Text("Pair again") }
                            }
                        }
                    }
                }
                if (creds != null) {
                    Text(
                        policyUi.keyLine,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
                Text(
                    "Strict can always be chosen. Choosing a longer window asks for your fingerprint or screen lock, and the hub checks this phone's confirmation key. Extended also asks you to accept the risk.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                KeyValue(
                    "Last visibility verification",
                    if (!visibility.loaded) "…" else visibility.lastVerifiedAtMs?.let { Formats.dateTime(it) } ?: "never",
                )
                if (visibility.loaded && visibility.expired) {
                    Text(
                        if (visibility.reverifying) "Re-verifying with your Mac… Photos come back after the next check; camera backup keeps working."
                        else "Visibility can't be verified — reconnect your Mac. Photos stay hidden in this app until then; camera backup keeps working.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                policyMessage?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
            }

            val b = backup
            if (b != null) {
                SectionTitle("Camera backup")
                Panel {
                    ToggleRow("Back up automatically", b.enabled) { on ->
                        if (on && viewModel.needsScopeChoice()) {
                            viewModel.loadInventory()
                            showBackupScope = true
                        } else {
                            viewModel.setBackupEnabled(on)
                        }
                    }
                    ToggleRow("Camera (DCIM/Camera)", b.sources.camera) { viewModel.setSources(b.sources.copy(camera = it)) }
                    ToggleRow("Screenshots", b.sources.screenshots) { viewModel.setSources(b.sources.copy(screenshots = it)) }
                    ToggleRow("Downloads", b.sources.downloads) { viewModel.setSources(b.sources.copy(downloads = it)) }
                    ToggleRow("WhatsApp images and videos", b.sources.whatsApp) { viewModel.setSources(b.sources.copy(whatsApp = it)) }
                    ToggleRow("Include videos", b.sources.videos) { viewModel.setSources(b.sources.copy(videos = it)) }
                    ToggleRow("Wi-Fi only", b.wifiOnly) { viewModel.setWifiOnly(it) }
                    ToggleRow("Only while charging", b.chargingOnly) { viewModel.setChargingOnly(it) }

                    Text("Other folders", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 12.dp))
                    b.sources.customFolders.sorted().forEach { folder ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(folder, modifier = Modifier.weight(1f), fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                            IconButton(onClick = { viewModel.removeCustomFolder(folder) }) {
                                Icon(Icons.Outlined.Close, contentDescription = "Remove $folder")
                            }
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = newFolder,
                            onValueChange = { newFolder = it; folderError = false },
                            label = { Text("e.g. Pictures/Instagram") },
                            singleLine = true,
                            isError = folderError,
                            modifier = Modifier.weight(1f),
                        )
                        Button(onClick = {
                            if (viewModel.addCustomFolder(newFolder)) newFolder = "" else folderError = true
                        }) { Text("Add") }
                    }
                }
            }

            val a = app
            if (a != null) {
                SectionTitle("Photo cache on this phone")
                Panel {
                    Text("Thumbnails are kept for offline browsing up to this size.", style = MaterialTheme.typography.bodyMedium)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        AppPreferences.CACHE_CHOICES_GB.forEach { gb ->
                            FilterChip(selected = a.cacheSizeGb == gb, onClick = { viewModel.setCacheSize(gb) }, label = { Text("$gb GB") })
                        }
                    }
                    TextButton(onClick = { viewModel.clearCache() }) { Text("Clear cached thumbnails and previews") }
                }

                SectionTitle("App lock")
                Panel {
                    if (!canUseAppLock) {
                        Text(
                            "Set up a screen lock or fingerprint on this phone to use app lock.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    ToggleRow("Require fingerprint or screen lock", a.appLockEnabled, enabled = canUseAppLock || a.appLockEnabled) {
                        viewModel.setAppLock(it)
                    }
                    Text("Lock again after", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 8.dp))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        AppPreferences.LOCK_TIMEOUT_CHOICES_S.forEach { s ->
                            FilterChip(
                                selected = a.appLockTimeoutSeconds == s,
                                enabled = a.appLockEnabled,
                                onClick = { viewModel.setLockTimeout(s) },
                                label = { Text(if (s == 0) "Immediately" else if (s < 60) "$s s" else "${s / 60} min") },
                            )
                        }
                    }
                }
            }

            SectionTitle("About")
            Panel {
                KeyValue("Version", appVersion)
                Text(
                    "CloudBridge talks only to your own hub on your network. It uses Apple data only through the Mac connector you run, and never asks for your Apple Account password. " +
                        "Passwords (iCloud Keychain) and Find My have no public interface and are not supported.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                TextButton(onClick = { showLicences = true }) { Text("Open-source licences") }
            }
        }
    }

    if (confirmUnpair) {
        AlertDialog(
            properties = SecureDialogProperties,
            onDismissRequest = { confirmUnpair = false },
            title = { Text("Unpair this phone?") },
            text = {
                Text(
                    "This deletes the hub token, cached thumbnails and the backup queue from this phone, and stops backup. " +
                        "Photos on the phone and in Apple Photos are not touched. To also revoke the token on the hub, run cloudbridge-hub revoke on the hub host.",
                )
            },
            confirmButton = {
                TextButton(onClick = { confirmUnpair = false; viewModel.unpair() }) { Text("Unpair", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirmUnpair = false }) { Text("Cancel") } },
        )
    }

    if (showBackupScope) {
        BackupScopeDialog(
            inventory = inventory?.let { InventorySummary(it.photos, it.videos, it.bytes) },
            counting = counting,
            onAnswer = { answer ->
                viewModel.chooseBackupScope(answer)
                showBackupScope = false
            },
            onDismiss = { showBackupScope = false },
        )
    }

    consentRequest?.let { request ->
        AlertDialog(
            properties = SecureDialogProperties,
            onDismissRequest = { request.complete(false) },
            title = { Text("Use Extended protection?") },
            text = {
                Text(
                    "With Extended, a photo you hide on your iPhone, iPad or another Mac can stay visible in CloudBridge " +
                        "for up to 7 days if your Mac doesn't receive the change, for example while it is asleep, offline " +
                        "or disconnected. Anyone using this unlocked phone during that time could see it. Strict (15 min) " +
                        "is the safest choice.",
                )
            },
            confirmButton = {
                TextButton(onClick = { request.complete(true) }) {
                    Text("I understand, use Extended", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = { request.complete(false) }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun KeyValue(key: String, value: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
        Text(key, modifier = Modifier.weight(0.35f), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, modifier = Modifier.weight(0.65f), style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun ToggleRow(label: String, checked: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
        Switch(checked = checked, onCheckedChange = null, enabled = enabled)
    }
}
