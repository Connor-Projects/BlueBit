package bluebit.fitbit.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DiagnosticReportRedactorTest {

    @Test
    fun `redacts key value secrets and query secrets`() {
        val input = "PUT /sync/response?psk=abc123&token=zzz payload secret=topsecret DSNG key: mykey"
        val out = DiagnosticReportRedactor.redact(input)
        assertFalse(out.contains("abc123"))
        assertFalse(out.contains("zzz"))
        assertFalse(out.contains("topsecret"))
        assertFalse(out.contains("mykey"))
        assertTrue(out.contains("psk=***"))
        assertTrue(out.contains("token=***"))
        assertTrue(out.contains("secret=***"))
        assertTrue(out.contains("key: ***"))
        // Non-secret text is preserved.
        assertTrue(out.contains("PUT /sync/response"))
    }

    @Test
    fun `redacts pem blocks bearer tokens and long opaque hex`() {
        val pem = "-----BEGIN PRIVATE KEY-----\nMIIE...\n-----END PRIVATE KEY-----"
        val hex = "A".repeat(32) + "0123456789abcdef"
        val out = DiagnosticReportRedactor.redact("auth Bearer abcdefghijklmnop $pem $hex")
        assertFalse(out.contains("MIIE"))
        assertFalse(out.contains(hex))
        assertFalse(out.contains("abcdefghijklmnop"))
        assertTrue(out.contains("Bearer ***"))
        assertTrue(out.contains("[REDACTED_PEM]"))
        assertTrue(out.contains("***"))
    }

    @Test
    fun `leaves benign diagnostics intact`() {
        val input = "CoAP 4.08: request reached the resource but payload was incomplete; rawCode=132"
        assertEquals(input, DiagnosticReportRedactor.redact(input))
    }
}
