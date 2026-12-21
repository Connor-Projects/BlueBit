package bluebit.fitcloud

import bluebit.core.connection.ConnectionState
import bluebit.core.provider.DisconnectClassification
import bluebit.core.provider.ProviderError
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * Unit tests for [FitCloudEventReducer]: event ordering, atomic
 * reason-before-state publication, stale-classification clearing, and
 * disconnect classification mapping.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class FitCloudEventReducerTest {

    private fun reducer() = FitCloudEventReducer()

    @Test
    fun `state changed maps to connection state`() {
        val r = reducer()
        r.onEvent(FitCloudConnectorEvent.StateChanged(FitCloudConnectorState.CONNECTED))
        assertEquals(ConnectionState.Connected, r.connectionState.value)
        r.onEvent(FitCloudConnectorEvent.StateChanged(FitCloudConnectorState.CONNECTING))
        assertEquals(ConnectionState.Connecting, r.connectionState.value)
        r.onEvent(FitCloudConnectorEvent.StateChanged(FitCloudConnectorState.PRE_CONNECTED))
        assertEquals(ConnectionState.DiscoveringServices, r.connectionState.value)
    }

    @Test
    fun `disconnected publishes classification before disconnected state`() = runTest {
        val r = reducer()
        val collected = mutableListOf<ProviderError>()
        val collectJob = launch(start = CoroutineStart.UNDISPATCHED) {
            r.errors.collect { collected.add(it) }
        }
        runCurrent()

        r.onEvent(FitCloudConnectorEvent.Disconnected(FitCloudDisconnectReason.LoginRejected))
        runCurrent()

        // Reason and classification are already populated at the moment the
        // disconnected state becomes visible — same synchronous onEvent call.
        assertEquals(ConnectionState.Disconnected, r.connectionState.value)
        assertEquals(FitCloudDisconnectReason.LoginRejected, r.lastDisconnectReason.value)
        assertEquals(DisconnectClassification.AUTHENTICATION_REJECTED, r.disconnectClassification.value)
        assertEquals(
            listOf<ProviderError>(ProviderError.DisconnectRejected(DisconnectClassification.AUTHENTICATION_REJECTED)),
            collected,
        )
        collectJob.cancel()
    }

    @Test
    fun `all nine disconnect reasons map to expected classifications`() {
        val cases = listOf(
            FitCloudDisconnectReason.LoginRejected to DisconnectClassification.AUTHENTICATION_REJECTED,
            FitCloudDisconnectReason.BindRejected to DisconnectClassification.AUTHENTICATION_REJECTED,
            FitCloudDisconnectReason.BluetoothDisabled to DisconnectClassification.BLUETOOTH_DISABLED,
            FitCloudDisconnectReason.OtaInProgress to DisconnectClassification.TERMINAL,
            FitCloudDisconnectReason.AutoReconnectDisabled to DisconnectClassification.TERMINAL,
            FitCloudDisconnectReason.UserClosed to DisconnectClassification.TERMINAL,
            FitCloudDisconnectReason.Initializing to DisconnectClassification.RETRYABLE,
            FitCloudDisconnectReason.TemporaryDisconnect to DisconnectClassification.RETRYABLE,
            FitCloudDisconnectReason.Unknown to DisconnectClassification.RETRYABLE,
        )
        for ((reason, expected) in cases) {
            val r = reducer()
            r.onEvent(FitCloudConnectorEvent.Disconnected(reason))
            assertEquals(expected, r.disconnectClassification.value, "reason $reason")
            assertEquals(reason, r.lastDisconnectReason.value)
            assertEquals(ConnectionState.Disconnected, r.connectionState.value)
        }
    }

    @Test
    fun `retryable disconnect does not emit DisconnectRejected`() = runTest {
        val r = reducer()
        val collected = mutableListOf<ProviderError>()
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            r.errors.collect { collected.add(it) }
        }
        runCurrent()

        r.onEvent(FitCloudConnectorEvent.Disconnected(FitCloudDisconnectReason.TemporaryDisconnect))
        runCurrent()

        assertTrue(collected.isEmpty())
        job.cancel()
    }

    @Test
    fun `pre-connecting clears stale classification from previous attempt`() {
        val r = reducer()
        r.onEvent(FitCloudConnectorEvent.Disconnected(FitCloudDisconnectReason.LoginRejected))
        assertEquals(DisconnectClassification.AUTHENTICATION_REJECTED, r.disconnectClassification.value)

        // New attempt's first event arrives in stream order after the old
        // Disconnected — classification must be cleared before it can be
        // attributed to the new attempt.
        r.onEvent(FitCloudConnectorEvent.StateChanged(FitCloudConnectorState.PRE_CONNECTING))

        assertNull(r.disconnectClassification.value)
        assertNull(r.lastDisconnectReason.value)
        assertEquals(ConnectionState.Connecting, r.connectionState.value)
    }

    @Test
    fun `connected clears stale classification`() {
        val r = reducer()
        r.onEvent(FitCloudConnectorEvent.Disconnected(FitCloudDisconnectReason.BindRejected))
        r.onEvent(FitCloudConnectorEvent.StateChanged(FitCloudConnectorState.CONNECTED))

        assertNull(r.disconnectClassification.value)
        assertNull(r.lastDisconnectReason.value)
        assertEquals(ConnectionState.Connected, r.connectionState.value)
    }

    @Test
    fun `stale auth reason cannot survive into a new attempt lifecycle`() {
        val r = reducer()
        // Attempt N fails auth.
        r.onEvent(FitCloudConnectorEvent.Disconnected(FitCloudDisconnectReason.LoginRejected))
        // Attempt N+1 starts and also fails auth — new reason overwrites.
        r.onEvent(FitCloudConnectorEvent.StateChanged(FitCloudConnectorState.PRE_CONNECTING))
        r.onEvent(FitCloudConnectorEvent.Disconnected(FitCloudDisconnectReason.BindRejected))

        assertEquals(FitCloudDisconnectReason.BindRejected, r.lastDisconnectReason.value)
        assertEquals(DisconnectClassification.AUTHENTICATION_REJECTED, r.disconnectClassification.value)
    }

    @Test
    fun `connector error emits ConnectorRetry without touching connection state`() = runTest {
        val r = reducer()
        r.onEvent(FitCloudConnectorEvent.StateChanged(FitCloudConnectorState.CONNECTING))
        val before = r.connectionState.value
        val collected = mutableListOf<ProviderError>()
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            r.errors.collect { collected.add(it) }
        }
        runCurrent()

        r.onEvent(
            FitCloudConnectorEvent.ErrorOccurred(
                FitCloudConnectorError(retryNumber = 2, willRetry = true, detail = "timeout"),
            ),
        )
        runCurrent()

        assertEquals(before, r.connectionState.value)
        assertEquals(
            listOf<ProviderError>(ProviderError.ConnectorRetry(retryNumber = 2, willRetry = true, detail = "timeout")),
            collected,
        )
        job.cancel()
    }

    @Test
    fun `willRetry false alone does not classify as auth rejection`() {
        val r = reducer()
        // A terminal connector error with no accompanying Disconnected event
        // must not produce an authentication classification.
        r.onEvent(
            FitCloudConnectorEvent.ErrorOccurred(
                FitCloudConnectorError(retryNumber = 1, willRetry = false),
            ),
        )
        assertNull(r.disconnectClassification.value)
        assertEquals(ConnectionState.Disconnected, r.connectionState.value)
    }

    @Test
    fun `full auth failure sequence preserves sdk ordering`() = runTest {
        val r = reducer()
        val collected = mutableListOf<ProviderError>()
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            r.errors.collect { collected.add(it) }
        }
        runCurrent()

        // Mirrors SDK terminal path: ConnectorError(retryContinue=false)
        // then DISCONNECTED — in that order.
        r.onEvent(
            FitCloudConnectorEvent.ErrorOccurred(
                FitCloudConnectorError(retryNumber = 1, willRetry = false, detail = "auth"),
            ),
        )
        r.onEvent(FitCloudConnectorEvent.Disconnected(FitCloudDisconnectReason.LoginRejected))
        runCurrent()

        assertEquals(2, collected.size)
        assertTrue(collected[0] is ProviderError.ConnectorRetry)
        assertTrue(collected[1] is ProviderError.DisconnectRejected)
        assertEquals(ConnectionState.Disconnected, r.connectionState.value)
        job.cancel()
    }

    @Test
    fun `events flow helper emits state and disconnect consistently`() = runTest {
        val fake = FakeFitCloudConnector()
        val r = reducer()
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            fake.events.collect { r.onEvent(it) }
        }
        runCurrent()
        fake.emitState(FitCloudConnectorState.CONNECTED)
        runCurrent()
        assertEquals(ConnectionState.Connected, r.connectionState.value)

        fake.emitState(FitCloudConnectorState.DISCONNECTED)
        runCurrent()
        // emitState(DISCONNECTED) maps to Disconnected(Unknown) → RETRYABLE
        assertEquals(DisconnectClassification.RETRYABLE, r.disconnectClassification.value)
        assertEquals(ConnectionState.Disconnected, r.connectionState.value)
        job.cancel()
    }

    @Test
    fun `first error event is observable`() = runTest {
        val r = reducer()
        val deferred = async(start = CoroutineStart.UNDISPATCHED) {
            r.errors.first()
        }
        runCurrent()
        r.onEvent(
            FitCloudConnectorEvent.ErrorOccurred(
                FitCloudConnectorError(retryNumber = 7, willRetry = true),
            ),
        )
        val event = deferred.await()
        assertEquals(ProviderError.ConnectorRetry(retryNumber = 7, willRetry = true), event)
    }
}
