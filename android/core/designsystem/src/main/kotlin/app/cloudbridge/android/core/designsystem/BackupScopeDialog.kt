// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.designsystem

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp

/** Live MediaStore counts for the selected sources; null while counting or without media access. */
data class InventorySummary(val photos: Long, val videos: Long, val bytes: Long)

/** The user's answer. [fromEpochMs] only for [Kind.FROM_DATE]. */
data class BackupScopeAnswer(val kind: Kind, val fromEpochMs: Long = 0) {
    enum class Kind { EVERYTHING, ONLY_NEW, FROM_DATE }
}

/**
 * "What should be backed up?". Shown when backup is turned on and no choice was made
 * yet, and from the "Back up existing photos" action. "Everything" is preselected and recommended.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BackupScopeDialog(
    inventory: InventorySummary?,
    counting: Boolean,
    onAnswer: (BackupScopeAnswer) -> Unit,
    onDismiss: () -> Unit,
    title: String = "What should be backed up?",
) {
    var choice by rememberSaveable { mutableIntStateOf(0) } // 0 everything, 1 only new, 2 from a date
    var pickingDate by rememberSaveable { mutableStateOf(false) }

    if (pickingDate) {
        val state = rememberDatePickerState()
        DatePickerDialog(
            properties = SecureDatePickerDialogProperties,
            onDismissRequest = { pickingDate = false },
            confirmButton = {
                TextButton(
                    enabled = state.selectedDateMillis != null,
                    onClick = { state.selectedDateMillis?.let { onAnswer(BackupScopeAnswer(BackupScopeAnswer.Kind.FROM_DATE, it)) } },
                ) { Text("Back up from this date") }
            },
            dismissButton = { TextButton(onClick = { pickingDate = false }) { Text("Back") } },
        ) { DatePicker(state = state) }
        return
    }

    val everything = when {
        inventory != null -> {
            val parts = buildList {
                add("${Formats.count(inventory.photos)} photos")
                add("${Formats.count(inventory.videos)} videos")
            }
            "Everything already on this phone — ${parts.joinToString(", ")} (~${Formats.bytes(inventory.bytes)})"
        }
        counting -> "Everything already on this phone — counting…"
        else -> "Everything already on this phone"
    }
    val options = listOf(
        everything to "Recommended. Then every new photo and video, automatically.",
        "Only new photos and videos from now" to "Nothing already on the phone is sent.",
        "From a date…" to "Items added on or after the date you pick, then every new one.",
    )

    AlertDialog(
        properties = SecureDialogProperties,
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.selectableGroup()) {
                    options.forEachIndexed { i, (label, detail) ->
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .heightIn(min = MinTouchTarget)
                                .selectable(selected = choice == i, role = Role.RadioButton, onClick = { choice = i })
                                .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.Top,
                        ) {
                            RadioButton(selected = choice == i, onClick = null)
                            Column(Modifier.padding(start = 8.dp)) {
                                Text(label, style = MaterialTheme.typography.bodyLarge)
                                Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
                Text(
                    "Uploads go to your hub on your network and keep going in the background; a large library can take hours. " +
                        "Nothing on this phone is ever deleted or changed, and items already backed up are never sent twice.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = {
                when (choice) {
                    0 -> onAnswer(BackupScopeAnswer(BackupScopeAnswer.Kind.EVERYTHING))
                    1 -> onAnswer(BackupScopeAnswer(BackupScopeAnswer.Kind.ONLY_NEW))
                    else -> pickingDate = true
                }
            }) { Text(if (choice == 2) "Pick a date" else "Start backup") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Not now") } },
    )
}
