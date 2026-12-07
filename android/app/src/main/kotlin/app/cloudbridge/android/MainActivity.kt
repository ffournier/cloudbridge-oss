// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android

import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CloudUpload
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteScaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.lifecycle.createSavedStateHandle
import app.cloudbridge.android.core.data.SessionState
import app.cloudbridge.android.core.adaptive.LocalWindowModel
import app.cloudbridge.android.core.adaptive.rememberWindowModel
import app.cloudbridge.android.core.designsystem.CloudBridgeTheme
import app.cloudbridge.android.core.designsystem.rememberSystemReducedMotion
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteScaffoldDefaults
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteType
import androidx.compose.material3.adaptive.currentWindowAdaptiveInfo
import androidx.compose.runtime.mutableIntStateOf
import androidx.lifecycle.compose.LifecycleResumeEffect
import app.cloudbridge.android.core.designsystem.MessageState
import app.cloudbridge.android.core.security.BiometricGate
import app.cloudbridge.android.core.security.SecureScreen
import app.cloudbridge.android.core.security.SecureWindow
import app.cloudbridge.android.feature.settings.StepUpEnvironment
import app.cloudbridge.android.feature.settings.StepUpSigner
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import app.cloudbridge.android.feature.backup.BackupScreen
import app.cloudbridge.android.feature.backup.BackupViewModel
import app.cloudbridge.android.feature.pairing.PairingScreen
import app.cloudbridge.android.feature.pairing.PairingViewModel
import app.cloudbridge.android.feature.editor.EditorHost
import app.cloudbridge.android.feature.editor.MediaEditorDependencies
import app.cloudbridge.android.feature.photos.LocalHubImageLoader
import app.cloudbridge.android.feature.photos.LocalLibraryEntries
import app.cloudbridge.android.feature.photos.PhotosRoute
import app.cloudbridge.android.feature.photos.PhotosViewModel
import app.cloudbridge.android.feature.photos.PlaybackViewModel
import app.cloudbridge.android.feature.settings.SettingsScreen
import app.cloudbridge.android.feature.settings.SettingsViewModel
import kotlinx.coroutines.launch

class MainActivity : FragmentActivity() {
    private val container get() = (application as CloudBridgeApp).container

