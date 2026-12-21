package bluebit.fitbit.session

import bluebit.fitbit.protocol.BootstrapDiagnosticRecorder
import bluebit.fitbit.protocol.BootstrapRawResponse
import bluebit.fitbit.protocol.ProtocolLayer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class Inspire3GoldenGateSessionHostTest {

    private class FakePairingOwner : Inspire3PairingTransportOwner {
        var pairResult = true
        var pairFailure: Throwable? = null
        var mtu = 185
        var submitStatus = 0
        val paired = mutableListOf<Pair<String, Any>>()
        val submitted = mutableListOf<Pair<Int, ByteArray>>()
        var attachCalls = 0
        var detachCalls = 0
        var disconnectCalls = 0
        var notificationSink: ((ByteArray) -> Unit)? = null
        var writeCompletion: ((Int) -> Unit)? = null

        override suspend fun pair(deviceAddress: String, ownerToken: Any): Boolean {
            paired += deviceAddress to ownerToken
            pairFailure?.let { throw it }
            return pairResult
        }

        override fun negotiatedMtu(): Int = mtu

        override fun attachSession(onNotification: (ByteArray) -> Unit, onWriteComplete: (Int) -> Unit) {
            attachCalls++
            notificationSink = onNotification
            writeCompletion = onWriteComplete
        }

        override fun detachSession() {
            detachCalls++
            notificationSink = null
            writeCompletion = null
        }

        override fun submitSerializedWrite(seq: Int, data: ByteArray): Int {
            submitted += seq to data
            return submitStatus
        }

        override fun disconnect() {
            disconnectCalls++
        }

        fun completeWrite(status: Int) {
            writeCompletion?.invoke(status)
        }
    }

    private class FakeRuntime : Inspire3GoldenGateRuntime {
        var startCalls = 0
        var closeCalls = 0
        var duringStart: ((Int, Int) -> Unit) -> Unit = {}
        var startFailure: Throwable? = null
        var getFailure: Throwable? = null
        var startGate: CompletableDeferred<Unit>? = null
        val startStarted = CompletableDeferred<Unit>()
        val notifications = mutableListOf<ByteArray>()
        val getCalls = mutableListOf<Triple<String, Map<String, String>, Long>>()
        var response = BootstrapRawResponse(
            responseClass = 2,
            detail = 5,
            body = byteArrayOf(0x01, 0x02),
            responseTimestampMs = 2_000L,
        )

        override suspend fun start(onDtlsStatus: (state: Int, code: Int) -> Unit) {
            startCalls++
            startStarted.complete(Unit)
            startGate?.await()
            startFailure?.let { throw it }
            duringStart(onDtlsStatus)
        }

        override fun onNotification(data: ByteArray) {
            notifications += data
        }

        override suspend fun get(
            path: String,
            query: Map<String, String>,
            onRequestSent: (Long) -> Unit,
        ): BootstrapRawResponse {
            getCalls += Triple(path, query, 1_000L)
            onRequestSent(1_000L)
            getFailure?.let { throw it }
            return response
        }

        override fun close() {
            closeCalls++
        }
    }

    private class FakeRuntimeFactory(
        private val runtime: FakeRuntime,
        private val address: String = "AA:BB:CC:DD:EE:FF",
        private val mtu: Int = 185,
    ) : Inspire3GoldenGateRuntimeFactory {
        var createCalls = 0
        var createFailure: Throwable? = null
        var lastTxSink: ((ByteArray) -> Int)? = null
        var lastMtu: Int? = null

        override fun create(
            deviceAddress: String,
            negotiatedMtu: Int,
            txSink: (ByteArray) -> Int,
        ): Inspire3GoldenGateRuntime {
            createCalls++
            assertEquals(address, deviceAddress)
            lastMtu = negotiatedMtu
            lastTxSink = txSink
            createFailure?.let { throw it }
            return runtime
        }
    }

    private fun host(
        pairingOwner: FakePairingOwner = FakePairingOwner(),
        runtime: FakeRuntime = FakeRuntime(),
        factory: FakeRuntimeFactory = FakeRuntimeFactory(runtime),
        timeoutMs: Long = 1_000L,
    ) = Inspire3GoldenGateSessionHost(
        deviceAddress = "AA:BB:CC:DD:EE:FF",
        pairingOwner = pairingOwner,
        runtimeFactory = factory,
        dtlsHandshakeTimeoutMs = timeoutMs,
    )

    @Test
    fun `initialize pairs once, attaches runtime, serializes tx and reports ready without auth`() = runTest {
        val pairingOwner = FakePairingOwner()
        val runtime = FakeRuntime().apply {
            duringStart = { listener -> listener(2, 0) }
        }
        val factory = FakeRuntimeFactory(runtime)
        val host = host(pairingOwner, runtime, factory)
        val progress = mutableListOf<ProtocolLayer>()
        val gate = Any()

        val result = host.initialize(gate) { progress += it }

        val connected = assertIs<Inspire3CoapInitialisationResult.Connected>(result)
        assertTrue(connected.endpointReady)
        assertTrue(connected.dtlsEstablished)
        assertFalse(connected.authPrerequisitesMet)
        assertEquals(listOf("AA:BB:CC:DD:EE:FF" to gate), pairingOwner.paired)
        assertEquals(1, factory.createCalls)
        assertEquals(185, factory.lastMtu)
        assertEquals(1, runtime.startCalls)
        assertEquals(1, pairingOwner.attachCalls)
        assertEquals(
            listOf(ProtocolLayer.GATT, ProtocolLayer.GATTLINK, ProtocolLayer.DTLS),
            progress,
        )

        // All production TX from the runtime goes through GattlinkTxSerializer and the
        // single pairing owner; the second frame waits for the first completion.
        assertEquals(0, factory.lastTxSink!!(byteArrayOf(0x01, 0x02)))
        assertEquals(0, factory.lastTxSink!!(byteArrayOf(0x03)))
        assertEquals(1, pairingOwner.submitted.size)
        assertContentEquals(byteArrayOf(0x01, 0x02), pairingOwner.submitted.single().second)
        pairingOwner.completeWrite(0)
        assertEquals(2, pairingOwner.submitted.size)
        assertContentEquals(byteArrayOf(0x03), pairingOwner.submitted[1].second)

        pairingOwner.notificationSink!!(byteArrayOf(0xAA.toByte()))
        assertEquals(1, runtime.notifications.size)
        assertContentEquals(byteArrayOf(0xAA.toByte()), runtime.notifications.single())
    }

    @Test
    fun `pairing failure reports GATT failure without creating runtime`() = runTest {
        val pairingOwner = FakePairingOwner().apply { pairResult = false }
        val runtime = FakeRuntime()
        val factory = FakeRuntimeFactory(runtime)
        val host = host(pairingOwner, runtime, factory)

        val result = host.initialize(Any()) {}

        val failed = assertIs<Inspire3CoapInitialisationResult.Failed>(result)
        assertEquals(ProtocolLayer.GATT, failed.layer)
        assertEquals(0, factory.createCalls)
        assertEquals(0, runtime.startCalls)
        assertEquals(1, pairingOwner.disconnectCalls)
    }

    @Test
    fun `runtime construction failure reports GoldenGate unavailable without dropping GATT`() = runTest {
        val pairingOwner = FakePairingOwner()
        val runtime = FakeRuntime()
        val factory = FakeRuntimeFactory(runtime).apply {
            createFailure = IllegalStateException("native bridge unavailable")
        }
        val host = host(pairingOwner, runtime, factory)

        val result = host.initialize(Any()) {}

        val connected = assertIs<Inspire3CoapInitialisationResult.Connected>(result)
        assertFalse(connected.endpointReady)
        assertFalse(connected.dtlsEstablished)
        assertFalse(connected.authPrerequisitesMet)
        assertEquals(ProtocolLayer.GOLDENGATE, connected.unavailableLayer)
        assertTrue(connected.detail.orEmpty().contains("native bridge unavailable"))
        assertEquals(1, factory.createCalls)
        assertEquals(0, runtime.startCalls)
        assertEquals(0, pairingOwner.attachCalls)
        assertEquals(0, pairingOwner.disconnectCalls)
        val request = host.sendGet("/sync/dump", emptyMap()) {}
        assertIs<Inspire3BootstrapResult.TransportUnavailable>(request)
        host.shutdown()
        assertEquals(1, pairingOwner.disconnectCalls)
    }

    @Test
    fun `CoAP startup failure rolls back runtime and hooks without dropping GATT`() = runTest {
        val pairingOwner = FakePairingOwner()
        val runtime = FakeRuntime().apply {
            startFailure = Inspire3TransportStartupException(ProtocolLayer.COAP, "CoAP endpoint attach failed")
        }
        val host = host(pairingOwner, runtime)

        val result = host.initialize(Any()) {}

        val connected = assertIs<Inspire3CoapInitialisationResult.Connected>(result)
        assertFalse(connected.endpointReady)
        assertFalse(connected.dtlsEstablished)
        assertFalse(connected.authPrerequisitesMet)
        assertEquals(ProtocolLayer.COAP, connected.unavailableLayer)
        assertEquals("CoAP endpoint attach failed", connected.detail)
        assertEquals(1, runtime.closeCalls)
        assertEquals(1, pairingOwner.attachCalls)
        assertEquals(1, pairingOwner.detachCalls)
        assertEquals(0, pairingOwner.disconnectCalls)
        val request = host.sendGet("/sync/dump", emptyMap()) {}
        val unavailable = assertIs<Inspire3BootstrapResult.TransportUnavailable>(request)
        assertEquals(ProtocolLayer.COAP, unavailable.layer)
        host.shutdown()
        assertEquals(1, pairingOwner.disconnectCalls)
    }

    @Test
    fun `terminal DTLS failure rolls back runtime and reports DTLS unavailability`() = runTest {
        val pairingOwner = FakePairingOwner()
        val runtime = FakeRuntime().apply {
            duringStart = { listener -> listener(3, -10602) }
        }
        val host = host(pairingOwner, runtime)

        val result = host.initialize(Any()) {}

        val connected = assertIs<Inspire3CoapInitialisationResult.Connected>(result)
        assertFalse(connected.endpointReady)
        assertFalse(connected.dtlsEstablished)
        assertFalse(connected.authPrerequisitesMet)
        assertEquals(ProtocolLayer.DTLS, connected.unavailableLayer)
        assertTrue(connected.detail.orEmpty().contains("DTLS error"))
        assertEquals(1, runtime.closeCalls)
        assertEquals(1, pairingOwner.detachCalls)
        assertEquals(0, pairingOwner.disconnectCalls)
        host.shutdown()
        assertEquals(1, pairingOwner.disconnectCalls)
    }

    @Test
    fun `transient unknown identity error then established session becomes ready`() = runTest {
        val pairingOwner = FakePairingOwner()
        val runtime = FakeRuntime().apply {
            duringStart = { listener ->
                listener(3, -10601)
                listener(2, 0)
            }
        }
        val host = host(pairingOwner, runtime)

        val result = host.initialize(Any()) {}

        val connected = assertIs<Inspire3CoapInitialisationResult.Connected>(result)
        assertTrue(connected.endpointReady)
        assertTrue(connected.dtlsEstablished)
        assertFalse(connected.authPrerequisitesMet)
        assertEquals(0, runtime.closeCalls)
        assertEquals(0, pairingOwner.detachCalls)
    }

    @Test
    fun `DTLS timeout reports DTLS unavailability and releases transport resources`() = runTest {
        val pairingOwner = FakePairingOwner()
        val runtime = FakeRuntime()
        val host = host(pairingOwner, runtime, timeoutMs = 500L)

        val result = host.initialize(Any()) {}

        val connected = assertIs<Inspire3CoapInitialisationResult.Connected>(result)
        assertFalse(connected.endpointReady)
        assertFalse(connected.dtlsEstablished)
        assertEquals(ProtocolLayer.DTLS, connected.unavailableLayer)
        assertTrue(connected.detail.orEmpty().contains("500ms"))
        assertEquals(1, runtime.closeCalls)
        assertEquals(1, pairingOwner.detachCalls)
        assertEquals(0, pairingOwner.disconnectCalls)
        host.shutdown()
        assertEquals(1, pairingOwner.disconnectCalls)
    }

    @Test
    fun `shutdown during runtime initialisation cancels readiness and cleans up once`() = runTest {
        val pairingOwner = FakePairingOwner()
        val runtime = FakeRuntime().apply { startGate = CompletableDeferred() }
        val host = host(pairingOwner, runtime)
        val initialisation = async { host.initialize(Any()) {} }
        runtime.startStarted.await()

        host.shutdown()
        runtime.startGate!!.complete(Unit)
        val result = initialisation.await()

        assertEquals(Inspire3CoapInitialisationResult.Disconnected, result)
        assertEquals(1, runtime.closeCalls)
        assertEquals(1, pairingOwner.detachCalls)
        assertEquals(1, pairingOwner.disconnectCalls)
        assertEquals(Inspire3BootstrapResult.Disconnected, host.sendGet("/sync/dump", emptyMap()) {})
    }

    @Test
    fun `ready host sends through runtime and shutdown cleans up exactly once`() = runTest {
        val pairingOwner = FakePairingOwner()
        val runtime = FakeRuntime().apply {
            duringStart = { listener -> listener(2, 0) }
        }
        val host = host(pairingOwner, runtime)
        assertIs<Inspire3CoapInitialisationResult.Connected>(host.initialize(Any()) {})

        var requestedAt = 0L
        val result = host.sendGet("/sync/dump", mapOf("t" to "pair")) { requestedAt = it }

        val success = assertIs<Inspire3BootstrapResult.Success>(result)
        assertEquals(2, success.response.responseClass)
        assertEquals(1, runtime.getCalls.size)
        assertEquals("/sync/dump", runtime.getCalls.single().first)
        assertEquals(mapOf("t" to "pair"), runtime.getCalls.single().second)
        assertEquals(1_000L, requestedAt)

        host.shutdown()
        host.shutdown()

        assertEquals(1, runtime.closeCalls)
        assertEquals(1, pairingOwner.detachCalls)
        assertEquals(1, pairingOwner.disconnectCalls)
        assertEquals(Inspire3BootstrapResult.Disconnected, host.sendGet("/sync/dump", emptyMap()) {})
    }

    @Test
    fun `runtime request exception maps to unexpected response`() = runTest {
        val pairingOwner = FakePairingOwner()
        val runtime = FakeRuntime().apply {
            duringStart = { listener -> listener(2, 0) }
            getFailure = IllegalStateException("responseFor failed")
        }
        val host = host(pairingOwner, runtime)
        assertIs<Inspire3CoapInitialisationResult.Connected>(host.initialize(Any()) {})

        val result = host.sendGet("/sync/dump", emptyMap()) {}

        val unexpected = assertIs<Inspire3BootstrapResult.UnexpectedResponse>(result)
        assertEquals("responseFor failed", unexpected.detail)
        host.shutdown()
    }

    @Test
    fun `session with production host reports DTLS failure as ready-but-unavailable and keeps GATT owner`() = runTest {
        val pairingOwner = FakePairingOwner()
        val runtime = FakeRuntime().apply {
            duringStart = { listener -> listener(3, -10602) }
        }
        val ownership = Inspire3PeripheralOwnership()
        val productionHost = host(pairingOwner, runtime)
        val session = Inspire3CoapSession(
            deviceAddress = "AA:BB:CC:DD:EE:FF",
            host = productionHost,
            ownership = ownership,
        )

        val state = session.initialise()
        val ready = assertIs<Inspire3CoapSessionState.Ready>(state)
        assertFalse(ready.endpointReady)
        assertFalse(ready.dtlsEstablished)
        assertFalse(ready.authPrerequisitesMet)
        assertEquals(ProtocolLayer.DTLS, ready.unavailableLayer)

        val result = session.getForBootstrap(BootstrapDiagnosticRecorder.SYNC_DUMP_PATH)
        val unavailable = assertIs<Inspire3BootstrapResult.TransportUnavailable>(result)
        assertEquals(ProtocolLayer.DTLS, unavailable.layer)
        assertEquals(0, runtime.getCalls.size)
        assertEquals(0, pairingOwner.disconnectCalls)

        session.disconnect()
        assertFalse(ownership.isOwned())
        assertEquals(1, runtime.closeCalls)
        assertEquals(1, pairingOwner.disconnectCalls)
    }

    @Test
    fun `session with production host exposes endpoint readiness but keeps auth closed`() = runTest {
        val pairingOwner = FakePairingOwner()
        val runtime = FakeRuntime().apply {
            duringStart = { listener -> listener(2, 0) }
        }
        val ownership = Inspire3PeripheralOwnership()
        val productionHost = host(pairingOwner, runtime)
        val session = Inspire3CoapSession(
            deviceAddress = "AA:BB:CC:DD:EE:FF",
            host = productionHost,
            ownership = ownership,
        )

        val state = session.initialise()
        val ready = assertIs<Inspire3CoapSessionState.Ready>(state)
        assertTrue(ready.endpointReady)
        assertTrue(ready.dtlsEstablished)
        assertFalse(ready.authPrerequisitesMet)

        val result = session.getForBootstrap(BootstrapDiagnosticRecorder.SYNC_DUMP_PATH)
        assertIs<Inspire3BootstrapResult.AuthUnavailable>(result)
        assertEquals(0, runtime.getCalls.size)

        session.disconnect()
        assertFalse(ownership.isOwned())
        assertEquals(1, runtime.closeCalls)
        assertEquals(1, pairingOwner.disconnectCalls)
    }
}
