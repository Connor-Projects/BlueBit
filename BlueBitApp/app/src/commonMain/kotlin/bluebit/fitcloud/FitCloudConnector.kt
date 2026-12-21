package bluebit.fitcloud

import kotlinx.coroutines.flow.Flow

/**
 * SDK-free abstraction over the FitCloud connector, exposing only the
 * operations [bluebit.fitcloud.AndroidFitCloudProvider] actually uses.
 *
 * The production implementation ([SdkFitCloudConnector]) delegates to the
 * WearKit `FcConnector`; tests use [bluebit.fitcloud.FakeFitCloudConnector].
 * This interface intentionally mirrors SDK semantics 1:1 — it must never
 * expose or select `AuthMode.AUTO`, and `bindOrLogin` keeps its meaning:
 * `true` = BIND, `false` = LOGIN.
 */
interface FitCloudConnector {

    /** Connection lifecycle states, mirroring WearKit `ConnectorState`. */
    val states: Flow<FitCloudConnectorState>

    /**
     * Single ordered stream of connector events. Unlike [states], a
     * `DISCONNECTED` transition is fused with its disconnect reason into one
     * [FitCloudConnectorEvent.Disconnected], and retriable connector errors
     * arrive as [FitCloudConnectorEvent.ErrorOccurred]. Reasons are sampled
     * synchronously at the SDK emission boundary — collectors must not read
     * connector state to recover them.
     */
    val events: Flow<FitCloudConnectorEvent>

    /** Bluetooth device currently attached to the connector, if any. */
    val connectedDevice: FitCloudConnectedDevice?

    /**
     * Request a connection. Fire-and-forget: the SDK accepts the call and the
     * outcome arrives asynchronously via [states]. `bindOrLogin` selects the
     * auth mode (true=BIND, false=LOGIN) together with [userId].
     */
    fun connect(
        address: String,
        userId: String,
        bindOrLogin: Boolean,
        sex: Boolean,
        age: Int,
        height: Float,
        weight: Float,
    )

    /** Close the connector and any in-flight connection attempt. */
    fun close()

    /** Set the SDK transport-level auto-reconnect policy. */
    fun setAutoReconnectMode(mode: FitCloudAutoReconnectMode)

    /** Device info for the connected device. Throws on SDK failure (callers wrap). */
    fun deviceInfo(): FitCloudDeviceInfo

    /** LCD shape info for the connected device. */
    suspend fun lcdShapeInfo(): FitCloudLcdShapeInfo

    /** Watch-face (dial) push info for the connected device. */
    suspend fun dialPushInfo(): FitCloudDialPushInfo

    /** UI customization info for the connected device. */
    suspend fun uiInfo(): FitCloudUiInfo
}

/** Mirrors `com.topstep.wearkit.base.connector.ConnectorState` (5 values). */
enum class FitCloudConnectorState {
    DISCONNECTED,
    PRE_CONNECTING,
    CONNECTING,
    PRE_CONNECTED,
    CONNECTED,
}

/** Ordered connector event. See [FitCloudConnector.events]. */
sealed interface FitCloudConnectorEvent {
    data class StateChanged(val state: FitCloudConnectorState) : FitCloudConnectorEvent
    data class Disconnected(val reason: FitCloudDisconnectReason) : FitCloudConnectorEvent
    data class ErrorOccurred(val error: FitCloudConnectorError) : FitCloudConnectorEvent
}

/**
 * SDK-independent disconnect classification, mirroring WearKit
 * `DisconnectedReason` (9 values). Sampled by the adapter while the SDK
 * disconnect cause is still current.
 */
sealed interface FitCloudDisconnectReason {
    /** Device rejected LOGIN auth (`AUTH_LOGIN_FAILED`). Never auto-BIND. */
    data object LoginRejected : FitCloudDisconnectReason

    /** Device rejected BIND auth (`AUTH_BIND_FAILED`). Never auto-retry. */
    data object BindRejected : FitCloudDisconnectReason

    /** Bluetooth adapter disabled (`BT_DISABLED`). Environmental. */
    data object BluetoothDisabled : FitCloudDisconnectReason

    /** Disconnect during OTA/DFU (`DISCONNECT_DFU`). Do not retry. */
    data object OtaInProgress : FitCloudDisconnectReason

    /** SDK auto-reconnect policy disabled further attempts. */
    data object AutoReconnectDisabled : FitCloudDisconnectReason

    /** Intentional close (`ACTIVE_CLOSE`), e.g. user disconnect. */
    data object UserClosed : FitCloudDisconnectReason

    /** Connector in init state (`INIT_STATE`). */
    data object Initializing : FitCloudDisconnectReason

    /** Temporary/transport drop (`DISCONNECT_TEMPORARY`). Retryable. */
    data object TemporaryDisconnect : FitCloudDisconnectReason

    /** Unclassified failure (`ERROR_UNKNOWN`). Treated as retryable. */
    data object Unknown : FitCloudDisconnectReason
}

/**
 * SDK-independent connector error. Emitted for every failure the SDK
 * reports on its error channel — including terminal ones
 * (`willRetry=false`, e.g. `FcAuthException`). Authentication classification
 * must come from [FitCloudConnectorEvent.Disconnected.reason], never from
 * [willRetry] alone.
 */
data class FitCloudConnectorError(
    val retryNumber: Int,
    val willRetry: Boolean,
    val detail: String? = null,
)

/** Mirrors `com.topstep.wearkit.base.connector.AutoReconnectMode`. */
enum class FitCloudAutoReconnectMode {
    NEVER,
    LOW_POWER,
    BALANCED,
    LOW_LATENCY,
}

/** Bluetooth identity of the connected device (SDK-free). */
data class FitCloudConnectedDevice(
    val address: String,
    val name: String?,
)

/** Device-info fields used by pairing records and the device-info diagnostic. */
data class FitCloudDeviceInfo(
    val project: String?,
    val patch: String?,
    val flash: String?,
    val app: String?,
    val icType: String,
)

/** LCD shape fields used by the provider's read-only diagnostic report. */
data class FitCloudLcdShapeInfo(
    val lcd: Int,
    val width: Int,
    val height: Int,
    val isCircle: Boolean,
    val corners: Int,
)

/** Watch-face push fields used by the provider's read-only diagnostic report. */
data class FitCloudDialPushInfo(
    val currentDialNum: Int,
    val currentBinVersion: Int,
    val currentPosition: Int,
    val toolVersion: String,
    val dialSpaceCount: Int,
)

/** UI info fields used by the provider's read-only diagnostic report. */
data class FitCloudUiInfo(
    val uiNum: Int,
    val uiSerial: Int,
    val styleIndex: Int,
)
