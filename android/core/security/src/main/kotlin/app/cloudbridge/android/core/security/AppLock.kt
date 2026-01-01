// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.security

import android.app.Activity
import android.os.Build
import android.os.SystemClock
import android.view.WindowManager
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_STRONG
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_WEAK
import androidx.biometric.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import androidx.biometric.BiometricPrompt
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.coroutines.resume

/**
 * App lock state machine. Pure Kotlin: the caller reports foreground/background transitions and policy changes.
 * The app locks on cold start when enabled, and on return to foreground after [timeoutMs] in the background.
 *
 * The clock is monotonic (`elapsedRealtime`), so changing the wall clock cannot shorten the timeout.
 *
 * This is a **UI gate**, not encryption of data at rest: the background backup worker must keep using the hub
 * token while the UI is locked, so the token is protected by the Keystore key, not by the lock.
 */
class AppLockManager(private val clock: () -> Long = SystemClock::elapsedRealtime) {
    private var enabled = false
    private var timeoutMs = DEFAULT_TIMEOUT_MS
    private var backgroundedAt: Long? = null
    private var policyKnown = false

    private val _locked = MutableStateFlow(false)
    val locked: StateFlow<Boolean> = _locked.asStateFlow()

    private val _ready = MutableStateFlow(false)
    /** False until the stored policy has been applied once; the UI shows nothing sensitive before that. */
    val ready: StateFlow<Boolean> = _ready.asStateFlow()

    @Synchronized
    fun setPolicy(enabled: Boolean, timeoutMs: Long) {
        val first = !policyKnown
        policyKnown = true
        _ready.value = true
        this.enabled = enabled
        this.timeoutMs = timeoutMs.coerceAtLeast(0)
        if (!enabled) _locked.value = false
        else if (first) _locked.value = true // cold start with lock enabled
    }

    @Synchronized
    fun onBackground() {
        backgroundedAt = clock()
    }

    @Synchronized
    fun onForeground() {
        val since = backgroundedAt ?: return
        backgroundedAt = null
        if (enabled && clock() - since >= timeoutMs) _locked.value = true
    }

    @Synchronized
    fun unlock() {
        _locked.value = false
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS = 60_000L
    }
}

/** Thin wrapper over BiometricPrompt. Device credential (PIN/pattern) is accepted as an alternative. */
object BiometricGate {

    private fun authenticators(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) BIOMETRIC_STRONG or DEVICE_CREDENTIAL
        else BIOMETRIC_WEAK or DEVICE_CREDENTIAL

    fun canAuthenticate(activity: Activity): Boolean =
        BiometricManager.from(activity).canAuthenticate(authenticators()) == BiometricManager.BIOMETRIC_SUCCESS

    fun authenticate(
        activity: FragmentActivity,
        title: String,
        subtitle: String,
        onSuccess: () -> Unit,
        onError: (String) -> Unit,
    ) {
        val prompt = BiometricPrompt(
            activity,
            ContextCompat.getMainExecutor(activity),
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) = onSuccess()
                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) = onError(errString.toString())
            },
        )
        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle(title)
            .setSubtitle(subtitle)
            .setAllowedAuthenticators(authenticators())
            .build()
        prompt.authenticate(info)
    }
}

/**
 * Strong confirmation for security-relevant changes (relaxing hidden-photo protection, docs/api-reference.md §5b):
 * `BIOMETRIC_STRONG or DEVICE_CREDENTIAL`, never weak biometrics. Android 10 cannot combine those two, so there
 * only a strong biometric is accepted.
 */
object StrongAuth {
    private fun authenticators(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) BIOMETRIC_STRONG or DEVICE_CREDENTIAL else BIOMETRIC_STRONG

    fun canAuthenticate(activity: Activity): Boolean =
        BiometricManager.from(activity).canAuthenticate(authenticators()) == BiometricManager.BIOMETRIC_SUCCESS

