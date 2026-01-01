// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.privategallery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Project decision: the Hidden album unlocks ONLY with a strong biometric, never with the device PIN,
 * pattern or password. Source-level guarantees over :feature:private and its single host (app/src/hiddenAlbum, the
 * source set shared by the release and beta build types since 0.4.0, plus any code the beta build type adds), so a
 * later change cannot quietly reintroduce a device-credential path. Gradle runs unit tests with the module directory
 * (`feature/private`) as the working directory.
 */
class BiometricOnlyInvariantTest {
    private val moduleDir = File(".").canonicalFile
    private val androidRoot = moduleDir.parentFile.parentFile

    private fun sources(dir: File): List<File> = dir.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()

    /** Code without comment lines and trailing `//` comments (KDoc may name what it avoids). */
    private fun code(file: File): String = file.readLines()
        .filterNot { val t = it.trimStart(); t.startsWith("//") || t.startsWith("*") || t.startsWith("/*") }
        .joinToString("\n") { it.substringBefore(" // ") }

    private val privateSources get() = sources(File(moduleDir, "src/main"))
    private val betaHost get() = sources(File(androidRoot, "app/src/hiddenAlbum")) + sources(File(androidRoot, "app/src/beta"))

    @Test
    fun noDeviceCredentialAnywhereOnTheHiddenAlbumPath() {
        val files = privateSources + betaHost
        assertTrue("sources not found from ${moduleDir.path}", privateSources.size > 5 && betaHost.isNotEmpty())
        val forbidden = listOf(
            "DEVICE_CREDENTIAL",               // androidx Authenticators and KeyProperties.AUTH_DEVICE_CREDENTIAL
            "setDeviceCredentialAllowed",      // deprecated BiometricPrompt fallback to the PIN
            "isDeviceCredentialAllowed",
            "BIOMETRIC_WEAK",
            "createConfirmDeviceCredentialIntent", // KeyguardManager PIN screen
            "setUserAuthenticationValidityDurationSeconds", // legacy API: -1 is biometric-only, >0 allows the PIN
            "setUnlockedDeviceRequired",
        )
        val offenders = files.flatMap { f -> val t = code(f); forbidden.filter(t::contains).map { "${f.name}: $it" } }
        assertEquals(emptyList<String>(), offenders)
    }

    @Test
    fun theStepUpKeyIsNeverUsedByTheHiddenAlbum() {
        // The step-up key (core/security StepUpKey.kt) accepts the device credential: neither the module nor its Beta
        // host may hand it to the Hidden album.
        val forbidden = listOf("StepUpKeyStore", "stepUpKeys", "StepUpKeyRing(", "cloudbridge_stepup")
        val offenders = (privateSources + betaHost).flatMap { f ->
            val t = code(f)
            forbidden.filter(t::contains).map { "${f.name}: $it" }
        }
        assertEquals(emptyList<String>(), offenders)
    }

    @Test
    fun everyPromptAndKeyUsesTheBiometricOnlyConstants() {
        val all = privateSources.joinToString("\n") { code(it) }
        // Exactly one BiometricPrompt, in the key store, with PrivateAuth.AUTHENTICATORS (= BIOMETRIC_STRONG).
        val prompts = privateSources.filter { code(it).contains("BiometricPrompt(") }.map { it.name }
        assertEquals(listOf("PrivateGalleryKey.kt"), prompts)
        val allowed = Regex("""setAllowedAuthenticators\(([^)]*)\)""").findAll(all).map { it.groupValues[1].trim() }.toList()
        assertEquals(listOf("PrivateAuth.AUTHENTICATORS"), allowed)
        assertTrue(all.contains("const val AUTHENTICATORS = BIOMETRIC_STRONG"))
        assertTrue("a prompt without the device credential needs a Cancel button", all.contains("setNegativeButtonText("))
        // Every prompt is bound to the key (CryptoObject): authentication alone never unlocks anything.
        assertTrue(all.contains("prompt.authenticate(info, BiometricPrompt.CryptoObject(signature))"))
        assertTrue(!Regex("""\.authenticate\(info\)""").containsMatchIn(all))
        // Keys are generated only through PrivateKeySpec.configure, which sets the biometric-only parameters.
        val generators = privateSources.filter { code(it).contains("KeyGenParameterSpec.Builder(") }.map { it.name }
        assertEquals(listOf("PrivateGalleryKey.kt"), generators)
        assertTrue(all.contains("PrivateKeySpec.configure(BuilderSink(builder), strongBox)"))
        assertTrue(all.contains("const val KEY_AUTHENTICATORS = KeyProperties.AUTH_BIOMETRIC_STRONG"))
        assertEquals(1, Regex("""setUserAuthenticationParameters\(""").findAll(all).count())
        assertTrue(all.contains("sink.invalidatedByBiometricEnrollment(true)"))
    }

    @Test
    fun theBetaHostRegistersTheHiddenAlbumKeyAtPairing() {
        // Exactly one host file, in the shared release/beta source set.
        assertEquals(listOf("Variant.kt"), sources(File(androidRoot, "app/src/hiddenAlbum")).map { it.name })
        val variant = betaHost.single { it.name == "Variant.kt" }.let(::code)
        assertTrue(variant.contains("override fun pairingKeySlot(context: Context): PairingKeySlot = PrivateGalleryKeyStore(context)"))
        assertTrue(variant.contains("PrivateGalleryDeps.of("))
        // Debug and main register no extra key (and the release build type has no code of its own).
        for (dir in listOf("app/src/debug", "app/src/release", "app/src/main")) {
            for (f in sources(File(androidRoot, dir))) {
                val t = code(f)
                assertTrue("${f.name} must not override pairingKeySlot", !t.contains("override fun pairingKeySlot"))
            }
        }
    }
}
