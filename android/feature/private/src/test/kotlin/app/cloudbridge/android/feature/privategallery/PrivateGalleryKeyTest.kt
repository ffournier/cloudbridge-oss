// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.privategallery

import android.security.keystore.KeyProperties
import app.cloudbridge.android.core.network.HubHttpException
import app.cloudbridge.android.core.security.StepUpKeyRing
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec

/**
 * The Hidden album key (project decision): strong biometric only, per use, invalidated by a new enrolment,
 * registered at pairing; an unusable key means "pair again", never a fallback.
 */
class PrivateGalleryKeyTest {

    // ---- key specification --------------------------------------------------------------------------------------
    private class RecordingSink : PrivateKeySpecSink {
        val calls = mutableListOf<String>()
        var authRequired: Boolean? = null
        var timeout: Int? = null
        var authenticators: Int? = null
        var invalidated: Boolean? = null
        var strongBox: Boolean? = null
        override fun signingKey(curve: String, digest: String) { calls += "key:$curve:$digest" }
        override fun userAuthenticationRequired(required: Boolean) { authRequired = required; calls += "authRequired" }
        override fun userAuthenticationParameters(timeoutSeconds: Int, authenticators: Int) {
            timeout = timeoutSeconds; this.authenticators = authenticators; calls += "authParams"
        }
        override fun invalidatedByBiometricEnrollment(invalidated: Boolean) { this.invalidated = invalidated; calls += "invalidated" }
        override fun strongBoxBacked(strongBox: Boolean) { this.strongBox = strongBox; calls += "strongBox" }
    }

    @Test
    fun keySpec_isStrongBiometricOnly_perUse_andInvalidatedByEnrolment() {
        for (strongBox in listOf(true, false)) {
            val sink = RecordingSink()
            PrivateKeySpec.configure(sink, strongBox)
            assertEquals(true, sink.authRequired)
            assertEquals("per use: no validity window", 0, sink.timeout)
            assertEquals("strong biometric and nothing else", KeyProperties.AUTH_BIOMETRIC_STRONG, sink.authenticators)
            assertEquals("never the device credential", 0, sink.authenticators!! and KeyProperties.AUTH_DEVICE_CREDENTIAL)
            assertEquals(true, sink.invalidated)
            assertEquals(strongBox, sink.strongBox)
            assertEquals(listOf("key:secp256r1:SHA-256", "authRequired", "authParams", "invalidated", "strongBox"), sink.calls)
        }
        // The constants the spec uses (compile-time values of android.security.keystore.KeyProperties).
        assertEquals(2, PrivateKeySpec.KEY_AUTHENTICATORS)
        assertEquals(0, PrivateKeySpec.AUTH_TIMEOUT_SECONDS)
        // The prompt allows exactly androidx BIOMETRIC_STRONG (0x0F), not DEVICE_CREDENTIAL (0x8000) or weak (0xFF).
        assertEquals(androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_STRONG, PrivateAuth.AUTHENTICATORS)
        assertEquals(0, PrivateAuth.AUTHENTICATORS and androidx.biometric.BiometricManager.Authenticators.DEVICE_CREDENTIAL)
    }

    // ---- ring ------------------------------------------------------------------------------------------------------
    private class FakeBackend(vararg preexisting: String) : PrivateKeyBackend {
        val keys = LinkedHashMap<String, ByteArray>()
        val invalidated = HashSet<String>()
        var failGenerate = false
        init { preexisting.forEach { keys[it] = newKey() } }
        override fun aliases() = keys.keys.toList()
        override fun contains(alias: String) = alias in keys
        override fun generate(alias: String): ByteArray {
            if (failGenerate) throw java.security.InvalidAlgorithmParameterException("no strong biometric enrolled")
            return newKey().also { keys[alias] = it }
        }
        override fun delete(alias: String) { keys.remove(alias); invalidated.remove(alias) }
        override fun probe(alias: String) = when {
            alias !in keys -> PrivateKeyState.MISSING
            alias in invalidated -> PrivateKeyState.INVALIDATED
            else -> PrivateKeyState.READY
        }

