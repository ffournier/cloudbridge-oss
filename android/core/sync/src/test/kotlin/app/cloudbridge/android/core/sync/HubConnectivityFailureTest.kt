// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.sync

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException

/** "Wait for the hub" (no attempt consumed) is for real connectivity failures only, never for a TLS or pin failure. */
class HubConnectivityFailureTest {
    @Test
    fun connectivityFailuresWaitForTheHub() {
        assertTrue(isHubConnectivityFailure(ConnectException("refused")))
        assertTrue(isHubConnectivityFailure(SocketTimeoutException("slow")))
    }

    @Test
    fun tlsFailuresAreCountedRetries() {
        assertFalse(isHubConnectivityFailure(SSLHandshakeException("PKIX path building failed")))
        val refusedAfterPin = ConnectException("refused").apply { addSuppressed(SSLPeerUnverifiedException("pin")) }
        assertFalse(isHubConnectivityFailure(refusedAfterPin))
    }

    @Test
    fun localReadErrorsAreCountedRetries() {
        assertFalse(isHubConnectivityFailure(IOException("file truncated")))
    }
}
