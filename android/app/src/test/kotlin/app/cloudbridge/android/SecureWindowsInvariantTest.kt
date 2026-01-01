// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Dialogs and modal bottom sheets are separate windows that the activity's FLAG_SECURE does not cover. Every one of
 * them in production code must pass `SecureDialogProperties` / `SecureSheetProperties` (core/designsystem
 * SecureWindows.kt), so album covers, photo metadata and pairing details never reach screenshots or Recents.
 * Gradle runs unit tests with the module directory (`app/`) as the working directory.
 */
class SecureWindowsInvariantTest {
    private val androidRoot = File(".").canonicalFile.parentFile
    private val windowCall = Regex(
        """\b(AlertDialog|BasicAlertDialog|DatePickerDialog|TimePickerDialog|Dialog|ModalBottomSheet|Popup|DropdownMenu|""" +
            """ExposedDropdownMenu|BottomSheetDialog|PopupWindow)\s*\(""",
    )
    // Tooltips are popup windows without a secure policy, whether called with parentheses or a trailing lambda.
    private val forbidden = Regex("""\bAlertDialog\.Builder\b|android\.app\.Dialog\b|\b(PlainTooltip|RichTooltip|TooltipBox)\s*[({]""")
    private val secureNames = listOf("SecureDialogProperties", "SecureDatePickerDialogProperties", "SecureSheetProperties", "SecurePopupProperties")

    /**
     * Every non-test source set: main, and the build-type sets that ship code (src/hiddenAlbum for release and beta,
     * src/debug, src/beta). Test source sets (test, testDebug, testHiddenAlbum, androidTest, ...) are excluded.
     */
    private fun productionSources(): List<File> = androidRoot.walkTopDown()
        .onEnter { d -> d.name != "build" && !d.name.startsWith(".") && !(d.parentFile?.name == "src" && isTestSet(d.name)) }
        .filter { it.isFile && it.extension == "kt" && it.path.contains("${File.separator}src${File.separator}") }
        .toList()

    private fun isTestSet(name: String) = name.startsWith("test") || name.startsWith("androidTest")

    @Test fun hiddenAlbumHostIsScanned() {
        // The release build type ships the Hidden album host; it must be covered like main code.
        val sources = productionSources().map { it.relativeTo(androidRoot).path }
        assertTrue(sources.any { it.startsWith("app/src/hiddenAlbum/") })
        assertTrue(sources.any { it.startsWith("feature/private/src/main/") })
        assertTrue(sources.none { it.contains("/src/test") || it.contains("/src/androidTest") })
    }

    /** The argument list of the call starting at [open] (index of its '('), by bracket matching. */
    private fun argsOf(text: String, open: Int): String {
        var depth = 0
        for (i in open until text.length) {
            when (text[i]) {
                '(' -> depth++
                ')' -> if (--depth == 0) return text.substring(open, i + 1)
            }
        }
        return text.substring(open)
    }

    @Test fun everyDialogAndSheetIsSecure() {
        val sources = productionSources()
        assertTrue("found no production sources under $androidRoot", sources.size > 20)
        val offenders = mutableListOf<String>()
        var calls = 0
        for (f in sources) {
            val text = f.readText()
            forbidden.findAll(text).forEach { offenders += "${f.relativeTo(androidRoot)}: ${it.value} (use a Compose window with secure properties)" }
            for (m in windowCall.findAll(text)) {
                val before = text.substring(maxOf(0, m.range.first - 4), m.range.first)
                if (before.endsWith("fun ")) continue // a declaration, not a window
                val name = m.groupValues[1]
                calls++
                val args = argsOf(text, m.range.last)
                val secure = secureNames.any { Regex("""properties\s*=\s*$it\b""").containsMatchIn(args) }
                if (!secure) offenders += "${f.relativeTo(androidRoot)}:${text.substring(0, m.range.first).count { it == '\n' } + 1} $name"
            }
        }
        assertTrue("expected to find the app's dialogs and sheets, found $calls", calls >= 10)
        assertTrue("windows without the secure flag:\n" + offenders.joinToString("\n"), offenders.isEmpty())
    }
}