    /** Destination requested by a launcher shortcut; consumed by the UI. */
    private var pendingDestination by mutableStateOf<Destination?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) pendingDestination = destinationFrom(intent)
        // While app lock is enabled the whole window is FLAG_SECURE and hidden from Recents (API 33+).
        lifecycleScope.launch {
            container.settings.app.map { it.appLockEnabled }.distinctUntilChanged().collect { enabled ->
                SecureWindow.setPinned(this@MainActivity, enabled)
            }
        }
        setContent {
            // Re-read the system "Remove animations" preference on every resume.
            var resumes by remember { mutableIntStateOf(0) }
            LifecycleResumeEffect(Unit) {
                resumes++
                onPauseOrDispose { }
            }
            CloudBridgeTheme(reducedMotion = rememberSystemReducedMotion(resumes)) {
                val loader by container.imageLoader.collectAsStateWithLifecycle()
                // Window size, posture and hinge for every screen (fold/unfold, tabletop, split-screen, DeX).
                val window = rememberWindowModel()
                CompositionLocalProvider(LocalHubImageLoader provides loader, LocalWindowModel provides window) {
                    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                        AppRoot(
                            container = container,
                            activity = this,
                            requested = pendingDestination,
                            onRequestConsumed = { pendingDestination = null },
                        )
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        destinationFrom(intent)?.let { pendingDestination = it }
    }

    // Final review L9: MainActivity is exported, so a malformed extras bundle (e.g. BadParcelableException) from any
    // sender must not crash it; it is simply ignored.
    private fun destinationFrom(intent: Intent?): Destination? =
        Destination.fromKey(runCatching { intent?.getStringExtra(Shortcuts.EXTRA_DESTINATION) }.getOrNull())?.also {
            // Lets the launcher rank shortcuts by actual use.
            androidx.core.content.pm.ShortcutManagerCompat.reportShortcutUsed(this, it.key)
        }
}

private val appVersion: String = BuildConfig.VERSION_NAME

@Composable
private fun AppRoot(container: AppContainer, activity: FragmentActivity, requested: Destination?, onRequestConsumed: () -> Unit) {
    val session by container.session.state.collectAsStateWithLifecycle()
    val lockReady by container.appLock.ready.collectAsStateWithLifecycle()
    val locked by container.appLock.locked.collectAsStateWithLifecycle()
    var repairing by rememberSaveable { mutableStateOf(false) }

    if (!lockReady) return // Never flash content before the lock policy is known.
    if (locked) {
        if (!BiometricGate.canAuthenticate(activity)) {
            // The phone no longer has a secure lock screen, so the prompt cannot succeed. Removing the screen lock
            // already required the device credential; turn app lock off rather than locking the owner out.
            LaunchedEffect(Unit) {
                container.settings.setAppLock(false)
                container.appLock.unlock()
            }
            return
        }
        LockScreen(activity) { container.appLock.unlock() }
        return
    }

    when {
        session is SessionState.Unpaired || repairing -> {
            val vm: PairingViewModel = viewModel(
                key = "pairing",
                factory = viewModelFactory {
                    initializer { PairingViewModel(container.pairing, clientName(), appVersion) }
                },
            )
            if (repairing) BackHandler { repairing = false }
            PairingScreen(vm, onPaired = { repairing = false })
        }
        session is SessionState.Invalid -> {
            Box(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.Center) {
                MessageState(
                    Icons.Outlined.WarningAmber,
                    "Stored hub certificate rejected",
                    "The saved hub CA no longer matches its pinned fingerprint, so CloudBridge will not connect. Pair again to continue.",
                ) { Button(onClick = { repairing = true }) { Text("Pair again") } }
            }
        }
        else -> MainShell(container, requested, onRequestConsumed, onRepair = { repairing = true })
    }
}

private fun clientName(): String = listOf(Build.MANUFACTURER, Build.MODEL)
    .filter { it.isNotBlank() }.distinct().joinToString(" ").take(60).ifBlank { "Android" }

@Composable
private fun MainShell(container: AppContainer, requested: Destination?, onRequestConsumed: () -> Unit, onRepair: () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val modules by container.usableModules.collectAsStateWithLifecycle()
    var current by rememberSaveable { mutableStateOf(Destination.HOME.key) }
    val visible = buildList {
        add(Destination.HOME)
        modules.mapNotNull(Shortcuts::destinationFor).forEach { add(it) }
        add(Destination.SETTINGS)
    }
    val selected = Destination.fromKey(current)?.takeIf { it in visible } ?: Destination.HOME

    LaunchedEffect(modules) { Shortcuts.updateDynamic(context, modules) }
    LaunchedEffect(requested, visible) {
        if (requested != null && requested in visible) {
            current = requested.key
            onRequestConsumed()
        }
    }
    BackHandler(selected != Destination.HOME) { current = Destination.HOME.key }

    // The single-pane viewer and the tabletop viewer are immersive: navigation steps aside for the photo.
    var photosImmersive by remember { mutableStateOf(false) }
    val immersive = photosImmersive && selected == Destination.PHOTOS
    val adaptiveType = NavigationSuiteScaffoldDefaults.calculateFromAdaptiveInfo(currentWindowAdaptiveInfo())

    // Track 4 editor (docs/EDITING.md): mounted inside the paired, unlocked shell, so app lock and pairing gate it.
    val editorDeps = remember(container) {
        MediaEditorDependencies(
            container.media,
            container.visibility.status.map { it.contentBlocked },
            { container.visibility.isBlockedNow() },
            container.purger.events,
        )
    }
    EditorHost(editorDeps) {
    NavigationSuiteScaffold(
        layoutType = if (immersive) NavigationSuiteType.None else adaptiveType,
        navigationSuiteItems = {
            visible.filter { it !in DASHBOARD_ONLY_DESTINATIONS }.forEach { dest ->
                item(
                    selected = dest == selected,
                    onClick = { current = dest.key },
                    icon = { Icon(iconOf(dest), contentDescription = null) },
                    label = { Text(labelOf(dest)) },
                )
            }
        },
    ) {
        Box(Modifier.fillMaxSize().safeDrawingPadding()) {
            when (selected) {
                Destination.HOME -> Dashboard(container, onOpen = { current = it.key })
                Destination.PHOTOS -> PhotosWithVariant(container, onImmersiveChange = { photosImmersive = it })
                Destination.BACKUP -> BackupDestination(container)
                Destination.SETTINGS -> SettingsDestination(container, onRepair)
                Destination.CALENDAR, Destination.CONTACTS, Destination.REMINDERS -> AppleModuleDestination(container, selected)
            }
        }
    }
    } // EditorHost
}

/**
 * The Photos destination plus the build variant's extra screens ([VariantExtension]). The open screen key is plain
 * `remember` state (never saved): process death, leaving Photos or recreating the shell always returns to the library.
 */
@Composable
private fun PhotosWithVariant(container: AppContainer, onImmersiveChange: (Boolean) -> Unit) {
    var extraScreen by remember { mutableStateOf<String?>(null) }
    val open = extraScreen
    if (open != null) {
        BackHandler { extraScreen = null }
        variantExtension.Screen(open, container, onExit = { extraScreen = null })
    } else {
        val entries = remember { variantExtension.libraryEntries { key -> extraScreen = key } }
        CompositionLocalProvider(LocalLibraryEntries provides entries) {
            PhotosDestination(container, onImmersiveChange)
        }
    }
}

@Composable
private fun PhotosDestination(container: AppContainer, onImmersiveChange: (Boolean) -> Unit) {
    val appContext = androidx.compose.ui.platform.LocalContext.current.applicationContext
    val photosVm: PhotosViewModel = viewModel(
        key = "photos",
        factory = viewModelFactory {
            initializer {
                PhotosViewModel(
                    savedState = createSavedStateHandle(),
                    library = container.photos,
                    gridColumns = container.settings.app.map { it.gridColumns },
                    saveColumns = { container.settings.setGridColumns(it) },
                    visibility = container.visibility.status,
                    purges = container.purger.events,
                    isBlockedNow = { container.visibility.isBlockedNow() },
                    reevaluate = { container.visibility.reevaluate() },
                )
            }
        },
    )
    val playbackVm: PlaybackViewModel = viewModel(
        key = "playback",
        factory = viewModelFactory {
            initializer {
                PlaybackViewModel(
                    savedState = createSavedStateHandle(),
                    appContext = { appContext },
                    clientProvider = { container.session.connection?.http },
                    contentBlocked = container.visibility.status.map { it.contentBlocked },
                    purges = container.purger.events,
                )
            }
        },
    )
    PhotosRoute(photosVm, playbackVm, container.photos, container.media, onImmersiveChange = onImmersiveChange)
}

@Composable
private fun BackupDestination(container: AppContainer) {
    val vm: BackupViewModel = viewModel(
        key = "backup",
        factory = viewModelFactory {
            initializer {
                BackupViewModel(
                    backupStatus = container.backupStatus,
                    settings = container.settings,
                    scheduler = container.backupScheduler,
                    statusRepository = container.status,
                    isPaired = { container.session.api != null },
                    storageProbe = container::storage,
                    inventoryProbe = { sources -> container.mediaInventory(sources) },
                    conditionsProbe = { container.deviceConditions() },
                )
            }
        },
    )
    BackupScreen(vm)
}

@Composable
private fun SettingsDestination(container: AppContainer, onRepair: () -> Unit) {
    val activity = LocalActivity.current as? FragmentActivity
    val vm: SettingsViewModel = viewModel(
        key = "settings",
        factory = viewModelFactory {
            initializer {
                SettingsViewModel(
                    settings = container.settings,
                    scheduler = container.backupScheduler,
                    credentials = container.credentialStore.credentials,
                    onUnpair = { container.unpair() },
                    onClearCache = { container.clearCaches() },
                    visibility = container.visibility.status,
                    policyGateway = container.policyGateway,
                    lastKnownPolicy = container.visibility.lastKnownPolicy,
                    hubStepUpKey = container.visibility.hubStepUpKey,
                    stepUpEnvironment = {
                        StepUpEnvironment(
                            localKeySha256 = container.stepUpKeys.publicKeySha256(),
                            canAuthenticate = container.stepUpKeys.canAuthenticate(),
                        )
                    },
                    inventoryProbe = { sources -> container.mediaInventory(sources) },
                    hubPath = container.hubPaths.status,
                )
            }
        },
    )
    SettingsScreen(
        viewModel = vm,
        appVersion = appVersion,
        canUseAppLock = activity?.let { BiometricGate.canAuthenticate(it) } ?: false,
        onRepair = onRepair,
        signer = object : StepUpSigner {
            override suspend fun sign(payload: ByteArray): ByteArray? = activity?.let {
                container.stepUpKeys.sign(
                    it,
                    payload,
                    title = "Relax hidden photo protection",
                    subtitle = "Confirm it's you to use a longer window",
                )
            }

            override fun isAvailable(): Boolean = container.stepUpKeys.hasKey()
        },
    )
}

@Composable
private fun LockScreen(activity: FragmentActivity, onUnlocked: () -> Unit) {
    SecureScreen()
    val scope = rememberCoroutineScope()
    var error by rememberSaveable { mutableStateOf<String?>(null) }
    val prompt = {
        BiometricGate.authenticate(
            activity,
            title = "Unlock CloudBridge",
            subtitle = "Confirm it's you",
            onSuccess = { scope.launch { onUnlocked() } },
            onError = { error = it },
        )
    }
    LaunchedEffect(Unit) { prompt() }
    Box(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Icon(Icons.Outlined.Lock, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(48.dp))
            Text("CloudBridge is locked", style = MaterialTheme.typography.headlineMedium)
            error?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(horizontal = 32.dp)) }
            TextButton(onClick = prompt) { Text("Unlock") }
        }
    }
}

private fun iconOf(d: Destination): ImageVector = when (d) {
    Destination.HOME -> Icons.Outlined.Home
    Destination.PHOTOS -> Icons.Outlined.PhotoLibrary
    Destination.BACKUP -> Icons.Outlined.CloudUpload
    Destination.SETTINGS -> Icons.Outlined.Settings
    Destination.CALENDAR, Destination.CONTACTS, Destination.REMINDERS -> appleModuleIcon(d)!!
}

private fun labelOf(d: Destination): String = when (d) {
    Destination.HOME -> "Home"
    Destination.PHOTOS -> "Photos"
    Destination.BACKUP -> "Backup"
    Destination.SETTINGS -> "Settings"
    Destination.CALENDAR, Destination.CONTACTS, Destination.REMINDERS -> appleModuleLabel(d)!!
}
