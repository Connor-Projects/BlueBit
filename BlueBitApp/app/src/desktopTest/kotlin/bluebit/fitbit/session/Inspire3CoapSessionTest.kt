package bluebit.fitbit.session

import bluebit.fitbit.protocol.BootstrapDiagnosticRecorder
import bluebit.fitbit.protocol.BootstrapRawResponse
import bluebit.fitbit.protocol.ProtocolLayer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class Inspire3CoapSessionTest {

    private class FakeHost(
        private val initResult: Inspire3CoapInitialisationResult = Inspire3CoapInitialisationResult.Connected(
            endpointReady = true,
            dtlsEstablished = true,
            authPrerequisitesMet = true,
        ),
    ) : Inspire3CoapSessionHost {
        var initCalls = 0
        var shutdownCalls = 0
        var sendCalls = 0
        var throwOnInit: Throwable? = null
        var sendResult: Inspire3BootstrapResult = Inspire3BootstrapResult.Success(
            BootstrapRawResponse(
                responseClass = 2,
                detail = 5,
                body = byteArrayOf(1, 2, 3),
                responseTimestampMs = 1_000L,
            ),
        )
        var sendGate: CompletableDeferred<Unit>? = null
        var sendStarted = CompletableDeferred<Unit>()
        var reportedProgress: List<ProtocolLayer> = emptyList()
        var initGate: CompletableDeferred<Unit>? = null
        val initStarted = CompletableDeferred<Unit>()

        override suspend fun initialize(
            ownerToken: Any,
            onProgress: (ProtocolLayer) -> Unit,
        ): Inspire3CoapInitialisationResult {
            initCalls++
            initStarted.complete(Unit)
            reportedProgress.forEach(onProgress)
            initGate?.await()
            throwOnInit?.let { throw it }
            return initResult
        }

        override suspend fun sendGet(
            path: String,
            query: Map<String, String>,
            onRequestSent: (Long) -> Unit,
        ): Inspire3BootstrapResult {
            sendCalls++
            sendStarted.complete(Unit)
            sendGate?.await()
            onRequestSent(500L)
            return sendResult
        }

        override suspend fun shutdown() {
            shutdownCalls++
        }
    }

    private fun session(
        host: Inspire3CoapSessionHost,
        ownership: Inspire3PeripheralOwnership = Inspire3PeripheralOwnership(),
        address: String = "AA:BB:CC:DD:EE:FF",
        requestTimeoutMs: Long = 1_000L,
    ) = Inspire3CoapSession(
        deviceAddress = address,
        host = host,
        ownership = ownership,
        requestTimeoutMs = requestTimeoutMs,
    )

    @Test
    fun `session creation initialises to Ready and reports readiness explicitly`() = runTest {
        val host = FakeHost()
        val session = session(host)

        val state = session.initialise()

        val ready = assertIs<Inspire3CoapSessionState.Ready>(state)
        assertEquals("AA:BB:CC:DD:EE:FF", ready.deviceAddress)
        assertTrue(ready.endpointReady)
        assertTrue(ready.dtlsEstablished)
        assertTrue(ready.authPrerequisitesMet)
        assertEquals(1, host.initCalls)
        assertEquals(state, session.state.value)
    }

    @Test
    fun `single owner enforcement rejects a second session for the same peripheral`() = runTest {
        val ownership = Inspire3PeripheralOwnership()
        val firstHost = FakeHost()
        val secondHost = FakeHost()
        val first = session(firstHost, ownership).also { it.initialise() }
        val second = session(secondHost, ownership)

        val state = second.initialise()

        val unavailable = assertIs<Inspire3CoapSessionState.TransportUnavailable>(state)
        assertEquals(ProtocolLayer.BLE, unavailable.layer)
        assertEquals(0, secondHost.initCalls)
        assertTrue(ownership.isOwnedByOther(null))
        assertTrue(second.isClosed)
        // The first session still owns the peripheral until it disconnects.
        assertTrue(first.state.value is Inspire3CoapSessionState.Ready)
        first.disconnect()
        assertEquals(1, firstHost.shutdownCalls)
    }

    @Test
    fun `manager reuses a live session for the same address and replaces it on device change`() = runTest {
        val hosts = mutableMapOf<String, FakeHost>()
        val ownership = Inspire3PeripheralOwnership()
        val manager = Inspire3CoapSessionManager(
            hostFactory = { address ->
                FakeHost().also { hosts[address] = it }
            },
            ownership = ownership,
        )

        val first = manager.connect("AA:BB:CC:DD:EE:01").getOrThrow()
        val same = manager.connect("AA:BB:CC:DD:EE:01").getOrThrow()
        assertSame(first, same)
        assertEquals(1, hosts["AA:BB:CC:DD:EE:01"]!!.initCalls)

        val second = manager.connect("AA:BB:CC:DD:EE:02").getOrThrow()
        assertTrue(first.isClosed)
        assertEquals(1, hosts["AA:BB:CC:DD:EE:01"]!!.shutdownCalls)
        assertEquals("AA:BB:CC:DD:EE:02", second.deviceAddress)
        assertSame(second, manager.activeSession())
        manager.disconnectAll()
        assertFalse(ownership.isOwned())
    }

    @Test
    fun `reconnect after disconnect creates a fresh session instead of reusing stale state`() = runTest {
        var hostCreations = 0
        val hosts = mutableListOf<FakeHost>()
        val ownership = Inspire3PeripheralOwnership()
        val manager = Inspire3CoapSessionManager(
            hostFactory = {
                hostCreations++
                FakeHost().also { hosts += it }
            },
            ownership = ownership,
        )

        val first = manager.connect("AA:BB:CC:DD:EE:01").getOrThrow()
        manager.disconnect("AA:BB:CC:DD:EE:01")
        assertTrue(first.isClosed)
        assertEquals(1, hosts.single().shutdownCalls)

        val reconnected = manager.connect("AA:BB:CC:DD:EE:01").getOrThrow()
        assertTrue(reconnected !== first)
        assertEquals(2, hostCreations)
        assertEquals(2, hosts.size)
        manager.disconnectAll()
        assertFalse(ownership.isOwned())
    }

    @Test
    fun `manager fails cleanly when host factory or initialisation fails`() = runTest {
        val ownership = Inspire3PeripheralOwnership()
        val throwingManager = Inspire3CoapSessionManager(
            hostFactory = { throw IllegalStateException("no adapter") },
            ownership = ownership,
        )
        assertTrue(throwingManager.connect("AA:BB:CC:DD:EE:01").isFailure)
        assertTrue(throwingManager.activeSession() == null)

        val host = FakeHost()
        host.throwOnInit = IllegalStateException("partial stack")
        val manager = Inspire3CoapSessionManager(hostFactory = { host }, ownership = ownership)
        val result = manager.connect("AA:BB:CC:DD:EE:01")
        assertTrue(result.isFailure)
        assertEquals(1, host.shutdownCalls)
        assertTrue(ownership.currentOwner() == null)
    }

    @Test
    fun `transport unavailable is returned when endpoint is not ready`() = runTest {
        val host = FakeHost(
            Inspire3CoapInitialisationResult.Connected(
                endpointReady = false,
                dtlsEstablished = false,
                authPrerequisitesMet = false,
                unavailableLayer = ProtocolLayer.DTLS,
                detail = "fail-closed",
            ),
        )
        val session = session(host)
        val state = session.initialise()
        val ready = assertIs<Inspire3CoapSessionState.Ready>(state)
        assertFalse(ready.endpointReady)
        assertEquals(ProtocolLayer.DTLS, ready.unavailableLayer)

        val result = session.getForBootstrap(BootstrapDiagnosticRecorder.SYNC_DUMP_PATH)

        val unavailable = assertIs<Inspire3BootstrapResult.TransportUnavailable>(result)
        assertEquals(ProtocolLayer.DTLS, unavailable.layer)
        assertEquals(0, host.sendCalls)
    }

    @Test
    fun `authentication is never inferred from BLE or DTLS and returns AuthUnavailable`() = runTest {
        val host = FakeHost(
            Inspire3CoapInitialisationResult.Connected(
                endpointReady = true,
                dtlsEstablished = true,
                authPrerequisitesMet = false,
            ),
        )
        val session = session(host)
        val state = session.initialise()
        val ready = assertIs<Inspire3CoapSessionState.Ready>(state)
        assertTrue(ready.endpointReady)
        assertTrue(ready.dtlsEstablished)
        assertFalse(ready.authPrerequisitesMet)

        val result = session.getForBootstrap(BootstrapDiagnosticRecorder.SYNC_DUMP_PATH)

        assertIs<Inspire3BootstrapResult.AuthUnavailable>(result)
        assertEquals(0, host.sendCalls)
    }

    @Test
    fun `successful bootstrap request is delegated only after readiness and auth`() = runTest {
        val host = FakeHost()
        val session = session(host)
        session.initialise()

        val result = session.getForBootstrap(
            BootstrapDiagnosticRecorder.SYNC_DUMP_PATH,
            query = mapOf("t" to "pair"),
        )

        val success = assertIs<Inspire3BootstrapResult.Success>(result)
        assertEquals(2, success.response.responseClass)
        assertEquals(5, success.response.detail)
        assertEquals(1, host.sendCalls)
    }

    @Test
    fun `non-sync-dump path is rejected without touching transport`() = runTest {
        val host = FakeHost()
        val session = session(host)
        session.initialise()

        val result = session.getForBootstrap("/sync/response")

        assertIs<Inspire3BootstrapResult.UnexpectedResponse>(result)
        assertEquals(0, host.sendCalls)
    }

    @Test
    fun `pending request is invalidated by disconnect and cannot return success`() = runTest {
        val host = FakeHost()
        val gate = CompletableDeferred<Unit>()
        host.sendGate = gate
        val session = session(host)
        session.initialise()

        val request = async {
            session.getForBootstrap(BootstrapDiagnosticRecorder.SYNC_DUMP_PATH)
        }
        host.sendStarted.await()
        runCurrent()

        session.disconnect()
        val result = request.await()
        gate.complete(Unit)
        runCurrent()

        assertEquals(Inspire3BootstrapResult.Disconnected, result)
        assertEquals(1, host.shutdownCalls)
        assertIs<Inspire3CoapSessionState.Disconnected>(session.state.value)
    }

    @Test
    fun `request timeout returns Timeout without hanging`() = runTest {
        val host = FakeHost()
        host.sendGate = CompletableDeferred()
        val session = session(host, requestTimeoutMs = 500L)
        session.initialise()

        val request = async {
            session.getForBootstrap(BootstrapDiagnosticRecorder.SYNC_DUMP_PATH)
        }
        host.sendStarted.await()
        advanceTimeBy(501L)
        runCurrent()

        val result = request.await()
        val timeout = assertIs<Inspire3BootstrapResult.Timeout>(result)
        assertEquals(500L, timeout.timeoutMs)
    }

    @Test
    fun `unexpected transport exception maps to UnexpectedResponse`() = runTest {
        val host = FakeHost()
        host.sendResult = Inspire3BootstrapResult.UnexpectedResponse("malformed frame")
        val session = session(host)
        session.initialise()

        val result = session.getForBootstrap(BootstrapDiagnosticRecorder.SYNC_DUMP_PATH)

        val unexpected = assertIs<Inspire3BootstrapResult.UnexpectedResponse>(result)
        assertEquals("malformed frame", unexpected.detail)
    }

    @Test
    fun `initialisation failure rolls back partial host resources and releases ownership`() = runTest {
        val ownership = Inspire3PeripheralOwnership()
        val host = FakeHost()
        host.throwOnInit = IllegalStateException("native stack failed")
        val session = session(host, ownership)

        val state = session.initialise()

        val failed = assertIs<Inspire3CoapSessionState.Failed>(state)
        assertEquals(ProtocolLayer.BLE, failed.layer)
        assertEquals(1, host.shutdownCalls)
        assertFalse(ownership.isOwned())
        assertTrue(session.isClosed)
        assertEquals(Inspire3BootstrapResult.Disconnected, session.getForBootstrap(BootstrapDiagnosticRecorder.SYNC_DUMP_PATH))
    }

    @Test
    fun `host-reported initialisation failure is rolled back and attributed`() = runTest {
        val ownership = Inspire3PeripheralOwnership()
        val host = FakeHost(Inspire3CoapInitialisationResult.Failed(ProtocolLayer.GATTLINK, "gattlink setup failed"))
        val session = session(host, ownership)

        val state = session.initialise()

        val failed = assertIs<Inspire3CoapSessionState.Failed>(state)
        assertEquals(ProtocolLayer.GATTLINK, failed.layer)
        assertEquals("gattlink setup failed", failed.detail)
        assertEquals(1, host.shutdownCalls)
        assertFalse(ownership.isOwned())
        val request = session.getForBootstrap(BootstrapDiagnosticRecorder.SYNC_DUMP_PATH)
        assertEquals(Inspire3BootstrapResult.Disconnected, request)
    }

    @Test
    fun `host-reported DTLS and CoAP failures preserve the failing layer`() = runTest {
        for (layer in listOf(ProtocolLayer.DTLS, ProtocolLayer.COAP)) {
            val ownership = Inspire3PeripheralOwnership()
            val host = FakeHost(Inspire3CoapInitialisationResult.Failed(layer, "failed at $layer"))
            val session = session(host, ownership)

            val state = session.initialise()

            val failed = assertIs<Inspire3CoapSessionState.Failed>(state)
            assertEquals(layer, failed.layer)
            assertEquals("failed at $layer", failed.detail)
            assertEquals(1, host.shutdownCalls)
            assertFalse(ownership.isOwned())
        }
    }

    @Test
    fun `initialisation reports host progress layers`() = runTest {
        val host = FakeHost().apply {
            reportedProgress = listOf(ProtocolLayer.GATTLINK, ProtocolLayer.DTLS)
        }
        val session = session(host)
        val states = mutableListOf<Inspire3CoapSessionState>()
        val collector = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            session.state.collect { states += it }
        }

        session.initialise()
        collector.cancel()

        assertTrue(states.contains(Inspire3CoapSessionState.Initialising(ProtocolLayer.BLE)))
        assertTrue(states.contains(Inspire3CoapSessionState.Initialising(ProtocolLayer.GATTLINK)))
        assertTrue(states.contains(Inspire3CoapSessionState.Initialising(ProtocolLayer.DTLS)))
        assertTrue(states.last() is Inspire3CoapSessionState.Ready)
        assertTrue(session.state.value is Inspire3CoapSessionState.Ready)
    }

    @Test
    fun `disconnect is idempotent, releases ownership and cleans up once`() = runTest {
        val ownership = Inspire3PeripheralOwnership()
        val host = FakeHost()
        val session = session(host, ownership)
        session.initialise()

        session.disconnect()
        session.disconnect()

        assertEquals(1, host.shutdownCalls)
        assertFalse(ownership.isOwned())
        assertIs<Inspire3CoapSessionState.Disconnected>(session.state.value)
        assertEquals(Inspire3BootstrapResult.Disconnected, session.getForBootstrap(BootstrapDiagnosticRecorder.SYNC_DUMP_PATH))
    }

    @Test
    fun `disconnect during host initialisation invalidates the session`() = runTest {
        val ownership = Inspire3PeripheralOwnership()
        val host = FakeHost().apply { initGate = CompletableDeferred() }
        val session = session(host, ownership)
        val initialisation = async { session.initialise() }
        host.initStarted.await()
        runCurrent()

        session.disconnect()
        host.initGate!!.complete(Unit)
        val state = initialisation.await()

        assertEquals(Inspire3CoapSessionState.Disconnected, state)
        assertEquals(1, host.shutdownCalls)
        assertFalse(ownership.isOwned())
        assertEquals(Inspire3BootstrapResult.Disconnected, session.getForBootstrap(BootstrapDiagnosticRecorder.SYNC_DUMP_PATH))
    }

    @Test
    fun `peripheral ownership blocks diagnostics while session owns it`() = runTest {
        val ownership = Inspire3PeripheralOwnership()
        val session = session(FakeHost(), ownership)
        session.initialise()

        assertTrue(ownership.isOwnedByOther(null))
        assertEquals("Inspire3CoapSession", ownership.ownerLabel())

        session.disconnect()
        assertFalse(ownership.isOwnedByOther(null))
        assertTrue(ownership.tryClaim("AA:BB:CC", Any(), "diagnostic"))
    }
}
