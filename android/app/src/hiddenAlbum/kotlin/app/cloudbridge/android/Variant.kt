// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android

import android.content.Context
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import app.cloudbridge.android.core.security.PairingKeySlot
import app.cloudbridge.android.feature.photos.LibraryEntry
import app.cloudbridge.android.feature.privategallery.HIDDEN_TITLE
import app.cloudbridge.android.feature.privategallery.PrivateConnection
import app.cloudbridge.android.feature.privategallery.PrivateGallery
import app.cloudbridge.android.feature.privategallery.PrivateGalleryDeps
import app.cloudbridge.android.feature.privategallery.PrivateGalleryKeyStore

/**
 * The Hidden album host (docs/api-reference.md §5a v2, docs/architecture.md), shared by the release (CloudBridge 0.4.0) and
 * beta (CloudBridge Beta) build types through the src/hiddenAlbum source set; debug has none. Its single entry point
 * is the "Hidden" row of the Albums sheet; it is not in navigation, the dashboard, shortcuts, search, widgets or
 * notifications. The hub additionally requires a session opened with the Hidden album key and its scope switch.
 *
 * The Hidden album key is created at pairing ([pairingKeySlot]) and unlocks only with a strong biometric; the
 * step-up key (which also accepts the device credential) is deliberately not handed to the Hidden album. A pairing
 * made before this build (CloudBridge 0.3.x) has no such key: the album shows its "Pair this phone again" state.
 */
internal val variantExtension: VariantExtension = HiddenAlbumVariantExtension

private object HiddenAlbumVariantExtension : VariantExtension {
    const val HIDDEN = "hidden"

    override fun libraryEntries(open: (String) -> Unit): List<LibraryEntry> =
        listOf(LibraryEntry(HIDDEN, HIDDEN_TITLE, Icons.Outlined.VisibilityOff) { open(HIDDEN) })

    override fun pairingKeySlot(context: Context): PairingKeySlot = PrivateGalleryKeyStore(context)

    @Composable
    override fun Screen(key: String, container: AppContainer, onExit: () -> Unit) {
        if (key != HIDDEN) {
            NoVariantExtension.Screen(key, container, onExit)
            return
        }
        val deps = remember(container) {
            PrivateGalleryDeps.of(
                connection = {
                    // The same pinned client (bearer + pinned CA) on LAN and over Twingate.
                    container.session.connection?.let {
                        PrivateConnection(it.api.baseUrl, it.http, it.credentials.clientId)
                    }
                },
                key = container.variantPairingKey as? PrivateGalleryKeyStore,
            )
        }
        PrivateGallery(deps, onExit)
    }
}
