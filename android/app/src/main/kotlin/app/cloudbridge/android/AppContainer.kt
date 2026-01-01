// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android

import android.app.Application
import android.os.StatFs
import app.cloudbridge.android.core.data.AppModule
import app.cloudbridge.android.core.data.HubSession
import app.cloudbridge.android.core.data.ModuleRegistry
import app.cloudbridge.android.core.data.PairingRepository
import app.cloudbridge.android.core.data.SessionState
import app.cloudbridge.android.core.data.StatusRepository
import app.cloudbridge.android.core.data.db.CloudBridgeDatabase
import app.cloudbridge.android.core.data.db.UploadDao
import app.cloudbridge.android.core.data.photos.MediaRepository
import app.cloudbridge.android.core.data.photos.PhotosRepository
import app.cloudbridge.android.core.data.settings.SettingsRepository
import app.cloudbridge.android.core.data.visibility.AssetPurger
import app.cloudbridge.android.core.data.visibility.DataStoreVisibilityStore
import app.cloudbridge.android.core.data.visibility.RevocationSync
import app.cloudbridge.android.core.data.visibility.RoomPhotoRowStore
import app.cloudbridge.android.core.data.visibility.PurgedIds
import app.cloudbridge.android.core.data.visibility.StartupWipe
import app.cloudbridge.android.core.data.visibility.VisibilityPolicy
import app.cloudbridge.android.core.security.PairingKeySlot
import app.cloudbridge.android.core.security.StepUpKeyStore
import app.cloudbridge.android.core.network.AndroidPathEnvironment
import app.cloudbridge.android.core.network.HubPathSelector
import kotlinx.coroutines.flow.MutableStateFlow
import app.cloudbridge.android.feature.settings.VisibilityPolicyGateway
import app.cloudbridge.android.core.data.visibility.VisibilityCoordinator
import app.cloudbridge.android.core.data.visibility.VisibilityRepository
import app.cloudbridge.android.feature.photos.CoilPhotoCacheEvictor
import app.cloudbridge.android.core.security.AppLockManager
import app.cloudbridge.android.core.security.CredentialStore
import app.cloudbridge.android.core.security.EncryptedFileStore
import app.cloudbridge.android.core.security.KeystoreAeadCipher
import app.cloudbridge.android.core.sync.BackupScheduler
import app.cloudbridge.android.core.sync.BackupStatusRepository
import app.cloudbridge.android.core.sync.DeviceConditions
import app.cloudbridge.android.core.sync.DeviceConditionsProbe
import app.cloudbridge.android.core.sync.MediaInventory
import app.cloudbridge.android.core.sync.MediaStoreScanner
import app.cloudbridge.android.core.sync.SyncDependencies
import app.cloudbridge.android.core.data.settings.BackupSources
import app.cloudbridge.android.feature.backup.DeviceStorage
import app.cloudbridge.android.feature.photos.HubImageLoaderFactory
import coil3.ImageLoader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.runningFold
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** Manual dependency wiring: one instance of each long-lived component for the whole process. */
class AppContainer(private val app: Application) : SyncDependencies {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val credentialStore = CredentialStore(
        EncryptedFileStore(
            file = File(app.noBackupFilesDir, "hub_credentials.bin"),
            cipher = KeystoreAeadCipher(KEY_ALIAS),
            associatedData = "cloudbridge/hub-credentials/v1".toByteArray(),
        ),
    )
    private val visibilityStore = DataStoreVisibilityStore(app)

    /**
     * §5b device obligations. Installed on the pinned client, so every 404 on an asset route and every 423 (API,
     * Coil, Media3) is acted on. The lambdas resolve the components declared below lazily.
     */
    val visibilityCoordinator: VisibilityCoordinator = VisibilityCoordinator({ visibility }, { revocations }, { purger }, scope)

