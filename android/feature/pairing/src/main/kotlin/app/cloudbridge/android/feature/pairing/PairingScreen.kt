// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.pairing

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.QrCodeScanner
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.cloudbridge.android.core.designsystem.MessageState
import app.cloudbridge.android.core.designsystem.SecureDialogProperties
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Switch
import androidx.compose.ui.semantics.Role
import app.cloudbridge.android.core.network.HostScope
import app.cloudbridge.android.core.network.PairingUriParser
import app.cloudbridge.android.core.security.SecureScreen

@Composable
fun PairingScreen(viewModel: PairingViewModel, onPaired: () -> Unit, modifier: Modifier = Modifier) {
    SecureScreen()
    val state by viewModel.state.collectAsStateWithLifecycle()
    LaunchedEffect(state.paired) { if (state.paired) onPaired() }

    var manual by rememberSaveable { mutableStateOf(false) }

    Box(modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.TopCenter) {
        Column(
            Modifier.widthIn(max = 560.dp).fillMaxWidth().verticalScroll(rememberScrollState()).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text("Connect to your hub", style = MaterialTheme.typography.displaySmall)
            Text(
                "On the hub host, run cloudbridge-hub pair --role device and scan the code it prints. " +
                    "The code works once and expires after two minutes.",
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                SegmentedButton(selected = !manual, onClick = { manual = false }, shape = SegmentedButtonDefaults.itemShape(0, 2)) {
                    Text("Scan QR")
                }
                SegmentedButton(selected = manual, onClick = { manual = true }, shape = SegmentedButtonDefaults.itemShape(1, 2)) {
                    Text("Enter manually")
                }
            }
            if (state.busy) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    CircularProgressIndicator()
                    Text("Verifying the hub certificate and pairing…")
                }
            } else if (manual) {
                ManualForm(onSubmit = viewModel::onManual)
            } else {
                ScanPane(onScanned = viewModel::onScanned)
            }
        }
    }

    state.pending?.let { info ->
        var typed by rememberSaveable(info.caFingerprint) { mutableStateOf("") }
        val isPublic = info.scope == HostScope.PUBLIC
        val suffixOk = info.suffixMatches(typed)
        // One submission only: the button is disabled and the IME action ignored while pairing is in flight.
        val canSubmit = !state.busy && PairingGate.canPair(info, typed, state.allowPublicHost)
        AlertDialog(
            properties = SecureDialogProperties,
            onDismissRequest = viewModel::cancelPending,
            title = { Text("Pair with this hub?") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Hub address", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(
                        if (info.host.contains(':')) "[${info.host}]:${info.port}" else "${info.host}:${info.port}",
                        style = MaterialTheme.typography.headlineSmall,
                        fontFamily = FontFamily.Monospace,
                    )
                    if (isPublic) {
                        Text(
                            "This address is not on a private network. A CloudBridge hub should only be reachable on your LAN " +
                                "or through Twingate. Someone may be trying to make this phone pair with their server.",
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Row(
                            Modifier.fillMaxWidth().toggleable(
                                value = state.allowPublicHost,
                                enabled = !state.busy,
                                role = Role.Switch,
                                onValueChange = viewModel::setAllowPublicHost,
                            ),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("Advanced: pair with this address anyway", modifier = Modifier.weight(1f), color = MaterialTheme.colorScheme.error)
                            Switch(checked = state.allowPublicHost, onCheckedChange = null)
                        }
                    }
                    Text(
                        "Type the last 8 characters of the CA fingerprint printed by cloudbridge-hub pair on the hub host.",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    OutlinedTextField(
                        value = typed,
                        onValueChange = { typed = it.take(12) },
                        label = { Text("Last 8 fingerprint characters") },
                        singleLine = true,
                        enabled = !state.busy,
                        isError = typed.length >= 8 && !suffixOk,
                        supportingText = { if (typed.length >= 8 && !suffixOk) Text("Does not match the code. Do not pair.") },
                        textStyle = MaterialTheme.typography.bodyLarge.copy(fontFamily = FontFamily.Monospace),
                        keyboardOptions = KeyboardOptions(
                            autoCorrectEnabled = false,
                            capitalization = KeyboardCapitalization.None,
                            imeAction = ImeAction.Done,
                        ),
                        keyboardActions = KeyboardActions(onDone = { if (canSubmit) viewModel.confirm(typed) }),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (state.busy) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                            Text("Pairing…", style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                    Text(
                        "The app will trust only this certificate authority for the hub.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            confirmButton = {
                Button(
                    enabled = canSubmit,
                    onClick = { viewModel.confirm(typed) },
                ) { Text(if (state.busy) "Pairing…" else "Pair") }
            },
            dismissButton = { TextButton(enabled = !state.busy, onClick = viewModel::cancelPending) { Text("Cancel") } },
        )
    }

    state.error?.let { msg ->
        AlertDialog(
            properties = SecureDialogProperties,
            onDismissRequest = viewModel::dismissError,
            title = { Text("Pairing did not complete") },
            text = { Text(msg) },
            confirmButton = { TextButton(onClick = viewModel::dismissError) { Text("OK") } },
        )
    }
}

@Composable
private fun ScanPane(onScanned: (String) -> Unit) {
    val context = LocalContext.current
    var granted by rememberSaveable {
        mutableStateOf(ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
    }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted = it }
    if (granted) {
        QrScanner(
            onResult = onScanned,
            modifier = Modifier.fillMaxWidth().aspectRatio(1f).clip(MaterialTheme.shapes.large),
        )
        Text(
            "Frames are decoded on the phone and never stored.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    } else {
        MessageState(
            icon = Icons.Outlined.QrCodeScanner,
            title = "Camera needed to scan",
            body = "CloudBridge uses the camera only to read the pairing QR code. You can also enter the code by hand.",
        ) {
            Button(onClick = { launcher.launch(Manifest.permission.CAMERA) }) { Text("Allow camera") }
        }
    }
}

@Composable
private fun ManualForm(onSubmit: (String, String, String, String, String) -> Unit) {
    var link by rememberSaveable { mutableStateOf("") }
    // No built-in hub address (every self-hosted hub states its own; the QR code or link carries it).
    var host by rememberSaveable { mutableStateOf("") }
    var port by rememberSaveable { mutableStateOf(PairingUriParser.DEFAULT_PORT.toString()) }
    var code by rememberSaveable { mutableStateOf("") }
    var ca by rememberSaveable { mutableStateOf("") }

    OutlinedTextField(
        value = link, onValueChange = { link = it.trim() },
        label = { Text("Pairing link (cloudbridge://pair?...)") },
        modifier = Modifier.fillMaxWidth(), singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
    )
    Text("or type each value", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        OutlinedTextField(
            value = host, onValueChange = { host = it.trim() }, label = { Text("Hub address") },
            placeholder = { Text("e.g. 192.168.1.20") },
            modifier = Modifier.weight(2f), singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
        )
        OutlinedTextField(
            value = port, onValueChange = { port = it.filter(Char::isDigit).take(5) }, label = { Text("Port") },
            modifier = Modifier.weight(1f), singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        )
    }
    OutlinedTextField(
        value = code, onValueChange = { code = it.take(14) }, label = { Text("One-time code (10 characters)") },
        modifier = Modifier.fillMaxWidth(), singleLine = true,
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters, autoCorrectEnabled = false),
    )
    OutlinedTextField(
        value = ca, onValueChange = { ca = it.take(100) }, label = { Text("CA fingerprint (64 hex characters)") },
        modifier = Modifier.fillMaxWidth(), minLines = 2,
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
    )
    Spacer(Modifier.height(4.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Button(onClick = { onSubmit(link, host, port, code, ca) }) { Text("Continue") }
        OutlinedButton(onClick = { link = ""; code = ""; ca = "" }) { Text("Clear") }
    }
}
