// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.data

import app.cloudbridge.android.core.network.CaPinning
import app.cloudbridge.android.core.network.PairingInfo
import app.cloudbridge.android.core.security.AesGcmCipher
import app.cloudbridge.android.core.security.CredentialStore
import app.cloudbridge.android.core.security.EncryptedFileStore
import app.cloudbridge.android.core.security.PairingKeySlot
import app.cloudbridge.android.core.security.PendingStepUpKey
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.util.concurrent.TimeUnit
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import javax.crypto.KeyGenerator

/**
 * Review NEW-6: a new step-up key is committed only when the hub accepts the pairing. A failed pairing discards it
 * and keeps the previous one. Real TLS with a test CA; synthetic data only.
 */
class PairingStepUpTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val server = MockWebServer()
    private val ca = HeldCertificate.Builder().certificateAuthority(0).commonName("CloudBridge Test CA").build()
    private val leaf = HeldCertificate.Builder().commonName("hub").addSubjectAlternativeName("localhost")
        .addSubjectAlternativeName("127.0.0.1").signedBy(ca).build()

    @After
    fun tearDown() = server.shutdown()

    private fun start() {
        server.useHttps(HandshakeCertificates.Builder().heldCertificate(leaf, ca.certificate).build().sslSocketFactory(), false)
        server.start()
    }

    private fun store(): CredentialStore {
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        return CredentialStore(EncryptedFileStore(File(tmp.root, "creds-${System.nanoTime()}.bin"), AesGcmCipher { key }, "aad".toByteArray()))
    }

    private fun info() = PairingInfo(server.hostName, server.port, "ABCDEFGHJK", CaPinning.sha256Hex(ca.certificate.encoded))

    @Test
    fun keyCommitFailure_failsThePairing_savesNoCredentials_andDiscardsTheKey() = runTest {
        for (commit in listOf<(PendingStepUpKey) -> Boolean>({ false }, { throw IllegalStateException("keystore") })) {
            val fresh = MockWebServer()
            fresh.useHttps(HandshakeCertificates.Builder().heldCertificate(leaf, ca.certificate).build().sslSocketFactory(), false)
            fresh.start()
            fresh.enqueue(MockResponse().setBody(ca.certificatePem()))
            fresh.enqueue(MockResponse().setResponseCode(201).setBody("""{"client_id":"c1","role":"device","token":"t0k"}"""))
            val creds = store()
            val discarded = mutableListOf<String>()
            try {
                PairingRepository(creds, stepUpGenerate = { key("c1") }, stepUpCommit = commit, stepUpDiscard = { discarded += it.alias })
                    .pair(PairingInfo(fresh.hostName, fresh.port, "ABCDEFGHJK", CaPinning.sha256Hex(ca.certificate.encoded)), "Phone", "0.2.1")
                fail("a pairing whose key can't be kept must fail")
            } catch (_: PairingFailure.KeyNotSaved) {
            }
            assertEquals("no token without its key", null, creds.current)
            assertEquals(listOf("c1"), discarded)
            fresh.shutdown()
        }
    }

    @Test
    fun success_commitsTheNewKey_andSendsItsPublicKey() = runTest {
        start()
        server.enqueue(MockResponse().setBody(ca.certificatePem()))
        server.enqueue(MockResponse().setResponseCode(201).setBody("""{"client_id":"c1","role":"device","token":"t0k"}"""))
        val outcomes = mutableListOf<Pair<String, Boolean>>()
        PairingRepository(store(), stepUpGenerate = { key("a1") }, stepUpCommit = { k -> outcomes += k.alias to true; true }, stepUpDiscard = { k -> outcomes += k.alias to false })
            .pair(info(), "Phone", "0.2.0")
        server.takeRequest() // CA
        assertTrue(server.takeRequest().body.readUtf8().contains(""""stepup_public_key":"U1BLSQ==""""))
        assertEquals("exactly this attempt's key is committed", listOf("a1" to true), outcomes)
    }

    /** "SPKI" stands in for the DER; base64 "U1BLSQ==". */
    private fun key(alias: String) = PendingStepUpKey(alias, "SPKI".toByteArray())

    @Test
    fun concurrentPairing_secondCallIsRefused_andNeverReachesTheHub() = runTest {
        start()
        server.enqueue(MockResponse().setBody(ca.certificatePem()))
        server.enqueue(
            MockResponse().setResponseCode(201).setBody("""{"client_id":"c1","role":"device","token":"t0k"}""")
                .setBodyDelay(300, TimeUnit.MILLISECONDS),
        )
        val outcomes = mutableListOf<Pair<String, Boolean>>()
        var n = 0
        val repo = PairingRepository(store(), stepUpGenerate = { key("k${++n}") }, stepUpCommit = { k -> outcomes += k.alias to true; true }, stepUpDiscard = { k -> outcomes += k.alias to false })
        val first = async { repo.pair(info(), "Phone", "0.2.1") }
        runCurrent() // the first call holds the lock and is suspended on I/O
        try {
            repo.pair(info(), "Phone", "0.2.1")
            fail("a second concurrent pairing must be refused")
        } catch (_: PairingFailure.InProgress) {
        }
        first.await()
        assertEquals("only one key generated, and it was committed", listOf("k1" to true), outcomes)
        assertEquals("CA fetch + one pair request only", 2, server.requestCount)
    }

    @Test
    fun failure_discardsTheNewKey_keepingThePreviousOne() = runTest {
        start()
        server.enqueue(MockResponse().setBody(ca.certificatePem()))
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":{"code":"unauthorized","message":"bad code"}}"""))
        val outcomes = mutableListOf<Pair<String, Boolean>>()
        try {
            PairingRepository(store(), stepUpGenerate = { key("a2") }, stepUpCommit = { k -> outcomes += k.alias to true; true }, stepUpDiscard = { k -> outcomes += k.alias to false })
                .pair(info(), "Phone", "0.2.0")
            fail("pairing must fail")
        } catch (_: PairingFailure.CodeRejected) {
        }
        assertEquals("only this attempt's key is discarded", listOf("a2" to false), outcomes)
    }

    /** A build type's extra pairing key (CloudBridge Beta: the Hidden album key), recording every call. */
    private class RecordingSlot(
        private val failGenerate: Boolean = false,
        private val commitResult: Boolean = true,
    ) : PairingKeySlot {
        val events = mutableListOf<String>()
        override fun generatePending(): PendingStepUpKey {
            events += "generate"
            if (failGenerate) throw IllegalStateException("no strong biometric enrolled")
            return PendingStepUpKey("cloudbridge_private_01", "PRIV".toByteArray())
        }
        override fun commit(key: PendingStepUpKey): Boolean { events += "commit:${key.alias}"; return commitResult }
        override fun discard(key: PendingStepUpKey) { events += "discard:${key.alias}" }
        override fun delete() { events += "delete" }
        override fun cleanupOrphans(): Int = 0
    }

    private fun repoWith(slot: PairingKeySlot?, commitStepUp: Boolean = true, outcomes: MutableList<Pair<String, Boolean>> = mutableListOf()) =
        PairingRepository(
            store(),
            stepUpGenerate = { key("s1") },
            stepUpCommit = { k -> outcomes += k.alias to true; commitStepUp },
            stepUpDiscard = { k -> outcomes += k.alias to false },
            extraKey = slot,
        )

    @Test
    fun extraKey_isSentSeparately_andCommittedWithThePairing() = runTest {
        start()
        server.enqueue(MockResponse().setBody(ca.certificatePem()))
        server.enqueue(MockResponse().setResponseCode(201).setBody("""{"client_id":"c1","role":"device","token":"t0k"}"""))
        val slot = RecordingSlot()
        repoWith(slot).pair(info(), "Phone", "0.4.0")
        server.takeRequest()
        val body = server.takeRequest().body.readUtf8()
        assertTrue(body.contains(""""stepup_public_key":"U1BLSQ==""""))
        assertTrue("base64 of PRIV", body.contains(""""private_gallery_public_key":"UFJJVg==""""))
        assertEquals(listOf("generate", "commit:cloudbridge_private_01"), slot.events)
    }

    @Test
    fun extraKeyImpossible_pairsWithoutIt_andDeletesAnyOldOne() = runTest {
        start()
        server.enqueue(MockResponse().setBody(ca.certificatePem()))
        server.enqueue(MockResponse().setResponseCode(201).setBody("""{"client_id":"c1","role":"device","token":"t0k"}"""))
        val slot = RecordingSlot(failGenerate = true)
        val creds = repoWith(slot).pair(info(), "Phone", "0.4.0")
        assertEquals("t0k", creds.token)
        server.takeRequest()
        assertFalse(server.takeRequest().body.readUtf8().contains("private_gallery_public_key"))
        assertEquals(listOf("generate", "delete"), slot.events)
    }

    @Test
    fun extraKeyNotKept_stillPairs_andLeavesNoKey() = runTest {
        start()
        server.enqueue(MockResponse().setBody(ca.certificatePem()))
        server.enqueue(MockResponse().setResponseCode(201).setBody("""{"client_id":"c1","role":"device","token":"t0k"}"""))
        val slot = RecordingSlot(commitResult = false)
        assertEquals("t0k", repoWith(slot).pair(info(), "Phone", "0.4.0").token)
        assertEquals(listOf("generate", "commit:cloudbridge_private_01", "delete"), slot.events)
    }

    @Test
    fun failedPairing_discardsTheExtraKeyToo() = runTest {
        start()
        server.enqueue(MockResponse().setBody(ca.certificatePem()))
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":{"code":"unauthorized","message":"bad code"}}"""))
        val slot = RecordingSlot()
        val outcomes = mutableListOf<Pair<String, Boolean>>()
        try {
            repoWith(slot, outcomes = outcomes).pair(info(), "Phone", "0.4.0")
            fail("pairing must fail")
        } catch (_: PairingFailure.CodeRejected) {
        }
        assertEquals(listOf("generate", "discard:cloudbridge_private_01"), slot.events)
        assertEquals(listOf("s1" to false), outcomes)
    }

    @Test
    fun stepUpNotSaved_failsThePairing_andDiscardsTheExtraKey() = runTest {
        start()
        server.enqueue(MockResponse().setBody(ca.certificatePem()))
        server.enqueue(MockResponse().setResponseCode(201).setBody("""{"client_id":"c1","role":"device","token":"t0k"}"""))
        val slot = RecordingSlot()
        try {
            repoWith(slot, commitStepUp = false).pair(info(), "Phone", "0.4.0")
            fail("a pairing whose step-up key can't be kept must fail")
        } catch (_: PairingFailure.KeyNotSaved) {
        }
        assertEquals(listOf("generate", "discard:cloudbridge_private_01"), slot.events)
    }

    @Test
    fun stableBuild_noSlot_sendsNoExtraKey() = runTest {
        start()
        server.enqueue(MockResponse().setBody(ca.certificatePem()))
        server.enqueue(MockResponse().setResponseCode(201).setBody("""{"client_id":"c1","role":"device","token":"t0k"}"""))
        repoWith(null).pair(info(), "Phone", "0.4.0")
        server.takeRequest()
        assertFalse(server.takeRequest().body.readUtf8().contains("private_gallery_public_key"))
    }

    @Test
    fun noKeyPossible_pairsWithoutIt_andReportsNoOutcome() = runTest {
        start()
        server.enqueue(MockResponse().setBody(ca.certificatePem()))
        server.enqueue(MockResponse().setResponseCode(201).setBody("""{"client_id":"c1","role":"device","token":"t0k"}"""))
        val outcomes = mutableListOf<Boolean>()
        var oldKeyDeleted = false
        PairingRepository(
            store(),
            stepUpGenerate = { throw IllegalStateException("no secure lock screen") },
            stepUpCommit = { outcomes += true; true },
            stepUpDiscard = { outcomes += false },
            onPairedWithoutStepUp = { oldKeyDeleted = true },
        ).pair(info(), "Phone", "0.2.0")
        server.takeRequest()
        assertFalse(server.takeRequest().body.readUtf8().contains("stepup_public_key"))
        assertTrue(outcomes.isEmpty())
        assertTrue("L6: an old key must not survive a pairing without one", oldKeyDeleted)
    }
}
