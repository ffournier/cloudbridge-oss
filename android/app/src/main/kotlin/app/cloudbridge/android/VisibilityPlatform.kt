// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.SystemClock
import android.provider.Settings
import androidx.core.content.ContextCompat
import app.cloudbridge.android.core.data.visibility.VisibilityClock

/** Real time sources for the §5b age (review M1). */
class AndroidVisibilityClock(context: Context) : VisibilityClock {
    private val resolver = context.applicationContext.contentResolver

    override fun wallMs(): Long = System.currentTimeMillis()

    override fun elapsedMs(): Long = SystemClock.elapsedRealtime()

    override fun bootCount(): Int? = runCatching { Settings.Global.getInt(resolver, Settings.Global.BOOT_COUNT) }.getOrNull()
}

/**
 * Review H2: `delay()` pauses in deep sleep, so the expiry state is re-evaluated on wake-ups and clock changes too.
 * Registered at runtime (not in the manifest) for the life of the process.
 */
object VisibilityWakeups {
    val ACTIONS = listOf(Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED, Intent.ACTION_SCREEN_ON)

    fun register(context: Context, onWake: () -> Unit) {
        val filter = IntentFilter().apply { ACTIONS.forEach(::addAction) }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action in ACTIONS) onWake()
            }
        }
        // System broadcasts are still delivered to a receiver registered as not exported.
        ContextCompat.registerReceiver(context.applicationContext, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
    }
}
