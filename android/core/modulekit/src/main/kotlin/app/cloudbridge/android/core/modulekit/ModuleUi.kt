// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.modulekit

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Laptop
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.PowerSettingsNew
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import app.cloudbridge.android.core.designsystem.MessageState

/** Pull-to-refresh container shared by the module screens. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ModuleRefreshBox(refreshing: Boolean, onRefresh: () -> Unit, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    PullToRefreshBox(isRefreshing = refreshing, onRefresh = onRefresh, modifier = modifier.fillMaxSize()) { content() }
}

/**
 * Full-screen message for every gate that cannot show data. Scrollable so pull-to-refresh works on it too.
 * Shows a spinner for [ModuleGate.Loading]; nothing for [ModuleGate.Ready].
 */
@Composable
fun ModuleGateMessage(gate: ModuleGate, info: ModuleInfo, onRetry: () -> Unit, modifier: Modifier = Modifier) {
    if (gate is ModuleGate.Loading) {
        Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        return
    }
    val text = ModuleTexts.gate(gate, info) ?: return
    Column(modifier.fillMaxSize().verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally) {
        MessageState(
            icon = iconFor(gate),
            title = text.title,
            body = text.body,
            modifier = Modifier.padding(top = 48.dp),
            action = if (text.retry) ({ FilledTonalButton(onClick = onRetry) { Text("Check again") } }) else null,
        )
    }
}

private fun iconFor(gate: ModuleGate): ImageVector = when (gate) {
    ModuleGate.DisabledOnHub -> Icons.Outlined.PowerSettingsNew
    is ModuleGate.NotOnMac -> if (gate.issue == MacIssue.PERMISSION_DENIED) Icons.Outlined.Lock else Icons.Outlined.Laptop
    is ModuleGate.WaitingFirstSync -> Icons.Outlined.Sync
    is ModuleGate.Failed -> Icons.Outlined.CloudOff
    else -> Icons.Outlined.ErrorOutline
}

/** Thin banner when the data may be behind the Mac (offline or no longer shared). Nothing while live. */
@Composable
fun FreshnessBanner(gate: ModuleGate, modifier: Modifier = Modifier) {
    val ready = gate as? ModuleGate.Ready ?: return
    val text = ModuleTexts.freshness(ready) ?: return
    Surface(
        color = MaterialTheme.colorScheme.secondaryContainer,
        shape = MaterialTheme.shapes.medium,
        modifier = modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
    ) {
        Row(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Icon(Icons.Outlined.CloudOff, contentDescription = null, tint = MaterialTheme.colorScheme.onSecondaryContainer,
                modifier = Modifier.size(18.dp))
            Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSecondaryContainer)
        }
    }
}

/** Shows the controller's one-shot message in [host]. */
@Composable
fun ModuleMessages(message: String?, host: SnackbarHostState, onShown: () -> Unit) {
    LaunchedEffect(message) {
        if (message != null) {
            host.showSnackbar(message)
            onShown()
        }
    }
}

/** `#RRGGBB` from the hub → a Compose color, or [fallback] for anything else. */
fun hubColor(value: String?, fallback: Color): Color {
    if (value == null || value.length != 7 || value[0] != '#') return fallback
    val rgb = value.substring(1).toLongOrNull(16) ?: return fallback
    return Color(0xFF000000 or rgb)
}
