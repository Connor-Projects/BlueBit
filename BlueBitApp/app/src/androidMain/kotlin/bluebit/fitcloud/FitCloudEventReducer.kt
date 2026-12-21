package bluebit.fitcloud

import bluebit.core.bluetooth.BleLogTag
import bluebit.core.bluetooth.bleLogWatchdog
import bluebit.core.connection.ConnectionState
import bluebit.core.provider.DisconnectClassification
import bluebit.core.provider.ProviderError
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Reduces the ordered [FitCloudConnectorEvent] stream into provider state.
 *
 * Ordering guarantees (single collector, no suspension between writes):
 * - [FitCloudConnectorEvent.Disconnected] writes [lastDisconnectReason] and
 *   [disconnectClassification] BEFORE publishing
 *   [ConnectionState.Disconnected], so any observer of the disconnected
 *   state is guaranteed the classification is already populated.
 * - `PRE_CONNECTING` and `CONNECTED` clear the classification: the new
 *   connection attempt's first event always follows the previous attempt's
 *   `Disconnected` in stream order, so stream-order clearing attributes
 *   each reason to the attempt that produced it. Stale reasons cannot
 *   suppress retries for a newer attempt.
 *
 * Kept Android-free (pure Kotlin + core types) so unit tests can drive it
 * directly.
 */
internal class FitCloudEventReducer {

    val connectionState = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    val lastDisconnectReason = MutableStateFlow<FitCloudDisconnectReason?>(null)
    val disconnectClassification = MutableStateFlow<DisconnectClassification?>(null)
    val errors = MutableSharedFlow<ProviderError>(extraBufferCapacity = 16)

    fun onEvent(event: FitCloudConnectorEvent) {
        when (event) {
            is FitCloudConnectorEvent.StateChanged -> onStateChanged(event.state)
            is FitCloudConnectorEvent.Disconnected -> onDisconnected(event.reason)
            is FitCloudConnectorEvent.ErrorOccurred -> onConnectorError(event.error)
        }
    }

    private fun onStateChanged(state: FitCloudConnectorState) {
        bleLogWatchdog.info(BleLogTag.PROVIDER_CONNECTOR, "FitCloud connector state: $state")
        when (state) {
            // New attempt boundary: drop any classification left by the
            // previous attempt before it can be attributed to this one.
            FitCloudConnectorState.PRE_CONNECTING,
            FitCloudConnectorState.CONNECTED,
            -> {
                lastDisconnectReason.value = null
                disconnectClassification.value = null
            }
            else -> Unit
        }
        connectionState.value = when (state) {
            FitCloudConnectorState.DISCONNECTED -> ConnectionState.Disconnected
            FitCloudConnectorState.PRE_CONNECTING,
            FitCloudConnectorState.CONNECTING -> ConnectionState.Connecting
            FitCloudConnectorState.PRE_CONNECTED -> ConnectionState.DiscoveringServices
            FitCloudConnectorState.CONNECTED -> ConnectionState.Connected
        }
    }

    private fun onDisconnected(reason: FitCloudDisconnectReason) {
        val classification = reason.toDisconnectClassification()
        lastDisconnectReason.value = reason
        disconnectClassification.value = classification
        if (classification != DisconnectClassification.RETRYABLE) {
            errors.tryEmit(ProviderError.DisconnectRejected(classification))
        }
        connectionState.value = ConnectionState.Disconnected
    }

    private fun onConnectorError(error: FitCloudConnectorError) {
        errors.tryEmit(
            ProviderError.ConnectorRetry(
                retryNumber = error.retryNumber,
                willRetry = error.willRetry,
                detail = error.detail,
            ),
        )
    }

    private fun FitCloudDisconnectReason.toDisconnectClassification(): DisconnectClassification = when (this) {
        FitCloudDisconnectReason.LoginRejected,
        FitCloudDisconnectReason.BindRejected,
        -> DisconnectClassification.AUTHENTICATION_REJECTED

        FitCloudDisconnectReason.BluetoothDisabled -> DisconnectClassification.BLUETOOTH_DISABLED

        FitCloudDisconnectReason.OtaInProgress,
        FitCloudDisconnectReason.AutoReconnectDisabled,
        FitCloudDisconnectReason.UserClosed,
        -> DisconnectClassification.TERMINAL

        FitCloudDisconnectReason.Initializing,
        FitCloudDisconnectReason.TemporaryDisconnect,
        FitCloudDisconnectReason.Unknown,
        -> DisconnectClassification.RETRYABLE
    }
}
