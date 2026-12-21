package bluebit.fitbit

import bluebit.bluetooth.FakeBleConnection
import bluebit.core.bluetooth.BleDevice
import bluebit.core.connection.ConnectionState
import bluebit.core.devices.InMemoryDeviceProfileRepository
import bluebit.core.pairing.PairedDeviceRecord
import bluebit.fitbit.session.Inspire3BootstrapResult
import bluebit.fitbit.session.Inspire3CoapInitialisationResult
import bluebit.fitbit.session.Inspire3CoapSession
import bluebit.fitbit.session.Inspire3CoapSessionHost
import bluebit.fitbit.session.Inspire3ConnectionSessionOwner
import bluebit.fitbit.protocol.ProtocolLayer
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class FitbitProviderSessionOwnerTest {

    private class FakeHost : Inspire3CoapSessionHost {
        var shutdownCalls = 0

        override suspend fun initialize(
            ownerToken: Any,
            onProgress: (ProtocolLayer) -> Unit,
        ): Inspire3CoapInitialisationResult =
            Inspire3CoapInitialisationResult.Connected(endpointReady = false, unavailableLayer = null)

        override suspend fun sendGet(
            path: String,
            query: Map<String, String>,
            onRequestSent: (Long) -> Unit,
        ): Inspire3BootstrapResult = Inspire3BootstrapResult.Disconnected

        override suspend fun shutdown() {
            shutdownCalls++
        }
    }

    private class FakeOwner : Inspire3ConnectionSessionOwner {
        val connected = mutableListOf<String>()
        val disconnected = mutableListOf<String?>()
        var connectFailure: Throwable? = null
        val host = FakeHost()
        val session = Inspire3CoapSession("D8:9E:C1:BA:3D:E4", host)

        override suspend fun connect(deviceAddress: String): Result<Inspire3CoapSession> {
            connected += deviceAddress
            connectFailure?.let { return Result.failure(it) }
            return Result.success(session)
        }

        override suspend fun disconnect(deviceAddress: String?) {
            disconnected += deviceAddress
            session.disconnect()
        }

        override fun activeSession(): Inspire3CoapSession = session
    }

    private val inspire3 = BleDevice("D8:9E:C1:BA:3D:E4", "Inspire 3")

    private fun provider(owner: FakeOwner) = FitbitProvider(
        profileRepository = InMemoryDeviceProfileRepository(emptyList()),
        connectionFactory = { FakeBleConnection() },
        diagnosticsFactory = { emptyList() },
        inspire3SessionOwner = owner,
    )

    @Test
    fun `provider connect acquires the single Inspire 3 session owner`() = runTest {
        val owner = FakeOwner()
        val provider = provider(owner)
        val emitted = mutableListOf<PairedDeviceRecord>()
        backgroundScope.launch { provider.pairedDeviceEvents.collect { emitted += it } }
        runCurrent()

        val result = provider.connect(inspire3, FakeBleConnection())
        runCurrent()

        assertTrue(result.isSuccess)
        assertEquals(listOf("D8:9E:C1:BA:3D:E4"), owner.connected)
        assertEquals(ConnectionState.Connected, provider.connectionState.value)
        assertEquals(1, emitted.size)
    }

    @Test
    fun `provider disconnect terminates the Inspire 3 session`() = runTest {
        val owner = FakeOwner()
        val provider = provider(owner)
        val connection = FakeBleConnection()

        assertTrue(provider.connect(inspire3, connection).isSuccess)
        provider.disconnect(connection)

        assertEquals(listOf<String?>("D8:9E:C1:BA:3D:E4"), owner.disconnected)
        assertTrue(owner.session.isClosed)
        assertEquals(ConnectionState.Disconnected, provider.connectionState.value)
        assertEquals(ConnectionState.Disconnected, connection.state.value)
    }

    @Test
    fun `provider reports failure when session owner connection fails`() = runTest {
        val owner = FakeOwner()
        owner.connectFailure = IllegalStateException("session init failed")
        val provider = provider(owner)
        val emitted = mutableListOf<PairedDeviceRecord>()
        backgroundScope.launch { provider.pairedDeviceEvents.collect { emitted += it } }
        runCurrent()

        val result = provider.connect(inspire3, FakeBleConnection())
        runCurrent()

        assertTrue(result.isFailure)
        assertTrue(emitted.isEmpty())
        assertEquals(ConnectionState.Disconnected, provider.connectionState.value)
    }
}
