package bluebit.fitbit.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CoapResponseClassificationTest {

    @Test
    fun `success codes 2-xx are classified as success and preserve raw code`() {
        val created = CoapResponseClassifier.classify(2, 1)
        assertEquals(CoapResponseClass.SUCCESS, created.classification)
        assertEquals("2.01", created.codeText)
        assertEquals(CoapResponseClassifier.encodeWireCode(2, 1), created.rawCode)
        assertTrue(created.isSuccess)

        val changed = CoapResponseClassifier.classify(2, 4)
        assertEquals(CoapResponseClass.SUCCESS, changed.classification)
        assertEquals("2.04", changed.codeText)
        assertTrue(changed.isSuccess)
        assertEquals(ProtocolLayer.COAP, changed.classification.diagnosticLayer)

        val content = CoapResponseClassifier.classify(2, 5)
        assertEquals("2.05", content.codeText)
        assertTrue(content.isSuccess)

        val wire = CoapResponseClassifier.classify(0x45) // 2.05 on the wire
        assertEquals("2.05", wire.codeText)
        assertEquals(0x45, wire.rawCode)
    }

    @Test
    fun `4-01 unauthorized does not imply auth or absence`() {
        val c = CoapResponseClassifier.classify(4, 1)
        assertEquals(CoapResponseClass.UNAUTHORIZED, c.classification)
        assertEquals("4.01", c.codeText)
        assertFalse(c.isSuccess)
        assertTrue(c.impliesAuthenticationRequired)
        assertFalse(c.impliesIncompletePayload)
        assertEquals(ProtocolLayer.COAP_AUTHENTICATION, c.classification.diagnosticLayer)
        assertTrue(c.diagnostic.contains("does not demonstrate authentication"))
    }

    @Test
    fun `4-04 not found is classified without declaring universal absence`() {
        val c = CoapResponseClassifier.classify(4, 4)
        assertEquals(CoapResponseClass.NOT_FOUND, c.classification)
        assertEquals("4.04", c.codeText)
        assertFalse(c.isSuccess)
        assertEquals(ProtocolLayer.COAP_RESOURCE, c.classification.diagnosticLayer)
        assertTrue(c.diagnostic.contains("do not prove a resource is absent"))
    }

    @Test
    fun `4-05 method not allowed`() {
        val c = CoapResponseClassifier.classify(4, 5)
        assertEquals(CoapResponseClass.METHOD_NOT_ALLOWED, c.classification)
        assertEquals(ProtocolLayer.COAP_METHOD, c.classification.diagnosticLayer)
    }

    @Test
    fun `4-08 incomplete request`() {
        val c = CoapResponseClassifier.classify(4, 8)
        assertEquals(CoapResponseClass.INCOMPLETE_REQUEST, c.classification)
        assertEquals(ProtocolLayer.COAP_PAYLOAD, c.classification.diagnosticLayer)
        assertTrue(c.impliesIncompletePayload)
        assertFalse(c.impliesAuthenticationRequired)
        // 4.08 shows the request reached the resource; it is not proof of auth success.
        assertFalse(c.diagnostic.contains("authentication succeeded"))
    }

    @Test
    fun `other codes preserve raw numeric code and details`() {
        val c = CoapResponseClassifier.classify(5, 3, details = listOf("Service Unavailable", "retry-after=5"))
        assertEquals(CoapResponseClass.OTHER_ERROR, c.classification)
        assertEquals(5, c.codeClass)
        assertEquals(3, c.codeDetail)
        assertEquals(CoapResponseClassifier.encodeWireCode(5, 3), c.rawCode)
        assertTrue(c.diagnosticDetails.contains("rawCode=163"))
        assertTrue(c.diagnosticDetails.contains("code=5.03"))
        assertTrue(c.diagnosticDetails.contains("Service Unavailable"))

        val other = CoapResponseClassifier.classify(1, 0)
        assertEquals(CoapResponseClass.OTHER, other.classification)
    }

    @Test
    fun `raw numeric form is accepted and preserved`() {
        val c = CoapResponseClassifier.classify(404)
        assertEquals("4.04", c.codeText)
        assertEquals(404, c.rawCode)
    }

    @Test
    fun `text form parses or rejects`() {
        assertNotNull(CoapResponseClassifier.classify("4.08"))
        assertEquals(CoapResponseClass.INCOMPLETE_REQUEST, CoapResponseClassifier.classify("4.08")?.classification)
        assertNull(CoapResponseClassifier.classify("not-a-code"))
    }
}