    /** Suspends until the prompt finishes. True only on a successful authentication; cancel or error is false. */
    suspend fun authenticate(activity: FragmentActivity, title: String, subtitle: String): Boolean =
        kotlinx.coroutines.suspendCancellableCoroutine { cont ->
            if (!canAuthenticate(activity)) {
                cont.resume(false)
                return@suspendCancellableCoroutine
            }
            val prompt = BiometricPrompt(
                activity,
                ContextCompat.getMainExecutor(activity),
                object : BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                        if (cont.isActive) cont.resume(true)
                    }

                    override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                        if (cont.isActive) cont.resume(false)
                    }
                },
            )
            val builder = BiometricPrompt.PromptInfo.Builder()
                .setTitle(title)
                .setSubtitle(subtitle)
                .setAllowedAuthenticators(authenticators())
                .setConfirmationRequired(true)
            // A negative button is mandatory unless DEVICE_CREDENTIAL is allowed.
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) builder.setNegativeButtonText("Cancel")
            prompt.authenticate(builder.build())
            cont.invokeOnCancellation { runCatching { prompt.cancelAuthentication() } }
        }
}

/**
 * Owns `FLAG_SECURE` per activity. Screens acquire it while visible, and the app-lock policy can pin it for the
 * whole window; the flag is cleared only when nobody needs it, so a closing viewer cannot undo the app-lock setting.
 */
object SecureWindow {
    private class State(var holders: Int = 0, var pinned: Boolean = false, var noRecentsHolders: Int = 0)

    private val states = java.util.WeakHashMap<Activity, State>()

    @Synchronized
    fun acquire(activity: Activity) {
        states.getOrPut(activity) { State() }.holders++
        apply(activity)
    }

    @Synchronized
    fun release(activity: Activity) {
        states[activity]?.let { it.holders = (it.holders - 1).coerceAtLeast(0) }
        apply(activity)
    }

    /** Whole-window protection while app lock is enabled; also hides the app's Recents thumbnail on API 33+. */
    @Synchronized
    fun setPinned(activity: Activity, pinned: Boolean) {
        states.getOrPut(activity) { State() }.pinned = pinned
        apply(activity)
    }

    /** Disables the Recents screenshot (API 33+) while held; reference-counted like [acquire]. */
    @Synchronized
    fun acquireNoRecents(activity: Activity) {
        states.getOrPut(activity) { State() }.noRecentsHolders++
        apply(activity)
    }

    @Synchronized
    fun releaseNoRecents(activity: Activity) {
        states[activity]?.let { it.noRecentsHolders = (it.noRecentsHolders - 1).coerceAtLeast(0) }
        apply(activity)
    }

    @Synchronized
    fun isSecure(activity: Activity): Boolean = states[activity]?.let { it.pinned || it.holders > 0 } ?: false

    private fun apply(activity: Activity) {
        if (isSecure(activity)) activity.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        else activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val noRecents = states[activity]?.let { it.pinned || it.noRecentsHolders > 0 } ?: false
            activity.setRecentsScreenshotEnabled(!noRecents)
        }
    }
}

/** Disables the Recents screenshot while the calling composable is on screen (in addition to FLAG_SECURE). */
@Composable
fun NoRecentsScreenshot() {
    val activity = LocalContext.current.findActivity()
    DisposableEffect(activity) {
        activity?.let(SecureWindow::acquireNoRecents)
        onDispose { activity?.let(SecureWindow::releaseNoRecents) }
    }
}

/** Sets `FLAG_SECURE` while the calling composable is on screen (no screenshots, blank in Recents). */
@Composable
fun SecureScreen() {
    val activity = LocalContext.current.findActivity()
    DisposableEffect(activity) {
        activity?.let(SecureWindow::acquire)
        onDispose { activity?.let(SecureWindow::release) }
    }
}

tailrec fun android.content.Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is android.content.ContextWrapper -> baseContext.findActivity()
    else -> null
}
