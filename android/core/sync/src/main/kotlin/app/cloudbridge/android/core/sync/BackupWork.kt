// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.sync

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.provider.MediaStore
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import app.cloudbridge.android.core.data.HubSession
import app.cloudbridge.android.core.data.db.UploadDao
import app.cloudbridge.android.core.data.settings.BackupPreferences
import app.cloudbridge.android.core.data.settings.SettingsRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/** What the workers need; the Application implements [SyncDependenciesProvider]. */
interface SyncDependencies {
    val session: HubSession
    val settings: SettingsRepository
    val uploadDao: UploadDao
    val backupScheduler: BackupScheduler
}

interface SyncDependenciesProvider {
    val syncDependencies: SyncDependencies
}

private fun Context.syncDeps(): SyncDependencies =
    (applicationContext as SyncDependenciesProvider).syncDependencies

/** Maps user preferences to WorkManager constraints. */
object BackupConstraints {
    fun from(prefs: BackupPreferences): Constraints = Constraints.Builder()
        .setRequiredNetworkType(if (prefs.wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
        .setRequiresCharging(prefs.chargingOnly)
        .setRequiresBatteryNotLow(!prefs.chargingOnly)
        .build()
}

/**
 * Continuous backup scheduling. Called at every app start (AppContainer.start collects the backup preferences, and
 * the Application is created both when the user opens the app and when WorkManager wakes the process after a
 * reboot or an app update), and after every settings change. WorkManager persists all three works across reboots;
 * re-applying here re-arms the MediaStore observer in case it was consumed.
 */
class BackupScheduler(private val context: Context) {
    private val wm get() = WorkManager.getInstance(context)

    /** Constraint inputs of the last [apply] in this process; a change replaces the queued one-shot run. */
    @Volatile private var lastConstraintKey: Pair<Boolean, Boolean>? = null

    fun apply(prefs: BackupPreferences, paired: Boolean) {
        if (!prefs.enabled || !paired) {
            lastConstraintKey = null
            cancelAll()
            return
        }
        val constraints = BackupConstraints.from(prefs)
        wm.enqueueUniquePeriodicWork(
            PERIODIC,
            ExistingPeriodicWorkPolicy.UPDATE,
            PeriodicWorkRequestBuilder<BackupWorker>(15, TimeUnit.MINUTES).setConstraints(constraints).build(),
        )
        scheduleObserver(replace = false)
        // KEEP unless the constraints changed: an app start (which also happens when WorkManager itself starts the
        // process to run the one-shot) must not cancel an upload that is running.
        val key = prefs.wifiOnly to prefs.chargingOnly
        val changed = lastConstraintKey != null && lastConstraintKey != key
        lastConstraintKey = key
        enqueueOneShot(ONE_SHOT, prefs, 0, if (changed) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP)
        if (changed) {
            // Queued continuations carry the old constraints: replace them (they may be pending, never ours to keep).
            enqueueOneShot(ContinuationNames.A, prefs, CONTINUE_DELAY_MS, ExistingWorkPolicy.REPLACE)
            wm.cancelUniqueWork(ContinuationNames.B)
        }
    }

    /**
     * A run ended with work left (system stop, 10-minute limit, backoff, a backlog bigger than one run): continue
     * under the continuation name the asking worker is NOT running under ([ContinuationNames]), so the follow-up is
     * never dropped by KEEP against the still-running asker. [failures] = consecutive failed runs, passed on so the
     * run-level backoff survives process death.
     */
    fun continueLater(prefs: BackupPreferences, runningTags: Set<String>, delayMs: Long = CONTINUE_DELAY_MS, failures: Int = 0) =
        enqueueOneShot(ContinuationNames.next(runningTags), prefs, delayMs, ExistingWorkPolicy.KEEP, failures)

    private fun enqueueOneShot(name: String, prefs: BackupPreferences, delayMs: Long, policy: ExistingWorkPolicy, failures: Int = 0) {
        wm.enqueueUniqueWork(
            name,
            policy,
            OneTimeWorkRequestBuilder<BackupWorker>()
                .setConstraints(BackupConstraints.from(prefs))
                .setInitialDelay(delayMs.coerceAtLeast(0), TimeUnit.MILLISECONDS)
                .addTag(name)
                .setInputData(workDataOf(KEY_FAILURES to failures))
                .build(),
        )
    }

    /** Content-URI triggers fire once, so the observer is re-enqueued after every run. */
    fun scheduleObserver(replace: Boolean) {
        val constraints = Constraints.Builder()
            .addContentUriTrigger(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true)
            .addContentUriTrigger(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true)
            .setTriggerContentUpdateDelay(10, TimeUnit.SECONDS)
            .setTriggerContentMaxDelay(2, TimeUnit.MINUTES)
            .build()
        wm.enqueueUniqueWork(
            OBSERVER,
            if (replace) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<MediaObserverWorker>().setConstraints(constraints).build(),
        )
    }

    /**
     * Automatic trigger (new media, scope chosen, settings): never cancels a running upload. KEEP on the one-shot,
     * plus a short follow-up continuation, so items that appeared after the running run's discovery are picked up
     * right after it (the run lock serialises them).
     */
    fun runSoon(prefs: BackupPreferences) {
        enqueueOneShot(ONE_SHOT, prefs, 0, ExistingWorkPolicy.KEEP)
        continueLater(prefs, emptySet(), FOLLOW_UP_DELAY_MS)
    }

    /** Explicit user action ("Back up now", retry): run now, replacing a queued (or running) one-shot run. */
    fun runNow(prefs: BackupPreferences) = enqueueOneShot(ONE_SHOT, prefs, 0, ExistingWorkPolicy.REPLACE)

    fun cancelAll() {
        wm.cancelUniqueWork(PERIODIC)
        wm.cancelUniqueWork(OBSERVER)
        wm.cancelUniqueWork(ONE_SHOT)
        wm.cancelUniqueWork(ContinuationNames.A)
        wm.cancelUniqueWork(ContinuationNames.B)
        wm.cancelUniqueWork(LEGACY_CONTINUE)
    }

    companion object {
        const val PERIODIC = "cloudbridge-backup-periodic"
        const val OBSERVER = "cloudbridge-media-observer"
        const val ONE_SHOT = "cloudbridge-backup-now"
        /** Name used by an unreleased 0.2.1 draft; still cancelled. */
        private const val LEGACY_CONTINUE = "cloudbridge-backup-continue"
        const val CONTINUE_DELAY_MS = 5_000L
        const val FOLLOW_UP_DELAY_MS = 30_000L
        const val KEY_FAILURES = "consecutive_failures"
    }
}

/** Fires when MediaStore images/videos change; schedules a backup run and re-arms itself. */
class MediaObserverWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val deps = applicationContext.syncDeps()
        val prefs = deps.settings.backup.first()
        if (prefs.enabled && deps.session.api != null) {
            deps.backupScheduler.runSoon(prefs) // KEEP: a running upload is never cancelled by new media
            deps.backupScheduler.scheduleObserver(replace = true)
        }
        return Result.success()
    }
}

