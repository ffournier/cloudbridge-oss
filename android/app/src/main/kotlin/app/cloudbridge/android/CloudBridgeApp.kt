// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android

import android.app.Application
import android.os.StrictMode
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import app.cloudbridge.android.core.sync.BackupNotifications
import app.cloudbridge.android.core.sync.SyncDependencies
import app.cloudbridge.android.core.sync.SyncDependenciesProvider

class CloudBridgeApp : Application(), SyncDependenciesProvider {
    lateinit var container: AppContainer
        private set

    override val syncDependencies: SyncDependencies get() = container

    override fun onCreate() {
        super.onCreate()
        if (BuildConfig.DEBUG) {
            // Debug builds crash on main-thread network I/O so regressions surface immediately in testing.
            StrictMode.setThreadPolicy(
                StrictMode.ThreadPolicy.Builder().detectNetwork().penaltyLog().penaltyDeath().build(),
            )
        }
        container = AppContainer(this)
        BackupNotifications.ensureChannel(this)
        container.start()
        VisibilityWakeups.register(this) { container.visibility.reevaluate() }
        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            /** Monotonic time the app went to the background; null on cold start (that already requires a sync). */
            private var stoppedAt: Long? = null

            override fun onStart(owner: LifecycleOwner) {
                container.appLock.onForeground()
                val background = stoppedAt?.let { android.os.SystemClock.elapsedRealtime() - it } ?: 0L
                stoppedAt = null
                container.onForeground(background)
            }

            override fun onResume(owner: LifecycleOwner) = container.visibility.reevaluate()

            override fun onStop(owner: LifecycleOwner) {
                stoppedAt = android.os.SystemClock.elapsedRealtime()
                container.appLock.onBackground()
            }
        })
    }
}