        companion object {
            fun newKey(): ByteArray =
                KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair().public.encoded
        }
    }

    private class FakePointer(var stored: String? = null) : PrivateKeyPointer {
        override fun active() = stored
        override fun setActive(alias: String?) { stored = alias }
    }

    private val credentials = "cloudbridge.hub.credentials.v1"
    private val stepUp = "cloudbridge_stepup_0011223344556677"

    @Test
    fun ring_commitsOnlyItsOwnKey_andNeverTouchesStepUpOrCredentialKeys() {
        val backend = FakeBackend(credentials, stepUp, "cloudbridge_private_dead")
        val pointer = FakePointer()
        val ring = PrivateKeyRing(backend, pointer)
        assertEquals(PrivateKeyState.MISSING, ring.state())
        val a = ring.generatePending()
        val b = ring.generatePending()
        assertTrue(a.alias.startsWith(PrivateKeySpec.ALIAS_PREFIX))
        assertFalse("a Hidden album alias is never a step-up alias", StepUpKeyRing.isStepUpAlias(a.alias))
        ring.discard(b)
        assertTrue(ring.commit(a))
        assertEquals(a.alias, pointer.stored)
        assertEquals(PrivateKeyState.READY, ring.state())
        assertEquals(setOf(credentials, stepUp, a.alias), backend.keys.keys)
        // A foreign alias can never be committed or discarded through the ring.
        val foreign = app.cloudbridge.android.core.security.PendingStepUpKey(stepUp, ByteArray(1))
        assertFalse(ring.commit(foreign))
        ring.discard(foreign)
        assertTrue(stepUp in backend.keys)
    }

    @Test
    fun ring_invalidatedKey_isReportedAndStaysUnusable_untilANewPairingReplacesIt() {
        val backend = FakeBackend()
        val ring = PrivateKeyRing(backend, FakePointer())
        val first = ring.generatePending().also { assertTrue(ring.commit(it)) }
        backend.invalidated += first.alias          // a fingerprint was enrolled
        assertEquals(PrivateKeyState.INVALIDATED, ring.state())
        assertEquals(PrivateAvailability.KEY_INVALIDATED, PrivateAuth.availabilityOf(ring.state()))
        // Re-pairing: a new key replaces it; the invalidated one is deleted.
        val second = ring.generatePending()
        assertTrue(ring.commit(second))
        assertEquals(PrivateKeyState.READY, ring.state())
        assertFalse(first.alias in backend.keys)
    }

    @Test
    fun ring_deleteAndOrphanCleanup() {
        val backend = FakeBackend(stepUp)
        val pointer = FakePointer()
        val ring = PrivateKeyRing(backend, pointer)
        val active = ring.generatePending().also { ring.commit(it) }
        backend.keys["cloudbridge_private_crashed01"] = FakeBackend.newKey()
        val running = ring.generatePending()
        assertEquals(1, ring.cleanupOrphans())
        assertEquals(setOf(stepUp, active.alias, running.alias), backend.keys.keys)
        ring.delete()
        assertNull(pointer.stored)
        assertEquals(PrivateKeyState.MISSING, ring.state())
        assertEquals(PrivateAvailability.NO_PRIVATE_KEY, PrivateAuth.availabilityOf(ring.state()))
        assertEquals(setOf(stepUp), backend.keys.keys)
    }

    @Test
    fun ring_generationFailure_propagates_soThePairingGoesOnWithoutTheKey() {
        val backend = FakeBackend().apply { failGenerate = true }
        val ring = PrivateKeyRing(backend, FakePointer())
        try {
            ring.generatePending()
            throw AssertionError("generation must fail without an enrolled strong biometric")
        } catch (_: java.security.GeneralSecurityException) {
        }
        assertEquals(PrivateKeyState.MISSING, ring.state())
    }