/** Discovery, uploads and hub polling in one run. Never modifies or deletes local media. */
class BackupWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val deps = applicationContext.syncDeps()
        val prefs = deps.settings.backup.first()
        if (!prefs.enabled || deps.session.api == null) return Result.success()
        // The hub rejected this device's token: no automatic request loop until re-pairing or "Back up now".
        if (prefs.authRejected) return Result.success()
        // Serialise every backup run in this process (periodic, trigger and manual work may overlap).
        return BackupRunLock.mutex.withLock { runLocked(deps, prefs) }
    }

    /**
     * One run drains the queue: the engine keeps taking batches until no item is ready, the worker is stopped, or a
     * transient error says "try later". Whatever is left is re-scheduled ([BackupContinuation]), so a backlog of
     * thousands of items and multi-GB videos keeps moving across runs; each file resumes from the hub's
     * `received_bytes`. A Mac that is offline never pauses uploads: the hub queues them for import.
     */
    private suspend fun runLocked(deps: SyncDependencies, prefs: BackupPreferences): Result {
        var summary: RunSummary? = null
        var crashed = false
        try {
            val now = System.currentTimeMillis()
            deps.uploadDao.recoverStale(now - UploadEngine.STALE_UPLOADING_MS)
            // Ongoing notification as early as possible: Android only lets a foreground service start while the app
            // may start one (e.g. right after the user turned backup on), and a foreground worker isn't cut at 10 min.
            if (deps.uploadDao.readyCount(now) > 0) tryStartForeground(deps, 0, 0)
            MediaStoreScanner(applicationContext, deps.uploadDao).discover(prefs, now)

            val engine = UploadEngine(
                api = { deps.session.api },
                store = RoomUploadQueueStore(deps.uploadDao),
                media = ContentResolverMediaSource(applicationContext),
            )
            if (deps.uploadDao.readyCount(now) > 0) tryStartForeground(deps, 0, 0)

            var lastNotified = 0L
            val result = engine.runQueue(isStopped = { isStopped }) { p ->
                setProgress(workDataOf("sent" to p.bytesSent, "total" to p.bytesTotal))
                val t = System.currentTimeMillis()
                if (t - lastNotified >= NOTIFY_INTERVAL_MS || p.bytesSent >= p.bytesTotal) {
                    lastNotified = t
                    tryStartForeground(deps, p.bytesSent, p.bytesTotal)
                }
            }
            summary = result
            if (!result.unauthorized && !isStopped) engine.pollHub()
        } catch (e: UploadEngine.UnauthorizedException) {
            summary = RunSummary(0, 0, 0, stoppedEarly = true, unauthorized = true)
        } catch (e: CancellationException) {
            throw e // stopped by WorkManager: the finally block continues the work
        } catch (e: Exception) {
            crashed = true // unexpected: retried with a growing delay, never in a tight loop
        } finally {
            // Also runs when WorkManager stops the worker (the coroutine is cancelled then): work left over is
            // continued by the next run instead of waiting for the 15-minute periodic run.
            withContext(NonCancellable) { scheduleNext(deps, summary, crashed) }
        }
        return if (summary?.unauthorized == true) Result.failure() else Result.success()
    }

    private suspend fun scheduleNext(deps: SyncDependencies, summary: RunSummary?, crashed: Boolean) {
        runCatching {
            if (summary?.unauthorized == true) {
                // 401/403: tell the user to pair again; no automatic retries until then.
                deps.settings.setBackupAuthRejected(true)
                return@runCatching
            }
            val now = System.currentTimeMillis()
            val current = deps.settings.backup.first()
            val failures = BackupContinuation.failuresAfter(
                previous = inputData.getInt(BackupScheduler.KEY_FAILURES, 0),
                crashed = crashed,
                stoppedBySystem = isStopped,
                summary = summary,
            )
            val next = BackupContinuation.decide(
                enabled = current.enabled,
                paired = deps.session.api != null,
                stoppedBySystem = isStopped,
                summary = summary,
                readyNow = deps.uploadDao.readyCount(now) > 0,
                earliestPendingAtMs = deps.uploadDao.earliestPendingAttempt(),
                nowMs = now,
                crashed = crashed,
                consecutiveFailures = failures,
            )
            when (next) {
                NextRun.None -> Unit
                NextRun.Soon -> deps.backupScheduler.continueLater(current, tags, failures = failures)
                is NextRun.After -> deps.backupScheduler.continueLater(current, tags, next.delayMs, failures)
            }
        }
    }

    /**
     * Shows the ongoing "Backing up" notification as a dataSync foreground service. Android 12+ may refuse to start
     * a foreground service from the background; the upload then continues as ordinary background work (and is
     * continued by the next run if WorkManager stops it).
     */
    private suspend fun tryStartForeground(deps: SyncDependencies, sent: Long, total: Long) {
        val remaining = runCatching { deps.uploadDao.readyCount(Long.MAX_VALUE) }.getOrDefault(0)
        try {
            setForeground(BackupNotifications.foregroundInfo(applicationContext, sent, total, remaining))
        } catch (_: IllegalStateException) {
        } catch (_: SecurityException) {
        }
    }

    override suspend fun getForegroundInfo(): ForegroundInfo =
        BackupNotifications.foregroundInfo(applicationContext, 0, 0, 0)

    private companion object {
        const val NOTIFY_INTERVAL_MS = 1_000L
    }
}

