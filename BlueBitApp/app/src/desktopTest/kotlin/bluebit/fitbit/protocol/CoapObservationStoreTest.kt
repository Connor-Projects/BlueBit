package bluebit.fitbit.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CoapObservationStoreTest {

    @Test
    fun `store records last response per resource device with injectable clock`() {
        var now = 1_000L
        val store = CoapObservationStore { now }
        val first = store.record(
            model = DeviceModel.INSPIRE_3,
            deviceId = "AA:BB",
            path = "sync/dump",
            method = CoapMethod.GET,
            response = CoapResponseClassifier.classify(2, 5),
            responseSizeBytes = 28_149,
            coapMetadata = mapOf("blockCount" to "28"),
        )
        assertEquals("/sync/dump", first.path)
        assertEquals(1_000L, first.requestTimestampMs)
        assertEquals(1_000L, first.responseTimestampMs)

        now = 2_500L
        val second = store.record(
            model = DeviceModel.INSPIRE_3,
            deviceId = "AA:BB",
            path = "/sync/dump",
            method = CoapMethod.GET,
            response = CoapResponseClassifier.classify(4, 1),
            requestTimestampMs = 2_000L,
            responseTimestampMs = 2_040L,
        )
        assertEquals(40L, second.durationMs)

        val last = store.lastObservation(DeviceModel.INSPIRE_3, "AA:BB", "/sync/dump")
        assertNotNull(last)
        assertEquals(4, last.response?.codeClass)
        assertEquals(2_000L, last.requestTimestampMs)
        assertEquals(2, store.historyFor(DeviceModel.INSPIRE_3, "AA:BB", "/sync/dump").size)

        // Other device is isolated.
        assertNull(store.lastObservation(DeviceModel.INSPIRE_3, "CC:DD", "/sync/dump"))
        // Other model is isolated.
        assertNull(store.lastObservation(DeviceModel.AIR, "AA:BB", "/sync/dump"))
    }

    @Test
    fun `observing 4-04 does not mutate registry`() {
        var now = 0L
        val store = CoapObservationStore { now++ }
        val before = FitbitResourceRegistry.DEFAULT.lookup(DeviceModel.INSPIRE_3, "/pair/display")
        store.record(
            model = DeviceModel.INSPIRE_3,
            deviceId = "dev",
            path = "/pair/display",
            method = CoapMethod.PUT,
            response = CoapResponseClassifier.classify(4, 4),
        )
        val after = FitbitResourceRegistry.DEFAULT.lookup(DeviceModel.INSPIRE_3, "/pair/display")
        assertEquals(before, after)
        assertEquals("4.04", store.lastObservation(DeviceModel.INSPIRE_3, "dev", "/pair/display")?.response?.codeText)
    }

    @Test
    fun `bootstrap recorder tracks size counter and repeat differences`() {
        var now = 100L
        val store = CoapObservationStore { now }
        val firstObs = store.record(
            model = DeviceModel.INSPIRE_3,
            deviceId = "dev",
            path = "/sync/dump",
            method = CoapMethod.GET,
            response = CoapResponseClassifier.classify(2, 5),
            responseSizeBytes = 28_149,
            responseHeaders = mapOf("content-format" to "application/octet-stream"),
            coapMetadata = mapOf("blockCount" to "28"),
            requestTimestampMs = 100L,
            responseTimestampMs = 250L,
        )
        now = 300L
        val secondObs = store.record(
            model = DeviceModel.INSPIRE_3,
            deviceId = "dev",
            path = "/sync/dump",
            method = CoapMethod.GET,
            response = CoapResponseClassifier.classify(2, 5),
            responseSizeBytes = 28_165,
            responseHeaders = mapOf("content-format" to "application/octet-stream"),
            coapMetadata = mapOf("blockCount" to "28"),
            requestTimestampMs = 300L,
            responseTimestampMs = 500L,
        )
        val first = BootstrapDiagnosticRecorder.record(firstObs, identifiedCounter = "1", declaredEncrypted = true)
        val second = BootstrapDiagnosticRecorder.record(secondObs, identifiedCounter = "2", declaredEncrypted = true)
        assertEquals(28_149, first.responseSizeBytes)
        assertEquals(150L, first.responseTimestampMs!! - first.requestTimestampMs)
        assertEquals(200L, (second.responseTimestampMs ?: 0) - second.requestTimestampMs)
        assertTrue(first.appearsOpaque)
        assertTrue(first.archiveSignatures.contains("size=28149"))
        assertTrue(first.archiveSignatures.contains("declaredEncrypted=true"))

        val diff = BootstrapDiagnosticRecorder.compare(first, second)
        assertTrue(diff.sameResponseCode)
        assertTrue(diff.sizeChanged)
        assertTrue(diff.counterChanged)
        assertEquals("code=same, size=changed, counter=changed", diff.summary)
    }

    @Test
    fun `size alone is not reported as encrypted`() {
        val observation = CoapObservation(
            model = DeviceModel.INSPIRE_3,
            firmwareVersion = null,
            deviceId = "dev",
            path = "/device/info",
            method = CoapMethod.GET,
            response = CoapResponseClassifier.classify(4, 4),
            requestTimestampMs = 10L,
            responseTimestampMs = 20L,
            responseSizeBytes = 32,
            responseHeaders = emptyMap(),
            coapMetadata = emptyMap(),
        )
        val meta = BootstrapDiagnosticRecorder.record(observation)
        assertFalse(meta.appearsOpaque)
        assertTrue(meta.archiveSignatures.contains("size=32"))
        assertFalse(meta.archiveSignatures.any { it.contains("Encrypted") })
    }
}
