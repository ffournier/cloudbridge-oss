// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PairingUriParserTest {
    private val fp = "a".repeat(32) + "0123456789abcdef0123456789abcdef"

    private fun errorOf(raw: String): PairingParseError =
        (PairingUriParser.parse(raw).exceptionOrNull() as PairingParseException).error

    @Test
    fun parsesCanonicalLink() {
        val info = PairingUriParser.parseOrThrow(
            "cloudbridge://pair?v=1&host=10.0.0.10&port=8640&code=ABCD1234EF&ca=$fp",
        )
        assertEquals(PairingInfo("10.0.0.10", 8640, "ABCD1234EF", fp), info)
    }

    @Test
    fun normalizesCaseSeparatorsAndWhitespace() {
        val upperFp = fp.uppercase().chunked(2).joinToString(":")
        val info = PairingUriParser.parseOrThrow(
            "  cloudbridge://pair?code=abcd-1234-ef&ca=$upperFp&port=8640&host=10.0.0.10&v=1&extra=ignored ",
        )
        assertEquals("ABCD1234EF", info.code)
        assertEquals(fp, info.caFingerprint)
    }

    @Test
    fun acceptsHostnames() {
        assertTrue(PairingUriParser.parse("cloudbridge://pair?v=1&host=hub.lan&port=8640&code=ABCD1234EF&ca=$fp").isSuccess)
    }

    @Test
    fun rejectsOtherSchemesAndHosts() {
        assertEquals(PairingParseError.NotAPairingLink, errorOf("https://pair?v=1&host=10.0.0.10&port=8640&code=ABCD1234EF&ca=$fp"))
        assertEquals(PairingParseError.NotAPairingLink, errorOf("cloudbridge://open?v=1&host=10.0.0.10&port=8640&code=ABCD1234EF&ca=$fp"))
        assertEquals(PairingParseError.NotAPairingLink, errorOf("not a uri at all"))
        assertEquals(PairingParseError.NotAPairingLink, errorOf("cloudbridge://pair"))
    }

    @Test
    fun rejectsUnknownVersion() {
        assertEquals(PairingParseError.UnsupportedVersion, errorOf("cloudbridge://pair?v=2&host=10.0.0.10&port=8640&code=ABCD1234EF&ca=$fp"))
        assertEquals(PairingParseError.UnsupportedVersion, errorOf("cloudbridge://pair?host=10.0.0.10&port=8640&code=ABCD1234EF&ca=$fp"))
    }

    @Test
    fun rejectsDuplicateParameters() {
        assertEquals(
            PairingParseError.DuplicateParameter,
            errorOf("cloudbridge://pair?v=1&host=10.0.0.10&host=evil.example&port=8640&code=ABCD1234EF&ca=$fp"),
        )
    }

    @Test
    fun rejectsBadHostPortCodeAndFingerprint() {
        val base = "cloudbridge://pair?v=1"
        assertEquals(PairingParseError.InvalidHost, errorOf("$base&host=999.1.1.1&port=8640&code=ABCD1234EF&ca=$fp"))
        assertEquals(PairingParseError.InvalidHost, errorOf("$base&host=a%2Fb&port=8640&code=ABCD1234EF&ca=$fp"))
        assertEquals(PairingParseError.InvalidHost, errorOf("$base&host=&port=8640&code=ABCD1234EF&ca=$fp"))
        assertEquals(PairingParseError.InvalidPort, errorOf("$base&host=10.0.0.10&port=0&code=ABCD1234EF&ca=$fp"))
        assertEquals(PairingParseError.InvalidPort, errorOf("$base&host=10.0.0.10&port=70000&code=ABCD1234EF&ca=$fp"))
        assertEquals(PairingParseError.InvalidPort, errorOf("$base&host=10.0.0.10&port=x&code=ABCD1234EF&ca=$fp"))
        assertEquals(PairingParseError.InvalidCode, errorOf("$base&host=10.0.0.10&port=8640&code=ABCD1234E&ca=$fp"))
        // U is not in the Crockford alphabet.
        assertEquals(PairingParseError.InvalidCode, errorOf("$base&host=10.0.0.10&port=8640&code=ABCD1234EU&ca=$fp"))
        assertEquals(PairingParseError.InvalidFingerprint, errorOf("$base&host=10.0.0.10&port=8640&code=ABCD1234EF&ca=abc"))
        assertEquals(PairingParseError.InvalidFingerprint, errorOf("$base&host=10.0.0.10&port=8640&code=ABCD1234EF&ca=${"g".repeat(64)}"))
    }

    @Test
    fun manualEntryDefaultsPortAndValidates() {
        val ok = PairingUriParser.fromManual("10.0.0.10", "", "abcd1234ef", fp).getOrThrow()
        assertEquals(PairingUriParser.DEFAULT_PORT, ok.port)
        assertFalse(PairingUriParser.fromManual("10.0.0.10", "8640", "short", fp).isSuccess)
    }

    @Test
    fun toStringRedactsCode() {
        val info = PairingInfo("10.0.0.10", 8640, "ABCD1234EF", fp)
        assertFalse(info.toString().contains("ABCD1234EF"))
    }
}
