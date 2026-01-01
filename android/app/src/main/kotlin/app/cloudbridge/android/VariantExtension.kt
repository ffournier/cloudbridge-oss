// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android

import android.content.Context
import androidx.compose.runtime.Composable
import app.cloudbridge.android.core.security.PairingKeySlot
import androidx.compose.runtime.LaunchedEffect
import app.cloudbridge.android.feature.photos.LibraryEntry

/**
 * Build-type specific additions to the Photos destination. Every build type provides `variantExtension` in its own
 * source set (src/debug; src/hiddenAlbum for release and beta); main code only knows this neutral interface. Debug
 * uses [NoVariantExtension]: no entries, no screens, no extra code or dependencies.
 */
internal interface VariantExtension {
    /** Extra rows for the Albums sheet. [open] switches the Photos destination to the screen with that key. */
    fun libraryEntries(open: (String) -> Unit): List<LibraryEntry>

    /**
     * The screen for [key], shown in place of the library while open. It leaves composition when the user leaves it
     * or the Photos destination, and must drop all of its state then.
     */
    @Composable
    fun Screen(key: String, container: AppContainer, onExit: () -> Unit)

    /**
     * An extra Keystore key this build type registers with the hub at pairing (next to the step-up key), or null.
     * Created once per process by [AppContainer]. Stable builds register none.
     */
    fun pairingKeySlot(context: Context): PairingKeySlot? = null
}

internal object NoVariantExtension : VariantExtension {
    override fun libraryEntries(open: (String) -> Unit): List<LibraryEntry> = emptyList()

    @Composable
    override fun Screen(key: String, container: AppContainer, onExit: () -> Unit) {
        LaunchedEffect(key) { onExit() }
    }
}