/** Current network/power state, for the Backup screen's "waiting for…" line. Read-only. */
object DeviceConditionsProbe {
    fun read(context: Context): DeviceConditions {
        val cm = context.getSystemService(android.net.ConnectivityManager::class.java)
        val caps = runCatching { cm?.getNetworkCapabilities(cm.activeNetwork) }.getOrNull()
        val connected = caps?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        val unmetered = connected && caps?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == true
        val bm = context.getSystemService(android.os.BatteryManager::class.java)
        val charging = bm?.isCharging == true
        val level = bm?.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: 100
        return DeviceConditions(connected = connected, unmetered = unmetered, charging = charging, batteryLow = level in 0..15)
    }
}

/** Backup notifications. They never contain photo previews or file names. */
object BackupNotifications {
    const val CHANNEL = "backup"
    private const val ONGOING_ID = 4101

    fun ensureChannel(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, context.getString(R.string.backup_channel_name), NotificationManager.IMPORTANCE_LOW).apply {
                    description = context.getString(R.string.backup_channel_description)
                    setShowBadge(false)
                },
            )
        }
    }

    /** [remaining]: items still queued (a count only: no previews, no file names). */
    fun foregroundInfo(context: Context, sent: Long, total: Long, remaining: Int): ForegroundInfo {
        ensureChannel(context)
        val progress = if (total > 0) ((sent * 100) / total).toInt() else 0
        val text = if (remaining > 0) {
            context.resources.getQuantityString(R.plurals.backup_ongoing_remaining, remaining, remaining)
        } else {
            context.getString(R.string.backup_ongoing_text)
        }
        val notification = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_backup)
            .setContentTitle(context.getString(R.string.backup_ongoing_title))
            .setContentText(text)
            .setProgress(100, progress, total <= 0)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .build()
        return ForegroundInfo(ONGOING_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
    }

    fun canPost(context: Context): Boolean =
        Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    fun notificationsEnabled(context: Context): Boolean =
        canPost(context) && NotificationManagerCompat.from(context).areNotificationsEnabled()
}