    /**
     * Direct LAN when the hub answers there, Twingate (default route) otherwise; docs/NETWORKING.md. Listens to
     * ConnectivityManager only: no route, VPN, DNS or network setting is ever changed.
     */
    private val pathEnvironment = AndroidPathEnvironment(app)
    val hubPaths = HubPathSelector(pathEnvironment, CoroutineScope(SupervisorJob() + Dispatchers.IO), android.os.SystemClock::elapsedRealtime)
        .also { selector -> pathEnvironment.start { selector.onNetworkChanged() } } // before the session's first probe

    override val session: HubSession = HubSession(credentialStore, scope, visibilityCoordinator, hubPaths)
    val db: CloudBridgeDatabase = CloudBridgeDatabase.build(app)

    /**
     * Reviews H1 and NEW-3: true once the startup wipe has verifiably completed. Until then the UI shows Checking, no
     * revocation cursor is written, and the Coil loader is not created, so Coil never opens a cache the wipe is
     * deleting.
     */
    val wipeDone = MutableStateFlow(false)

    /** Step-up key for relaxing the visibility policy (M3, NEW-6). */
    val stepUpKeys = StepUpKeyStore(app)

    /** The build type's extra pairing key, or null (stable). Its keys go with the pairing: new pairing, unpair. */
    val variantPairingKey: PairingKeySlot? = variantExtension.pairingKeySlot(app)

    override val settings = SettingsRepository(app)
    override val uploadDao: UploadDao = db.uploadDao()
    override val backupScheduler = BackupScheduler(app)

    /** Ids purged in this process (review M2). */
    val purgedIds = PurgedIds()

    /** Expiry is enforced from the persisted snapshot even with no network; the age is monotonic (review M1). */
    val visibility: VisibilityRepository = VisibilityRepository(visibilityStore, { session.api }, scope, AndroidVisibilityClock(app))