    @Test
    fun availability_mapsEveryKeyState() {
        assertEquals(PrivateAvailability.AVAILABLE, PrivateAuth.availabilityOf(PrivateKeyState.READY))
        assertEquals(PrivateAvailability.NO_PRIVATE_KEY, PrivateAuth.availabilityOf(PrivateKeyState.MISSING))
        assertEquals(PrivateAvailability.KEY_INVALIDATED, PrivateAuth.availabilityOf(PrivateKeyState.INVALIDATED))
    }

    // ---- unlock with an unusable key: re-pair, no fallback ----------------------------------------------------------
    private class FakeAuth(private val challengeFailure: Exception? = null) : PrivateAuthApi {
        var opens = 0
        override suspend fun challenge(): PrivateChallenge {
            challengeFailure?.let { throw it }
            return PrivateChallenge("n".repeat(43))
        }
        override suspend fun openSession(challenge: PrivateChallenge, signatureDer: ByteArray): PrivateSessionGrant {
            opens++
            throw IllegalStateException("never reached in these tests")
        }
        override suspend fun closeSession(grant: PrivateSessionGrant) = Unit
    }

    @Test
    fun unusableKey_refusesWithRepair_andNeverOpensASession() = runTest {
        for (state in listOf(PrivateKeyState.INVALIDATED, PrivateKeyState.MISSING)) {
            val auth = FakeAuth()
            var signs = 0
            val r = PrivateSessionOpener(auth, "client1") { signs++; throw PrivateKeyUnusableException(state) }.open()
            r as UnlockResult.Refused
            assertTrue(r.repairRequired)
            assertTrue(r.message.contains("Pair this phone again"))
            // One text for the stable app and CloudBridge Beta (both ship the Hidden album since 0.4.0).
            assertTrue(!r.message.contains("Beta"))
            assertEquals(state == PrivateKeyState.INVALIDATED, r.message.contains("fingerprint or face was added"))
            assertEquals(1, signs)
            assertEquals("no session request without a signature", 0, auth.opens)
        }
    }

    @Test
    fun hubWithoutAKeyForThisDevice_meansRepair() = runTest {
        val auth = FakeAuth(HubHttpException(403, PRIVATE_KEY_REQUIRED, "pair again", null))
        var prompted = false
        val r = PrivateSessionOpener(auth, "client1") { prompted = true; byteArrayOf(1) }.open()
        r as UnlockResult.Refused
        assertTrue(r.repairRequired)
        assertFalse("no biometric prompt when the hub has no key", prompted)
        assertEquals(PrivateDenial.REPAIR_REQUIRED, PrivateHubClient.denialOf(403, PRIVATE_KEY_REQUIRED))
        assertEquals(PrivateDenial.FORBIDDEN, PrivateHubClient.denialOf(403, "stepup_failed"))
        assertTrue(PrivateSessionOpener.needsRepair(PrivateDeniedException(PrivateDenial.REPAIR_REQUIRED)))
        assertFalse(PrivateSessionOpener.needsRepair(PrivateDeniedException(PrivateDenial.FORBIDDEN)))
        assertFalse(PrivateSessionOpener.needsRepair(HubHttpException(403, "forbidden", "x", null)))
    }

    @Test
    fun cancelledPrompt_isNotARepair() = runTest {
        val r = PrivateSessionOpener(FakeAuth(), "client1") { null }.open()
        assertEquals(UnlockResult.Cancelled, r)
    }

    @Test
    fun depsWithoutAKeyStore_reportMissing() {
        val deps = PrivateGalleryDeps.of(connection = { null }, key = null)
        assertEquals(PrivateKeyState.MISSING, deps.keyState())
        assertEquals(PrivateAvailability.NO_PRIVATE_KEY, PrivateAuth.availabilityOf(deps.keyState()))
    }
}
