// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec

/**
 * Regression: two concurrent pairings both used the alias "the inactive one", so the failing attempt
 * deleted the key the successful attempt had already sent to the hub. Keys are now per attempt.
 */
class StepUpKeyRingTest {

    /** In-memory Keystore stand-in with real P-256 public keys. Other apps' / CloudBridge's other aliases included. */
    private class FakeBackend(vararg preexisting: String) : StepUpKeyBackend {
        val keys = LinkedHashMap<String, ByteArray>()
        init { preexisting.forEach { keys[it] = newKey() } }
        override fun aliases() = keys.keys.toList()
        override fun contains(alias: String) = alias in keys
        override fun generate(alias: String) = newKey().also { keys[alias] = it }
        override fun delete(alias: String) { keys.remove(alias) }
        override fun publicKey(alias: String) = keys[alias]

        companion object {
            fun newKey(): ByteArray =
                KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair().public.encoded
        }
    }

    private class FakePointer(var stored: String? = null, var legacyPending: String? = null) : StepUpPointer {
        override fun active() = stored
        override fun setActive(alias: String?) { stored = alias }
        override fun clearLegacy() { legacyPending = null }
    }

    private val credentialsAlias = "cloudbridge.hub.credentials.v1"

    @Test
    fun concurrentAttempts_theFailingOneCannotDestroyTheSuccessfulOnesKey() {
        val backend = FakeBackend(credentialsAlias)
        val pointer = FakePointer()
        val ring = StepUpKeyRing(backend, pointer)
        // The exact reported sequence: attempt 1 and attempt 2 both generate before either finishes.
        val first = ring.generatePending()
        val second = ring.generatePending()
        assertNotEquals("each attempt has its own alias", first.alias, second.alias)
        ring.discard(second) // attempt 2: 401, code already consumed
        assertTrue(ring.commit(first)) // attempt 1: 201
        assertTrue(ring.hasKey())
        assertEquals(first.alias, pointer.stored)
        // The key on the phone is the one the hub received.
        assertEquals(StepUpKeyRing.sha256Hex(first.publicKeyDer), ring.publicKeySha256())
        assertTrue("the credentials key is never touched", credentialsAlias in backend.keys)
    }

    @Test
    fun commitOrder_reversed_stillLeavesTheCommittedKeyActive() {
        val backend = FakeBackend()
        val ring = StepUpKeyRing(backend, FakePointer())
        val first = ring.generatePending()
        val second = ring.generatePending()
        assertTrue(ring.commit(second))
        ring.discard(first)
        assertTrue(ring.hasKey())
        assertEquals(StepUpKeyRing.sha256Hex(second.publicKeyDer), ring.publicKeySha256())
        assertEquals(listOf(second.alias), backend.keys.keys.filter(StepUpKeyRing::isStepUpAlias))
    }

    @Test
    fun commit_deletesEveryOtherStepUpAlias_includingLegacyOnes() {
        val backend = FakeBackend(StepUpKeyRing.LEGACY_ALIAS_A, StepUpKeyRing.LEGACY_ALIAS_B, credentialsAlias, "cloudbridge_stepup_0011")
        val pointer = FakePointer(stored = StepUpKeyRing.LEGACY_ALIAS_A, legacyPending = StepUpKeyRing.LEGACY_ALIAS_B)
        val ring = StepUpKeyRing(backend, pointer)
        assertTrue("a 0.2.0 active key keeps working", ring.hasKey())
        val next = ring.generatePending()
        assertTrue(ring.commit(next))
        assertEquals(setOf(next.alias, credentialsAlias), backend.keys.keys)
        assertNull(pointer.legacyPending)
    }

    @Test
    fun discard_neverTouchesTheActiveKey() {
        val backend = FakeBackend()
        val ring = StepUpKeyRing(backend, FakePointer())
        val first = ring.generatePending()
        ring.commit(first)
        val retry = ring.generatePending()
        ring.discard(retry)
        assertTrue(ring.hasKey())
        assertEquals(StepUpKeyRing.sha256Hex(first.publicKeyDer), ring.publicKeySha256())
        // Discarding a committed handle again is harmless.
        ring.discard(first)
        assertTrue(ring.hasKey())
    }

    @Test
    fun lateCommit_ofAKeyDeletedByAnotherCommit_isRefused_andKeepsTheActiveKey() {
        val ring = StepUpKeyRing(FakeBackend(), FakePointer())
        val a = ring.generatePending()
        val b = ring.generatePending()
        assertTrue(ring.commit(a))
        assertFalse("b's key was deleted by a's commit", ring.commit(b))
        assertEquals(StepUpKeyRing.sha256Hex(a.publicKeyDer), ring.publicKeySha256())
    }

    @Test
    fun cleanupOrphans_deletesInterruptedAttempts_butNotTheActiveOrAnInFlightKey() {
        val backend = FakeBackend("cloudbridge_stepup_dead01", StepUpKeyRing.LEGACY_ALIAS_B, credentialsAlias)
        val pointer = FakePointer(legacyPending = StepUpKeyRing.LEGACY_ALIAS_B)
        val ring = StepUpKeyRing(backend, pointer)
        val active = ring.generatePending().also { ring.commit(it) }
        backend.keys["cloudbridge_stepup_dead02"] = FakeBackend.newKey() // a crash after generate
        val running = ring.generatePending()
        assertEquals(1, ring.cleanupOrphans())
        assertEquals(setOf(active.alias, running.alias, credentialsAlias), backend.keys.keys)
        assertNull(pointer.legacyPending)
    }

    @Test
    fun deleteAll_removesEveryStepUpKey_andThePointer() {
        val backend = FakeBackend(credentialsAlias)
        val pointer = FakePointer()
        val ring = StepUpKeyRing(backend, pointer)
        ring.commit(ring.generatePending())
        ring.generatePending()
        ring.deleteAll()
        assertFalse(ring.hasKey())
        assertNull(ring.publicKeySha256())
        assertNull(pointer.stored)
        assertEquals(setOf(credentialsAlias), backend.keys.keys)
    }

    @Test
    fun aliasRecognition() {
        assertTrue(StepUpKeyRing.isStepUpAlias("cloudbridge_stepup"))
        assertTrue(StepUpKeyRing.isStepUpAlias("cloudbridge_stepup_next"))
        assertTrue(StepUpKeyRing.isStepUpAlias("cloudbridge_stepup_a1b2c3d4e5f60718"))
        assertFalse(StepUpKeyRing.isStepUpAlias("cloudbridge.hub.credentials.v1"))
        assertFalse(StepUpKeyRing.isStepUpAlias("cloudbridge_stepupx"))
    }
}
