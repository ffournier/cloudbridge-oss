// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.settings

import app.cloudbridge.android.core.data.visibility.VisibilityPolicy
import app.cloudbridge.android.core.data.visibility.VisibilityPolicy.BALANCED
import app.cloudbridge.android.core.data.visibility.VisibilityPolicy.EXTENDED
import app.cloudbridge.android.core.data.visibility.VisibilityPolicy.STRICT
import app.cloudbridge.android.core.network.HubHttpException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64

/** Review M3: tightening is a plain PUT; relaxing needs consent (Extended), a hub nonce and a step-up signature. */
class VisibilityPolicyChangerTest {

    /** Stands in for the Keystore key behind BiometricPrompt: a software P-256 key, so signatures are real. */
    private class FakeSigner(private val approve: Boolean, private val hasKey: Boolean = true) : StepUpSigner {
        val keys = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        val signed = mutableListOf<String>()
        override fun isAvailable() = hasKey
        override suspend fun sign(payload: ByteArray): ByteArray? {
            if (!approve) return null
            signed += payload.toString(Charsets.UTF_8)
            return Signature.getInstance("SHA256withECDSA").apply { initSign(keys.private); update(payload) }.sign()
        }
    }

    private class FakeConsent(private val result: Boolean) : ExtendedRiskConsent {
        var calls = 0
        override suspend fun confirm(): Boolean { calls++; return result }
    }

    private data class Put(val policy: VisibilityPolicy, val consent: Boolean, val nonce: String?, val signature: String?)

    private class FakeGateway(var hubWindowS: Long?, var windowError: Exception? = null) : VisibilityPolicyGateway {
        val puts = mutableListOf<Put>()
        var challenges = 0
        var resyncs = 0
        var putError: Exception? = null
        override suspend fun resync() { resyncs++ }
        override suspend fun currentWindowS(): Long? { windowError?.let { throw it }; return hubWindowS }
        override suspend fun challenge(): String { challenges++; return "nonce-$challenges" }
        override suspend fun put(policy: VisibilityPolicy, extendedConsent: Boolean, nonce: String?, signature: String?) {
            putError?.let { throw it }
            puts += Put(policy, extendedConsent, nonce, signature)
        }
    }

    @Test
    fun tightening_isAPlainPut_withNoPromptChallengeOrSignature() = runTest {
        for ((hubWindow, target) in listOf(604_800L to BALANCED, 604_800L to STRICT, 86_400L to STRICT, null to STRICT)) {
            val gw = FakeGateway(hubWindow)
            val signer = FakeSigner(approve = false)
            val consent = FakeConsent(false)
            assertEquals(PolicyChangeResult.Applied(target), VisibilityPolicyChanger(gw).change(null, target, signer, consent))
            assertEquals(Put(target, false, null, null), gw.puts.single())
            assertEquals(0, gw.challenges)
            assertTrue(signer.signed.isEmpty())
            assertEquals(0, consent.calls)
        }
    }

    @Test
    fun relaxing_signsTheHubNonce_andPutsNonceAndSignature() = runTest {
        val gw = FakeGateway(hubWindowS = 900)
        val signer = FakeSigner(approve = true)
        val r = VisibilityPolicyChanger(gw).change(STRICT, BALANCED, signer, FakeConsent(false))
        assertEquals(PolicyChangeResult.Applied(BALANCED, reverifying = true), r)
        assertEquals(listOf("cloudbridge-relax:v1:balanced:nonce-1"), signer.signed)
        val put = gw.puts.single()
        assertEquals("nonce-1", put.nonce)
        // The hub can verify it with the public key sent at pairing.
        val ok = Signature.getInstance("SHA256withECDSA").apply {
            initVerify(signer.keys.public)
            update("cloudbridge-relax:v1:balanced:nonce-1".toByteArray(Charsets.UTF_8))
        }.verify(Base64.getDecoder().decode(put.signature))
        assertTrue(ok)
    }

