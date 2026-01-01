// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.designsystem

import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.PopupProperties
import androidx.compose.ui.window.SecureFlagPolicy

/**
 * Dialogs, modal bottom sheets, menus and popups are separate windows: the activity's FLAG_SECURE does not cover
 * them, so without these properties their content (album covers, photo metadata, pairing details) could appear in
 * screenshots, screen recordings and the Recents preview. Every such window in the app must use one of these
 * (enforced by SecureWindowsInvariantTest).
 */
val SecureDialogProperties: DialogProperties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn)

/** material3 DatePickerDialog sizes itself; its own default turns the platform width off. Keep that. */
val SecureDatePickerDialogProperties: DialogProperties =
    DialogProperties(usePlatformDefaultWidth = false, securePolicy = SecureFlagPolicy.SecureOn)

@OptIn(ExperimentalMaterial3Api::class)
val SecureSheetProperties: ModalBottomSheetProperties = ModalBottomSheetProperties(securePolicy = SecureFlagPolicy.SecureOn)

/** For DropdownMenu / Popup if one is ever added. Menus are focusable by default; keep that. */
val SecurePopupProperties: PopupProperties = PopupProperties(focusable = true, securePolicy = SecureFlagPolicy.SecureOn)
