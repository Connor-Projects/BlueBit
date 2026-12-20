package bluebit.fitbit.protocol

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BootstrapDiagnosticsTest {

    private val archiveA: ByteArray = byteArrayOf(0x10, 0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08)
    private val archiveB: ByteArray = byteArrayOf(0x10, 0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x09)

    private fun observation(
        path: String = "/sync/dump",
        code: CoapResponseClassification? = CoapResponseClassifier.classify(2, 5),
        size: Int? = archiveA.size,
        headers: Map<String, String> = mapOf("Content-Type" to "application/octet-stream"),
        metadata: Map<String, String> = mapOf("Block2" to "0", "messageid" to "10", "type" to "ACK"),
        requestAt: Long = 1_000L,
        responseAt: Long? = 1_250L,
    ) = CoapObservation(
        model = DeviceModel.INSPIRE_3,
        firmwareVersion = null,
        deviceId = "AA:BB:CC",
        path = path,
        method = CoapMethod.GET,
        response = code,
        requestTimestampMs = requestAt,
        responseTimestampMs = responseAt,
        responseSizeBytes = size,
        responseHeaders = headers,
        coapMetadata = metadata,
    )

    @Test
    fun `records metadata for 205 dump without retaining archive bytes`() {
        val digests = BootstrapDiagnosticRecorder.digests(archiveA)
        assertNotNull(digests)
        val meta = BootstrapDiagnosticRecorder.record(
            observation(),
            contentDigestSha256 = digests.first,
            contentDigestPrefix = digests.second,
            coapType = "ACK",
            coapMessageId = "10",
        )
        assertEquals("/sync/dump", meta.path)
        assertEquals("2.05", meta.response?.codeText)
        assertTrue(meta.isSuccessfulResponse)
        assertEquals(10, meta.responseSizeBytes)
        assertEquals(250L, meta.durationMs)
        assertEquals(digests.first, meta.contentDigestSha256)
        assertEquals("1000010203040506", meta.contentDigestPrefix)
        assertEquals("10", meta.coapMessageId)
        assertEquals("ACK", meta.coapType)
        // Size alone never marks the body encrypted.
        assertFalse(meta.appearsOpaque)
    }

    @Test
    fun `sha256 matches known vectors`() {
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            sha256Hex(ByteArray(0)),
        )
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            sha256Hex("abc".encodeToByteArray()),
        )
        assertEquals(
            "248d6a61d20638b8e5c026930c3e6039a33ce45964ff2167f6ecedd419db06c1",
            sha256Hex("abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq".encodeToByteArray()),
        )
    }

    @Test
    fun `digests return null for absent or empty body`() {
        assertNull(BootstrapDiagnosticRecorder.digests(null))
        assertNull(BootstrapDiagnosticRecorder.digests(ByteArray(0)))
        val prefix = BootstrapDiagnosticRecorder.digests(ByteArray(64) { 0xAB.toByte() })!!.second
        assertEquals(BootstrapExchangeMetadata.MAX_DIGEST_PREFIX_HEX, prefix.length)
    }

    @Test
    fun `compare reports repeated-request size digest counter and option deltas`() {
        val first = BootstrapDiagnosticRecorder.record(
            observation(size = 10),
            identifiedCounter = "counter=100",
            contentDigestSha256 = BootstrapDiagnosticRecorder.digests(archiveA)!!.first,
        )
        val second = BootstrapDiagnosticRecorder.record(
            observation(
                size = 12,
                headers = mapOf("Content-Type" to "application/octet-stream", "Etag" to "abc"),
                metadata = mapOf("Block2" to "0", "messageid" to "11", "type" to "ACK"),
            ),
            identifiedCounter = "counter=101",
            contentDigestSha256 = BootstrapDiagnosticRecorder.digests(archiveB)!!.first,
        )
        val diff = BootstrapDiagnosticRecorder.compare(first, second)
        assertTrue(diff.sameResponseCode)
        assertTrue(diff.sizeChanged)
        assertTrue(diff.counterChanged)
        assertTrue(diff.digestChanged)
        assertEquals(listOf("etag"), diff.changedHeaderKeys)
        assertEquals(listOf("messageid"), diff.changedMetadataKeys)
        assertTrue(diff.summary.contains("size=changed"))
        assertTrue(diff.summary.contains("counter=changed"))
        assertTrue(diff.summary.contains("digest=changed"))

        val same = BootstrapDiagnosticRecorder.compare(first, first)
        assertFalse(same.sizeChanged)
        assertFalse(same.counterChanged)
        assertFalse(same.digestChanged)
        assertTrue(same.changedHeaderKeys.isEmpty())
    }

    @Test
    fun `compare with no counters never claims counter change`() {
        val first = BootstrapDiagnosticRecorder.record(observation())
        val second = BootstrapDiagnosticRecorder.record(observation(size = 11))
        val diff = BootstrapDiagnosticRecorder.compare(first, second)
        assertFalse(diff.counterChanged)
        assertFalse(diff.digestChanged)
        assertTrue(diff.sizeChanged)
        assertFalse(diff.summary.contains("counter"))
    }

    @Test
    fun `counter detection only accepts bounded counter-like keys`() {
        assertEquals("counter=42", BootstrapDiagnosticRecorder.detectCounter(mapOf("Counter" to "42")))
        // Explicit counters win over the CoAP message id, which is recorded separately.
        assertEquals(
            "sequence=7,sync-nonce=abcdef0123456789",
            BootstrapDiagnosticRecorder.detectCounter(
                mapOf("messageid" to "0x1F", "sequence" to "7", "sync-nonce" to "abcdef0123456789"),
            ),
        )
        assertEquals(
            "messageid=0x1F",
            BootstrapDiagnosticRecorder.detectCounter(mapOf("messageid" to "0x1F")),
        )
        assertNull(BootstrapDiagnosticRecorder.detectCounter(mapOf("path" to "sync/dump", "block2" to "0")))
        assertNull(BootstrapDiagnosticRecorder.detectCounter(mapOf("counter" to "secret-value")))
        assertNull(BootstrapDiagnosticRecorder.detectCounter(mapOf("counter" to "A".repeat(80))))
        assertNull(BootstrapDiagnosticRecorder.detectCounter(emptyMap()))
    }

    @Test
    fun `header redaction removes secrets and opaque values and normalizes names`() {
        val redacted = BootstrapDiagnosticRecorder.redactHeaders(
            mapOf(
                "Content-Type" to "application/octet-stream",
                "PSK-Identity" to "node-secret-123",
                "X-Session-Secret" to "sess",
                "X-Note" to "token=abc123",
                "Etag" to "a1b2c3d4e5f60718293a4b5c6d7e8f90a1b2c3d4e5f60718293a4b5c6d7e8f90",
            ),
        )
        assertEquals("application/octet-stream", redacted["content-type"])
        assertEquals("***", redacted["psk-identity"])
        assertEquals("***", redacted["x-session-secret"])
        assertEquals("token=***", redacted["x-note"])
        assertEquals("***", redacted["etag"])
        assertFalse(redacted.values.any { it.contains("secret") || it.contains("abc123") || it.contains("a1b2c3d4") })
    }

    @Test
    fun `session sends only GET sync dump to opted-in repeats and stores payload-free metadata`() = runBlocking {
        var now = 1_000L
        var calls = 0
        val transport = BootstrapTransport { path, query, onRequestSent ->
            calls++
            onRequestSent(now)
            now += 100
            val body = if (calls == 1) archiveA else archiveB
            BootstrapRawResponse(
                responseClass = 2,
                detail = 5,
                body = body,
                headers = mapOf("PSK-Token" to "should-not-leak", "Content-Type" to "application/octet-stream"),
                coapMetadata = mapOf("messageid" to calls.toString().padStart(2, '0'), "sequence" to calls.toString(), "type" to "ACK"),
                responseTimestampMs = now,
            )
        }
        val store = CoapObservationStore { now }
        val session = BootstrapDiagnosticSession(
            transport = transport,
            store = store,
            clock = { now },
            model = DeviceModel.INSPIRE_3,
            deviceId = "AA:BB:CC",
        )
        assertTrue(session.exchanges().isEmpty())
        assertEquals(0, calls)

        val results = session.inspect(query = mapOf("t" to "pair"), times = 2)
        assertEquals(2, calls)
        assertEquals(2, results.size)
        val first = session.exchanges().first()
        assertEquals("/sync/dump", first.path)
        assertEquals(CoapMethod.GET, first.method)
        assertEquals("2.05", first.response?.codeText)
        assertEquals(10, first.responseSizeBytes)
        assertEquals("***", first.responseHeaders["psk-token"])
        assertEquals("sequence=1", first.identifiedCounter)
        assertEquals("sequence=2", session.exchanges().last().identifiedCounter)
        assertFalse(first.appearsOpaque)
        assertEquals("01", first.coapMessageId)
        assertEquals("ACK", first.coapType)

        val diff = session.differences().single()
        assertTrue(diff.digestChanged)
        assertTrue(diff.counterChanged)
        assertTrue(diff.changedMetadataKeys.contains("sequence"))

        // Integrates with T2's observation store; last observation wins.
        val last = store.lastObservation(DeviceModel.INSPIRE_3, "AA:BB:CC", "sync/dump")
        assertNotNull(last)
        assertEquals("2", last.coapMetadata["sequence"])
        assertEquals(2, store.historyFor(DeviceModel.INSPIRE_3, "AA:BB:CC", "/sync/dump").size)

        // Nothing retained in metadata reproduces the raw archive bytes.
        val allText = session.exchanges().toString()
        assertFalse(allText.contains("should-not-leak"))
        assertFalse(allText.contains("[16, 0, 1, 2"))
    }

    @Test
    fun `session default is a single user-triggered request and timeout has no digest`() = runBlocking {
        var calls = 0
        val transport = BootstrapTransport { _, _, onRequestSent ->
            calls++
            onRequestSent(500)
            null
        }
        val session = BootstrapDiagnosticSession(
            transport = transport,
            store = CoapObservationStore { 900 },
            clock = { 900 },
            model = DeviceModel.INSPIRE_3,
            deviceId = "AA:BB:CC",
        )
        val meta = session.inspect().single()
        assertEquals(1, calls)
        assertNull(meta.response)
        assertNull(meta.responseSizeBytes)
        assertNull(meta.contentDigestSha256)
        assertNull(meta.responseTimestampMs)
        assertNotNull(meta.error)
        assertFalse(meta.isSuccessfulResponse)
    }

    @Test
    fun `error response body is never digested as accepted archive`() = runBlocking {
        val transport = BootstrapTransport { _, _, onRequestSent ->
            onRequestSent(1)
            BootstrapRawResponse(
                responseClass = 4,
                detail = 1,
                body = "error detail secret".encodeToByteArray(),
                responseTimestampMs = 2,
            )
        }
        val session = BootstrapDiagnosticSession(
            transport = transport,
            store = CoapObservationStore { 0 },
            clock = { 0 },
            model = DeviceModel.INSPIRE_3,
            deviceId = "AA:BB:CC",
        )
        val meta = session.inspect().single()
        assertEquals("4.01", meta.response?.codeText)
        assertFalse(meta.isSuccessfulResponse)
        assertNull(meta.contentDigestSha256)
        assertEquals(19, meta.responseSizeBytes)
        assertNotNull(meta.error)
        assertTrue(meta.error!!.contains("4.01"))
    }

    @Test
    fun `bootstrap request refuses anything but GET sync dump`() {
        assertFailsWith<IllegalArgumentException> {
            BootstrapDiagnosticRequest("/sync/response", CoapMethod.PUT, isRepeat = false)
        }
        assertFailsWith<IllegalArgumentException> {
            BootstrapDiagnosticRequest("/sync/dump", CoapMethod.POST, isRepeat = false)
        }
        assertFailsWith<IllegalArgumentException> {
            BootstrapDiagnosticRequest("/pair/display", CoapMethod.GET, isRepeat = false)
        }
    }

    @Test
    fun `sync response stays unresolved with hypothesis-level evidence only`() {
        val investigation = SyncResponseInvestigationLog.investigation
        assertEquals("/sync/response", investigation.path)
        assertTrue(investigation.requiresFurtherInvestigation)
        assertEquals(EvidenceConfidence.OBSERVED, investigation.evidenceStatus)
        assertFalse(investigation.evidenceStatus.isConfirmed)
        assertEquals("4.08", investigation.observedCode)
        assertTrue(investigation.hypotheses.isNotEmpty())
        assertTrue(investigation.hypotheses.none { it.confidence == EvidenceConfidence.CONFIRMED })
        val note = SyncResponseInvestigationLog.diagnosticNote("4.08")
        assertTrue(note.contains("does not prove authentication succeeded"))
        assertTrue(note.contains("unresolved"))
        assertFalse(SyncResponseInvestigationLog.diagnosticNote("2.04").contains("Inspire 3 by BlueBit"))
        // Registry entry agrees: observed 4.08, incomplete payload, further investigation required.
        val found = FitbitResourceRegistry.DEFAULT.lookup(DeviceModel.INSPIRE_3, "/sync/response")
        assertTrue(found is ResourceLookupResult.Found)
        val resource = (found as ResourceLookupResult.Found).resource
        assertFalse(resource.confirmed)
        assertTrue(resource.requiresFurtherInvestigation)
        assertContentEquals(listOf(CoapMethod.PUT), resource.incompletePayloadMethods)
    }
}