    /** Polls only while the app is visible; background work never polls status. */
    val status = StatusRepository(session, scope, shouldPoll = {
        androidx.lifecycle.ProcessLifecycleOwner.get().lifecycle.currentState
            .isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)
    })
    val photos = PhotosRepository(
        db,
        session,
        visibilityBlocked = { visibility.isBlockedNow() },
        beforeRefresh = { visibilityCoordinator.syncRevocations() },
        // NEW-4: revocations are re-synced after every fetched page, before it is written (a revocation that raced the
        // fetch is applied, and the page is filtered against it). Never after the write: a network call there made
        // Paging lose its APPEND request and froze the grid (see PagingStall).
        beforeSave = { visibilityCoordinator.syncRevocations() },
        afterSave = { savedIds ->
            // NEW-4: anything purged while the page was being written is deleted again (local only).
            val raced = savedIds.filterTo(LinkedHashSet()) { it in purgedIds }
            if (raced.isNotEmpty()) purger.purge(raced)
        },
        purgedIds = purgedIds,
        afterMetadata = { visibilityCoordinator.syncRevocations() },
    )
    val media = MediaRepository({ session.api }, app.cacheDir, visibilityBlocked = { visibility.isBlockedNow() }, purgedIds = purgedIds)
    val pairing = PairingRepository(
        credentialStore,
        // Regression: one key per attempt; only that attempt commits or discards it.
        stepUpGenerate = { stepUpKeys.generatePending() },
        stepUpCommit = { key -> stepUpKeys.commit(key) },
        stepUpDiscard = { key -> stepUpKeys.discard(key) },
        onPairedWithoutStepUp = { stepUpKeys.delete() },
        extraKey = variantPairingKey,
    )

    /** Hub side of policy changes; every change starts a new generation, then revocations are re-synced. */
    val policyGateway = object : VisibilityPolicyGateway {
        override suspend fun currentWindowS(): Long? = visibility.freshWindowS()
        override suspend fun challenge(): String = visibility.challenge()
        override suspend fun put(policy: VisibilityPolicy, extendedConsent: Boolean, nonce: String?, signature: String?) {
            visibility.setPolicy(policy, extendedConsent, nonce, signature)
            visibilityCoordinator.syncRevocations()
        }
        override suspend fun resync() = visibilityCoordinator.sync()
    }
    val backupStatus = BackupStatusRepository(uploadDao)
    val appLock = AppLockManager()

    /** Coil loader bound to the current pinned client and cache size; rebuilt when either changes. */
    val imageLoader: StateFlow<ImageLoader?> = combine(
        session.state.map { (it as? SessionState.Paired)?.connection?.http }.distinctUntilChanged(),
        settings.app.map { it.cacheSizeGb }.distinctUntilChanged(),
        wipeDone,
    ) { http, gb, wiped -> Triple(http, gb, wiped) }
        .runningFold(null as ImageLoader?) { previous, (http, gb, wiped) ->
            previous?.shutdown()
            // NEW-3: no loader (and so no Coil disk cache opened) until the startup wipe has completed.
            if (wiped) HubImageLoaderFactory.create(app, http, gb.toLong() * GIB) else null
        }
        .stateIn(scope, SharingStarted.Eagerly, null)

    val purger: AssetPurger = AssetPurger(
        RoomPhotoRowStore(db),
        CoilPhotoCacheEvictor({ imageLoader.value }, media, HubImageLoaderFactory.cacheDir(app), scope),
        purgedIds,
    )
    val revocations: RevocationSync = RevocationSync({ session.api }, visibilityStore, purger)

    /** Modules to show: live hub status when known, else what the hub last reported (offline browsing). */
    val usableModules: StateFlow<List<AppModule>> = combine(status.state, settings.lastHubModules) { s, last ->
        val live = s.status
        if (live != null) ModuleRegistry.availability(live).usable
        else AppModule.entries.filter { it.key in last && it.implementedInThisBuild }
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    fun start() {
        // Shared originals are temporary: never keep one across launches. Stale `uploading` rows are recovered by
        // the backup worker itself (under its run lock), not here, so a running upload is never reset.
        visibilityCoordinator.start()
        // NEW-3: the startup wipe runs off the main thread while the UI shows Checking. It is retried a few times in
        // this session; if it still can't be verified, content stays blocked and the next start tries again.
        // Final review L6: step-up keys left by interrupted pairings (any alias but the active one, including the two
        // 0.2.0 aliases) are deleted; an attempt in progress is never touched.
        scope.launch(Dispatchers.IO) { runCatching { stepUpKeys.cleanupOrphans() } }
        variantPairingKey?.let { slot -> scope.launch(Dispatchers.IO) { runCatching { slot.cleanupOrphans() } } }
        scope.launch(Dispatchers.IO) {
            for (attempt in 0 until WIPE_ATTEMPTS) {
                // Final review L1: any exception is "not complete", never a crash loop.
                val done = try {
                    StartupWipe.ensure(visibilityStore, RoomPhotoRowStore(db), app.cacheDir)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    false
                }
                if (done) {
                    wipeDone.value = true
                    visibility.markWipeComplete()
                    runCatching { media.clearShared() }
                    visibilityCoordinator.sync()
                    return@launch
                }
                kotlinx.coroutines.delay(2_000L shl attempt)
            }
            visibility.markWipeFailed() // L2: tell the user, instead of a silent spinner
        }
        // §5b: every status refresh is a full sync (/visibility with its Date header and request sequence, then
        // /assets/revoked). The `visibility` object of /status is deliberately not applied: it carries no Date header
        // and no request sequence, so it could neither age monotonically nor be ordered against a 423 (review L7).
        scope.launch {
            status.state.map { it.checkedAtMs }.distinctUntilChanged().collect { checked ->
                if (checked == null || session.api == null) return@collect
                visibilityCoordinator.sync()
            }
        }
        scope.launch {
            combine(settings.backup, session.state) { prefs, s -> prefs to (s is SessionState.Paired) }
                .distinctUntilChanged()
                .collect { (prefs, paired) -> backupScheduler.apply(prefs, paired) }
        }
        scope.launch {
            settings.app.map { it.appLockEnabled to it.appLockTimeoutSeconds }.distinctUntilChanged()
                .collect { (on, timeout) -> appLock.setPolicy(on, timeout * 1000L) }
        }
        scope.launch {
            status.state.collect { s ->
                val live = s.status ?: return@collect
                val keys = AppModule.entries.filter { ModuleRegistry.isAvailableOnHub(it, live) }.map { it.key }.toSet()
                settings.setLastHubModules(keys)
            }
        }
        // A different hub (new CA pin) invalidates the cached library.
        scope.launch {
            credentialStore.credentials
                .map { it?.caFingerprint }
                .runningFold(null as Pair<String?, String?>?) { acc, fp -> (acc?.second) to fp }
                .collect { pair ->
                    val (old, new) = pair ?: return@collect
                    if (old != null && new != null && old != new) clearLibraryCache()
                }
        }
        // A new pairing (new device token) lifts a "re-pair needed" backup stop.
        scope.launch {
            credentialStore.credentials
                .map { it?.token }
                .distinctUntilChanged()
                .drop(1) // the token at app start is not a new pairing
                .collect { token ->
                    if (token != null && settings.currentBackup().authRejected) settings.setBackupAuthRejected(false)
                }
        }
    }

    /** App came to the foreground: refresh status and run a §5b sync (visibility + revocations). */
    fun onForeground(backgroundedForMs: Long) {
        // Final review M2: after > 30 s in the background, Checking until a fresh revocation sync succeeds.
        visibility.onForeground(backgroundedForMs)
        status.refresh()
        // Every start/resume runs the revocation sync, whatever the RemoteMediator's 15-minute skip decides (H1).
        scope.launch { visibilityCoordinator.sync() }
    }

    private suspend fun clearLibraryCache() = withContext(Dispatchers.IO) {
        db.clearAllTables()
        clearCaches()
        visibility.reset()
        revocations.reset()
        remarkWipeIfClean()
    }

    /**
     * After an in-app wipe (unpair, new hub) the store, including the wipe marker, was reset. The tables and caches
     * were just cleared through Room and Coil, so the marker is re-written only once that is verified (NEW-3).
     */
    private suspend fun remarkWipeIfClean() {
        // Final review L3: tables verified empty and every cache directory verifiably deleted.
        StartupWipe.verifyInAppWipe(visibilityStore, RoomPhotoRowStore(db), app.cacheDir)
    }

    suspend fun clearCaches() = withContext(Dispatchers.IO) {
        imageLoader.value?.memoryCache?.clear()
        imageLoader.value?.diskCache?.clear()
        media.clear()
    }

    /** Forget the hub on this phone. Local media is never touched. */
    suspend fun unpair() = withContext(Dispatchers.IO) {
        stepUpKeys.delete() // NEW-6: the relax key goes first
        variantPairingKey?.let { runCatching { it.delete() } }
        backupScheduler.cancelAll()
        credentialStore.clear()
        settings.resetBackup()
        db.clearAllTables()
        clearCaches()
        visibility.reset()
        revocations.reset()
        remarkWipeIfClean()
    }

    /** Read-only MediaStore count for the backup choice dialog (call off the main thread). */
    fun mediaInventory(sources: BackupSources): MediaInventory? = MediaStoreScanner(app, uploadDao).inventory(sources)

    fun deviceConditions(): DeviceConditions = DeviceConditionsProbe.read(app)

    fun storage(): DeviceStorage {
        val thumbs = HubImageLoaderFactory.cacheDir(app).walkTopDown().filter { it.isFile }.sumOf { it.length() }
        return DeviceStorage(cacheBytes = thumbs + media.cacheBytes(), freeBytes = StatFs(app.filesDir.path).availableBytes)
    }

    companion object {
        const val KEY_ALIAS = "cloudbridge.hub.credentials.v1"
        private const val WIPE_ATTEMPTS = 3
        private const val GIB = 1024L * 1024 * 1024
    }
}
