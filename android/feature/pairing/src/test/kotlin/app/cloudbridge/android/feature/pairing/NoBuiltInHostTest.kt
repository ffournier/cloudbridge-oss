// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.pairing

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Self-hosting: no hub address is built into the app. The manual form starts empty; the QR code or pairing link supplies
 * the host. Gradle runs unit tests with the module directory as the working directory.
 */
class NoBuiltInHostTest {
    @Test
    fun manualFormHasNoDefaultHost() {
        val sources = File("src/main").walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        assertTrue(sources.isNotEmpty())
        val stateWithIp = Regex("""mutableStateOf\(\s*"\d{1,3}(\.\d{1,3}){3}"\s*\)""")
        for (f in sources) {
            assertFalse("${f.name} pre-fills a hub address", stateWithIp.containsMatchIn(f.readText()))
        }
        val screen = File("src/main/kotlin/app/cloudbridge/android/feature/pairing/PairingScreen.kt").readText()
        assertTrue(screen.contains("var host by rememberSaveable { mutableStateOf(\"\") }"))
    }
}
