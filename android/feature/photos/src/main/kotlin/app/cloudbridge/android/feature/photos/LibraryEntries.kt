// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.photos

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.vector.ImageVector

/**
 * An extra row at the top of the Albums sheet, supplied by the app shell for its build variant (empty by default).
 * Entries open their own destination; they carry no assets, thumbnails or counts, so nothing about what they lead to
 * is shown in the ordinary library.
 */
@Immutable
class LibraryEntry(val key: String, val label: String, val icon: ImageVector, val onOpen: () -> Unit)

/** Provided by the app shell; the photos feature only renders what it is given. */
val LocalLibraryEntries = staticCompositionLocalOf<List<LibraryEntry>> { emptyList() }