    @Test
    fun relaxing_withoutASignature_sendsNothing_andResyncs_NEW6() = runTest {
        val gw = FakeGateway(hubWindowS = 900)
        assertEquals(PolicyChangeResult.AuthenticationFailed, VisibilityPolicyChanger(gw).change(STRICT, BALANCED, FakeSigner(false), FakeConsent(true)))
        assertTrue(gw.puts.isEmpty())
        assertEquals("a cancelled prompt triggers a sync", 1, gw.resyncs)
    }

    @Test
    fun noStepUpKey_canOnlyTighten_NEW6() = runTest {
        val gw = FakeGateway(hubWindowS = 900)
        val noKey = FakeSigner(approve = true, hasKey = false)
        val consent = FakeConsent(true)
        assertEquals(PolicyChangeResult.StepUpUnavailable, VisibilityPolicyChanger(gw).change(STRICT, EXTENDED, noKey, consent))
        assertTrue("no consent, challenge or PUT", consent.calls == 0 && gw.challenges == 0 && gw.puts.isEmpty())
        assertTrue(ONLY_TIGHTEN_MESSAGE.contains("only tighten privacy"))
        // Tightening still works without a key.
        val tight = FakeGateway(hubWindowS = 604_800)
        assertEquals(PolicyChangeResult.Applied(STRICT), VisibilityPolicyChanger(tight).change(EXTENDED, STRICT, noKey, consent))
    }

    @Test
    fun relaxingIsJudgedAgainstTheHubsFreshWindow_notTheCachedPolicy() = runTest {
        // The app thinks Extended, but the hub's real window is 15 min: Balanced is a relaxation.
        val gw = FakeGateway(hubWindowS = 900)
        val signer = FakeSigner(approve = true)
        VisibilityPolicyChanger(gw).change(EXTENDED, BALANCED, signer, FakeConsent(true))
        assertEquals("nonce-1", gw.puts.single().nonce)
        // The hub's window can't be fetched: anything but Strict needs the step-up.
        val unknown = FakeGateway(hubWindowS = null, windowError = IOException("offline"))
        val denied = FakeSigner(approve = false)
        assertEquals(PolicyChangeResult.AuthenticationFailed, VisibilityPolicyChanger(unknown).change(EXTENDED, BALANCED, denied, FakeConsent(true)))
        assertTrue(unknown.puts.isEmpty())
    }

    @Test
    fun extended_requiresConsentFirst_thenTheSignature_andSendsExtendedConsent() = runTest {
        val gw = FakeGateway(hubWindowS = 86_400)
        val signer = FakeSigner(approve = true)
        assertEquals(PolicyChangeResult.ConsentDeclined, VisibilityPolicyChanger(gw).change(BALANCED, EXTENDED, signer, FakeConsent(false)))
        assertTrue("no challenge, no prompt before consent", gw.challenges == 0 && signer.signed.isEmpty() && gw.puts.isEmpty())

        val consent = FakeConsent(true)
        val r = VisibilityPolicyChanger(gw).change(BALANCED, EXTENDED, signer, consent)
        assertEquals(PolicyChangeResult.Applied(EXTENDED, reverifying = true), r)
        assertEquals(1, consent.calls)
        val put = gw.puts.single()
        assertTrue(put.consent)
        assertEquals(listOf("cloudbridge-relax:v1:extended:nonce-1"), signer.signed)
    }

    @Test
    fun hubErrors_areReportedWithoutChangingAnything() = runTest {
        val gw = FakeGateway(hubWindowS = 900).apply { putError = HubHttpException(403, "stepup_required", "no key", null) }
        val r = VisibilityPolicyChanger(gw).change(STRICT, BALANCED, FakeSigner(true), FakeConsent(true))
        assertTrue(r is PolicyChangeResult.Failed && r.message.contains("Pair it again"))

        val same = FakeGateway(hubWindowS = 86_400)
        assertEquals(PolicyChangeResult.Unchanged, VisibilityPolicyChanger(same).change(BALANCED, BALANCED, FakeSigner(true), FakeConsent(true)))
        assertNull(same.puts.firstOrNull())
    }
}
