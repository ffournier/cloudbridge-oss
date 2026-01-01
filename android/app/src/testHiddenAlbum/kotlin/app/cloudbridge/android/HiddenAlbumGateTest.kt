// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android

import app.cloudbridge.android.core.network.HubHttpException
import app.cloudbridge.android.feature.privategallery.PrivateAuthApi
import app.cloudbridge.android.feature.privategallery.PrivateChallenge
import app.cloudbridge.android.feature.privategallery.PrivateContentApi
import app.cloudbridge.android.feature.privategallery.PrivateController
import app.cloudbridge.android.feature.privategallery.PrivateDenial
import app.cloudbridge.android.feature.privategallery.PrivateDeniedException
import app.cloudbridge.android.feature.privategallery.PrivateHubClient
import app.cloudbridge.android.feature.privategallery.PrivateSessionGrant
import app.cloudbridge.android.feature.privategallery.PrivateSessionHandle
import app.cloudbridge.android.feature.privategallery.PrivateSessionOpener
import app.cloudbridge.android.feature.privategallery.PrivateSessionPayload
import app.cloudbridge.android.feature.privategallery.UnlockResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * RELEASE (CloudBridge 0.4.0) and BETA builds (src/testHiddenAlbum, wired into testRelease and testBeta): the Hidden
 * album is packaged, and it cannot be reached without a hub session opened by a fresh biometric signature with the
 * Hidden album key, which the hub grants only while its scope switch (and the Mac's) allows it.
 */
class HiddenAlbumGateTest {
    private val appDir = File(".").canonicalFile

    @Test
    fun flagIsOnAndTheModuleIsPackaged() {
        assertTrue(BuildConfig.PRIVATE_GALLERY_ENABLED)
        assertTrue(runCatching { Class.forName("app.cloudbridge.android.feature.privategallery.PrivateGalleryKt") }.isSuccess)
        // Write-back stays disabled in this build type as in every other.
        assertFalse(BuildConfig.WRITE_BACK_ENABLED)
    }

    @Test
    fun thisBuildRegistersTheHiddenAlbumKeyAtPairing() {
        // Without this the stable app could never obtain the biometric-only key (re-pairing would not help).
        assertTrue(variantExtension !== NoVariantExtension)
        // The JVM unit-test Context cannot back SharedPreferences, so construction may stop inside the key store's
        // constructor; either way it must be PrivateGalleryKeyStore that the slot creates.
        val keyStore = "app.cloudbridge.android.feature.privategallery.PrivateGalleryKeyStore"
        val created = runCatching { variantExtension.pairingKeySlot(android.content.ContextWrapper(null)) }
        val proof = created.getOrNull()?.javaClass?.name
            ?: created.exceptionOrNull()?.stackTrace?.firstOrNull { it.className == keyStore && it.methodName == "<init>" }?.className
        assertEquals(keyStore, proof)
    }

    @Test
    fun theOnlyEntryIsTheHiddenRowOfTheAlbumsSheet() {
        val entries = variantExtension.libraryEntries { }
        assertEquals(listOf("Hidden"), entries.map { it.label })
        // Never in navigation, shortcuts or the dashboard: those live in src/main, which must not name the module.
        val main = File(appDir, "src/main").walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        assertTrue(main.size > 5)
        for (f in main) assertFalse(f.name, f.readText().contains("privategallery"))
        val host = File(appDir, "src/hiddenAlbum/kotlin").walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        assertEquals("one source file hosts the entry", listOf("Variant.kt"), host.map { it.name })
        // The beta build type adds resources only (label, icon), never code of its own.
        assertFalse(File(appDir, "src/beta/kotlin").exists() || File(appDir, "src/beta/java").exists())
        assertFalse(File(appDir, "src/release/kotlin").exists() || File(appDir, "src/release/java").exists())
    }

    @Test
    fun contentIsOnlyReachableThroughASessionGrant() {
        // PrivateHubClient exposes content only via content(grant, …); nothing else returns a content API.
        val contentFactories = PrivateHubClient::class.java.methods
            .filter { !it.isSynthetic && PrivateContentApi::class.java.isAssignableFrom(it.returnType) }
        assertEquals(listOf("content"), contentFactories.map { it.name }.distinct())
        assertTrue(contentFactories.all { it.parameterTypes.first() == PrivateSessionGrant::class.java })
        // A grant comes from the step-up exchange (challenge + signature). Its constructor is module-internal, so app
        // code cannot fabricate one (this test cannot either: see RecordingAuth).
        assertTrue(PrivateSessionGrant::class.java.declaredConstructors.none { it.parameterCount == 0 })
        val open = PrivateAuthApi::class.java.methods.single { it.name == "openSession" }
        assertEquals(PrivateChallenge::class.java, open.parameterTypes[0])
        assertEquals(ByteArray::class.java, open.parameterTypes[1])
    }

    @Test
    fun sessionSignatureUsesTheDistinctDomain() {
        assertArrayEquals(
            "cloudbridge-private:v1:client1:nonce".toByteArray(),
            PrivateSessionPayload.of("client1", "nonce"),
        )
    }

    private class RecordingAuth(private val challengeFailure: Exception? = null, private val openFailure: Exception? = null) : PrivateAuthApi {
        var challenges = 0
        var opens = 0
        override suspend fun challenge(): PrivateChallenge {
            challenges++
            challengeFailure?.let { throw it }
            // A real challenge can only come from the hub client; reaching here without a failure means the hub
            // answered, which these tests never simulate.
            throw IllegalStateException("unreachable in this test")
        }
        override suspend fun openSession(challenge: PrivateChallenge, signatureDer: ByteArray): PrivateSessionGrant {
            opens++
            throw openFailure ?: IllegalStateException("unreachable")
        }
        override suspend fun closeSession(grant: PrivateSessionGrant) = Unit
    }

    private fun controller(auth: PrivateAuthApi) = PrivateController<PrivateSessionHandle>(
        clock = { 0L },
        closeScope = CoroutineScope(Dispatchers.Unconfined),
        authApi = { auth },
        newSession = { _, _ -> error("a session must never be created in these tests") },
    )

    @Test
    fun scopeOffOnTheHubMeansNoPromptAndNoSession() = runBlocking {
        // Hub with CB_PRIVATE_SCOPE=off (or the feature disabled): every private route is a 404.
        val auth = RecordingAuth(challengeFailure = HubHttpException(404, "not_found", "not found", null))
        var prompted = false
        val c = controller(auth)
        val r = c.unlock(PrivateSessionOpener(auth, "client1") { prompted = true; byteArrayOf(1) })
        assertTrue(r is UnlockResult.Refused)
        assertFalse("no biometric prompt without a hub challenge", prompted)
        assertEquals(0, auth.opens)
        assertNull(c.session.value)
        assertFalse(c.lock.unlocked.value)
    }

    @Test
    fun deniedStepUpOrUnverifiedVisibilityKeepsItLocked() = runBlocking {
        for (denial in listOf(PrivateDenial.FORBIDDEN, PrivateDenial.VISIBILITY_UNVERIFIED, PrivateDenial.MAC_OFFLINE)) {
            val c = controller(RecordingAuth(challengeFailure = PrivateDeniedException(denial)))
            val r = c.unlock(PrivateSessionOpener(RecordingAuth(challengeFailure = PrivateDeniedException(denial)), "client1") { byteArrayOf(1) })
            assertTrue(r is UnlockResult.Refused)
            assertNull(c.session.value)
            assertFalse(c.lock.unlocked.value)
        }
    }

    @Test
    fun lockedStateExposesNoContent() {
        val c = controller(RecordingAuth())
        assertNull(c.session.value)
        assertFalse(c.lock.unlocked.value)
        c.onInteraction()
        assertFalse(c.checkTimeouts())
        assertNull(c.session.value)
    }
}
