// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.AddToHomeScreen
import androidx.compose.material.icons.outlined.CloudUpload
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material.icons.outlined.Widgets
import app.cloudbridge.android.core.data.visibility.VisibilityStatus
import app.cloudbridge.android.feature.photos.visibilityExpiredText
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.cloudbridge.android.core.data.AppModule
import app.cloudbridge.android.core.data.HubStatusState
import app.cloudbridge.android.core.data.ModuleRegistry
import app.cloudbridge.android.core.data.photos.KeysetPageMapper
import app.cloudbridge.android.core.network.HubPathStatus
import app.cloudbridge.android.core.designsystem.Formats
import app.cloudbridge.android.core.designsystem.Health
import app.cloudbridge.android.core.designsystem.Panel
import app.cloudbridge.android.core.designsystem.Spacing
import app.cloudbridge.android.core.designsystem.pageMargin
import app.cloudbridge.android.core.adaptive.LocalWindowModel
import app.cloudbridge.android.core.adaptive.WidthClass
import androidx.compose.ui.semantics.heading
import app.cloudbridge.android.core.designsystem.StatusLine
import app.cloudbridge.android.core.sync.BackupCounts

/** Launcher-style home. Every number shown comes from the hub's /status or from the local backup queue. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun Dashboard(container: AppContainer, onOpen: (Destination) -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val hub by container.status.state.collectAsStateWithLifecycle()
    val modules by container.usableModules.collectAsStateWithLifecycle()
    val counts by container.backupStatus.counts.collectAsStateWithLifecycle(BackupCounts())
    val backupPrefs by container.settings.backup.collectAsStateWithLifecycle(null)
    val visibility by container.visibility.status.collectAsStateWithLifecycle()
    val path by container.hubPaths.status.collectAsStateWithLifecycle()
    val notInBuild = ModuleRegistry.availability(hub.status).notInThisBuild
    val canPin = Shortcuts.canPin(context)

    val wide = LocalWindowModel.current?.widthClass?.let { it != WidthClass.COMPACT } ?: false
    Box(modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        // One column on the cover display, two to four on the inner display, tablets and DeX.
        LazyVerticalGrid(
            columns = GridCells.Adaptive(minSize = 240.dp),
            modifier = Modifier.widthIn(max = 1120.dp).fillMaxSize(),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = pageMargin(), vertical = Spacing.xl),
            horizontalArrangement = Arrangement.spacedBy(Spacing.l),
            verticalArrangement = Arrangement.spacedBy(Spacing.l),
        ) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                Column(Modifier.padding(bottom = Spacing.s)) {
                    Text(
                        "CloudBridge",
                        style = if (wide) MaterialTheme.typography.displayMedium else MaterialTheme.typography.displaySmall,
                        modifier = Modifier.semantics { heading() },
                    )
                    Text(
                        headline(hub),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = Spacing.xs),
                    )
                }
            }
            if (visibility.wipeFailed) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.errorContainer) {
                        Text(
                            app.cloudbridge.android.feature.photos.WIPE_FAILED_TEXT,
                            modifier = Modifier.padding(16.dp),
                            color = MaterialTheme.colorScheme.onErrorContainer,
                        )
                    }
                }
            }
            if (visibility.loaded && visibility.expired) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.errorContainer) {
                        Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Outlined.VisibilityOff, contentDescription = null, tint = MaterialTheme.colorScheme.onErrorContainer)
                            Text(
                                "  " + visibilityExpiredText(visibility.lastVerifiedAtMs),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                            )
                        }
                    }
                }
            }
            item(span = { GridItemSpan(maxLineSpan) }) { StatusPanel(hub, path, counts, backupPrefs?.enabled == true, visibility) }

            items(modules, key = { it.key }) { module ->
                val dest = Shortcuts.destinationFor(module) ?: return@items
                ModuleTile(
                    icon = iconFor(module),
                    title = module.title,
                    fact = factFor(module, hub, counts, backupPrefs?.enabled == true, visibility.contentBlocked),
                    onOpen = { onOpen(dest) },
                    onPin = if (canPin) ({ Shortcuts.requestPin(context, dest) }) else null,
                )
            }

            if (modules.isEmpty()) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    Panel {
                        Text(
                            if (hub.reachable == false) "The hub is unreachable and has not reported its modules on this phone yet."
                            else "Waiting for the hub to report which modules are available.",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
            }

            if (notInBuild.isNotEmpty()) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    Text(
                        "Your hub also offers ${notInBuild.joinToString { it.title }}. This version of the app cannot open them yet.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

private fun headline(hub: HubStatusState): String = when {
    hub.unauthorized -> "The hub no longer accepts this phone. Pair again in Settings."
    hub.reachable == true && hub.status?.connector?.online == true -> "Hub and Mac are online."
    hub.reachable == true -> "Hub online. The Mac is offline, so only cached items open in full quality."
    hub.reachable == false -> "Hub unreachable. Showing what is saved on this phone."
    else -> "Checking your hub…"
}

@Composable
private fun StatusPanel(
    hub: HubStatusState,
    path: HubPathStatus,
    counts: BackupCounts,
    backupOn: Boolean,
    visibility: VisibilityStatus,
) {
    val s = hub.status
    Panel {
        StatusLine(
            "Hub",
            when (hub.reachable) {
                true -> "Reachable" + (s?.hubVersion?.let { " · v$it" } ?: "")
                false -> "Unreachable"
                null -> "Checking…"
            },
            when (hub.reachable) { true -> Health.GOOD; false -> Health.BAD; null -> Health.UNKNOWN },
        )
        StatusLine("Network path", path.label, pathHealth(path))
        StatusLine(
            "Mac connector",
            when {
                s == null -> "Unknown"
                s.connector.online -> "Online"
                else -> "Offline" + (s.connector.lastSeen?.let { " · seen ${Formats.relative(KeysetPageMapper.parseInstantMs(it))}" } ?: "")
            },
            when { s == null -> Health.UNKNOWN; s.connector.online -> Health.GOOD; else -> Health.WARN },
        )
        StatusLine(
            "Library index",
            listOfNotNull(
                s?.library?.assets?.takeIf { it > 0 && !visibility.contentBlocked }?.let { "${Formats.count(it)} items" },
                s?.library?.lastIndexAt?.let { "updated ${Formats.relative(KeysetPageMapper.parseInstantMs(it))}" },
            ).joinToString(" · ").ifEmpty { "Not reported" },
            if (s?.library?.lastIndexAt != null) Health.GOOD else Health.UNKNOWN,
        )
        StatusLine(
            "Visibility",
            when {
                !visibility.loaded -> "Checking…"
                else -> "Last visibility verification: " +
                    (visibility.lastVerifiedAtMs?.let { Formats.dateTime(it) } ?: "never") +
                    (visibility.policy?.let { " · ${it.label}" } ?: "")
            },
            when { !visibility.loaded -> Health.UNKNOWN; visibility.expired -> Health.BAD; else -> Health.GOOD },
        )
        StatusLine(
            "Backup",
            if (!backupOn) "Off" else "${Formats.count(counts.pendingTotal)} waiting · ${Formats.count(counts.failed)} failed",
            when { !backupOn -> Health.UNKNOWN; counts.failed > 0 -> Health.WARN; else -> Health.GOOD },
        )
        hub.checkedAtMs?.let {
            Text(
                "Checked ${Formats.relative(it)}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
    }
}

private fun pathHealth(path: HubPathStatus): Health = when (path) {
    is HubPathStatus.Direct, is HubPathStatus.Vpn, HubPathStatus.DefaultRoute -> Health.GOOD
    HubPathStatus.Unreachable -> Health.BAD
    HubPathStatus.Checking -> Health.UNKNOWN
}

private fun iconFor(module: AppModule): ImageVector = when (module) {
    AppModule.PHOTOS -> Icons.Outlined.PhotoLibrary
    AppModule.BACKUP -> Icons.Outlined.CloudUpload
    else -> Shortcuts.destinationFor(module)?.let(::appleModuleIcon) ?: Icons.Outlined.Widgets
}

private fun factFor(
    module: AppModule,
    hub: HubStatusState,
    counts: BackupCounts,
    backupOn: Boolean,
    visibilityBlocked: Boolean,
): String? = when (module) {
    // §5b: no library count while visibility is unverified (it could include assets hidden since).
    AppModule.PHOTOS -> if (visibilityBlocked) "Hidden until visibility is verified"
    else hub.status?.library?.assets?.let { "${Formats.count(it)} items in the library" }
    AppModule.BACKUP -> if (!backupOn) "Off" else "${Formats.count(counts.photosConfirmed + counts.videosConfirmed)} saved to Apple Photos"
    else -> null
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ModuleTile(icon: ImageVector, title: String, fact: String?, onOpen: () -> Unit, onPin: (() -> Unit)?) {
    Surface(
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 148.dp)
            .combinedClickable(onClick = onOpen, onLongClick = onPin, onLongClickLabel = if (onPin != null) "Add to home screen" else null)
            .semantics(mergeDescendants = true) {
                role = Role.Button
                contentDescription = listOfNotNull("Open $title", fact).joinToString(". ")
            },
    ) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(32.dp))
                Box(Modifier.weight(1f))
                if (onPin != null) {
                    IconButton(onClick = onPin) {
                        Icon(Icons.AutoMirrored.Outlined.AddToHomeScreen, contentDescription = "Add $title to home screen")
                    }
                }
            }
            Text(title, style = MaterialTheme.typography.headlineSmall)
            if (fact != null) Text(fact, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
