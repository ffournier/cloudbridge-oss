// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.privategallery

/** Synthetic session grants for tests (the constructor is module-internal; production grants come from the hub). */
object TestGrants {
    const val TOKEN = "TESTsessionTOKENsyntheticAAAAAAAAAAAAAAAAAA" // 43 chars, base64url alphabet

    fun grant(token: String = TOKEN, scope: String = "synthetic"): PrivateSessionGrant =
        PrivateSessionGrant(token, scope, 300)
}
