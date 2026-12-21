package bluebit.fitbit.session

import android.bluetooth.BluetoothDevice
import android.util.Log
import bluebit.fitbit.Inspire3PairingHandler
import bluebit.fitbit.protocol.BootstrapRawResponse
import bluebit.fitbit.protocol.DiagnosticReportRedactor
import bluebit.fitbit.protocol.ProtocolLayer
import com.fitbit.goldengate.bindings.Bridge
import com.fitbit.goldengate.bindings.GoldenGate
import com.fitbit.goldengate.bindings.coap.CoapEndpoint
import com.fitbit.goldengate.bindings.coap.data.EmptyOptionValue
import com.fitbit.goldengate.bindings.coap.data.IncomingResponse
import com.fitbit.goldengate.bindings.coap.data.IntOptionValue
import com.fitbit.goldengate.bindings.coap.data.Method
import com.fitbit.goldengate.bindings.coap.data.OpaqueOptionValue
import com.fitbit.goldengate.bindings.coap.data.OutgoingRequestBuilder
import com.fitbit.goldengate.bindings.coap.data.StringOptionValue
import com.fitbit.goldengate.bindings.coap.data.UriQueryOption
import com.fitbit.goldengate.bindings.node.BluetoothAddressNodeKey
import com.fitbit.goldengate.bindings.stack.DtlsSocketNetifGattlinkStackConfig
import com.fitbit.goldengate.bindings.stack.Stack
import kotlinx.coroutines.CancellationException

/**
 * Android production session host for a connected Inspire 3.
 *
 * The host delegates lifecycle and rollback to [Inspire3GoldenGateSessionHost] and binds it
 * to the existing single GATT owner ([Inspire3PairingHandler]) plus the reusable GoldenGate
 * native components (`Bridge`, `Stack` with DSNG config, `CoapEndpoint`). It never calls
 * `connectGatt` and never constructs a diagnostic probe.
 *
 * Authentication boundary: the public Hello/Bootstrap PSK resolver chain is unchanged, so a
 * DTLS bootstrap session can become ready, but `authPrerequisitesMet` remains false. Callers
 * therefore receive typed `AuthUnavailable` for protected bootstrap requests until an
 * evidence-backed per-device authentication flow exists.
 */
class AndroidInspire3CoapSessionHost(
    private val device: BluetoothDevice,
    private val pairingHandler: Inspire3PairingHandler,
    nowMs: () -> Long = { System.currentTimeMillis() },
    runtimeFactory: Inspire3GoldenGateRuntimeFactory = AndroidInspire3GoldenGateRuntimeFactory(nowMs),
) : Inspire3CoapSessionHost {

    private val delegate = Inspire3GoldenGateSessionHost(
        deviceAddress = device.address,
        pairingOwner = AndroidInspire3PairingTransportOwner(device, pairingHandler),
        runtimeFactory = runtimeFactory,
    )

    override suspend fun initialize(
        ownerToken: Any,
        onProgress: (ProtocolLayer) -> Unit,
    ): Inspire3CoapInitialisationResult = delegate.initialize(ownerToken, onProgress)

    override suspend fun sendGet(
        path: String,
        query: Map<String, String>,
        onRequestSent: (Long) -> Unit,
    ): Inspire3BootstrapResult = delegate.sendGet(path, query, onRequestSent)

    override suspend fun shutdown() = delegate.shutdown()
}

/** Binds the shared session host to the existing pairing/GATT owner. */
internal class AndroidInspire3PairingTransportOwner(
    private val device: BluetoothDevice,
    private val pairingHandler: Inspire3PairingHandler,
) : Inspire3PairingTransportOwner {

    override suspend fun pair(deviceAddress: String, ownerToken: Any): Boolean {
        if (device.address != deviceAddress) return false
        return pairingHandler.pairDevice(device, extraCaptureMs = 0L, ownerToken = ownerToken)
    }

    override fun negotiatedMtu(): Int = pairingHandler.negotiatedMtu()

    override fun attachSession(onNotification: (ByteArray) -> Unit, onWriteComplete: (Int) -> Unit) {
        pairingHandler.attachSession(onNotification, onWriteComplete)
    }

    override fun detachSession() {
        pairingHandler.detachSession()
    }

    override fun submitSerializedWrite(seq: Int, data: ByteArray): Int =
        pairingHandler.submitSerializedWrite(seq, data)

    override fun disconnect() {
        pairingHandler.disconnect()
    }
}

/** Creates the Android GoldenGate runtime; injectable for startup/failure boundary tests. */
class AndroidInspire3GoldenGateRuntimeFactory(
    private val clock: () -> Long = { System.currentTimeMillis() },
) : Inspire3GoldenGateRuntimeFactory {
    override fun create(
        deviceAddress: String,
        negotiatedMtu: Int,
        txSink: (ByteArray) -> Int,
    ): Inspire3GoldenGateRuntime = AndroidGoldenGateRuntime(
        deviceAddress = deviceAddress,
        negotiatedMtu = negotiatedMtu,
        clock = clock,
        txSink = txSink,
    )
}

/**
 * Reuses the existing GoldenGate native bindings on the session-owned GATT:
 * - `Bridge` (quiet frame logging) feeds native TxSink/RxSource and routes TX through the
 *   serializer-backed [txSink] callback.
 * - `Stack` uses the documented `DSNG` tracker configuration (`isNode=false`).
 * - `CoapEndpoint` is attached before Bridge/Stack start, matching the proven probe order.
 */
internal class AndroidGoldenGateRuntime(
    private val deviceAddress: String,
    private val negotiatedMtu: Int,
    private val clock: () -> Long,
    private val txSink: (ByteArray) -> Int,
) : Inspire3GoldenGateRuntime {

    companion object {
        private const val TAG = "BlueBitGG_Session"
    }

    private val lock = Any()
    private var bridge: Bridge? = null
    private var stack: Stack? = null
    private var coapEndpoint: CoapEndpoint? = null
    private var closed = false

    override suspend fun start(onDtlsStatus: (state: Int, code: Int) -> Unit) {
        synchronized(lock) {
            if (closed) {
                throw Inspire3TransportStartupException(
                    ProtocolLayer.GOLDENGATE,
                    "GoldenGate runtime was closed before start",
                )
            }
        }

        try {
            GoldenGate.init()
            GoldenGate.check()
        } catch (e: Throwable) {
            throw Inspire3TransportStartupException(
                ProtocolLayer.GOLDENGATE,
                "GoldenGate initialization failed: ${e.message ?: e::class.java.simpleName}",
                e,
            )
        }

        val newBridge = try {
            Bridge(
                onTxData = {},
                onRxData = {},
                onTxDataStatus = { data -> txSink(data) },
                logFrames = false,
            )
        } catch (e: Throwable) {
            throw Inspire3TransportStartupException(
                ProtocolLayer.GOLDENGATE,
                "Bridge creation failed: ${e.message ?: e::class.java.simpleName}",
                e,
            )
        }

        val newStack = try {
            Stack(
                nodeKey = BluetoothAddressNodeKey(deviceAddress),
                transportSinkPtr = newBridge.txSink.getThisPointer(),
                transportSourcePtr = newBridge.rxSource.getThisPointer(),
                stackConfig = DtlsSocketNetifGattlinkStackConfig(),
                isNode = false,
            )
        } catch (e: Throwable) {
            closeResources(null, null, newBridge)
            throw Inspire3TransportStartupException(
                ProtocolLayer.GATTLINK,
                "GoldenGate stack creation failed: ${e.message ?: e::class.java.simpleName}",
                e,
            )
        }
        newStack.setDtlsStatusListener { state, code, _ -> onDtlsStatus(state, code) }

        val newEndpoint = try {
            CoapEndpoint()
        } catch (e: Throwable) {
            closeResources(null, newStack, newBridge)
            throw Inspire3TransportStartupException(
                ProtocolLayer.COAP,
                "CoAP endpoint construction failed: ${e.message ?: e::class.java.simpleName}",
                e,
            )
        }
        try {
            newEndpoint.attach(newStack)
        } catch (e: Throwable) {
            closeResources(newEndpoint, newStack, newBridge)
            throw Inspire3TransportStartupException(
                ProtocolLayer.COAP,
                "CoAP endpoint attach failed: ${e.message ?: e::class.java.simpleName}",
                e,
            )
        }

        synchronized(lock) {
            if (closed) {
                closeResources(newEndpoint, newStack, newBridge)
                throw Inspire3TransportStartupException(
                    ProtocolLayer.GOLDENGATE,
                    "GoldenGate runtime was closed during startup",
                )
            }
            bridge = newBridge
            stack = newStack
            coapEndpoint = newEndpoint
        }

        try {
            newBridge.start()
            newStack.start()
            val stackMtu = (negotiatedMtu - 3).coerceAtLeast(20)
            val mtuResult = newStack.updateMtu(stackMtu)
            Log.i(TAG, "STACK_STARTED negotiatedMtu=$negotiatedMtu stackMtu=$stackMtu updateMtu=$mtuResult")
        } catch (e: Throwable) {
            synchronized(lock) {
                if (bridge === newBridge) bridge = null
                if (stack === newStack) stack = null
                if (coapEndpoint === newEndpoint) coapEndpoint = null
            }
            closeResources(newEndpoint, newStack, newBridge)
            throw Inspire3TransportStartupException(
                ProtocolLayer.GATTLINK,
                "GoldenGate stack start failed: ${e.message ?: e::class.java.simpleName}",
                e,
            )
        }
    }

    override fun onNotification(data: ByteArray) {
        val active = synchronized(lock) { bridge } ?: return
        active.receiveFromBle(data)
    }

    override suspend fun get(
        path: String,
        query: Map<String, String>,
        onRequestSent: (Long) -> Unit,
    ): BootstrapRawResponse {
        val endpoint = synchronized(lock) { coapEndpoint }
            ?: throw IllegalStateException("CoAP endpoint is not initialized")
        val builder = OutgoingRequestBuilder(path, Method.GET)
        query.forEach { (key, value) ->
            builder.option(UriQueryOption(if (value.isBlank()) key else "$key=$value"))
        }
        val request = builder.build()
        onRequestSent(clock())
        val response = endpoint.sendRequest(request)
        val responseCode = response.getResponseCode()
        val body = response.getBody().asData()
        return BootstrapRawResponse(
            responseClass = responseCode.responseClass.toInt(),
            detail = responseCode.detail.toInt(),
            body = body,
            headers = emptyMap(),
            coapMetadata = safeResponseMetadata(response),
            responseTimestampMs = clock(),
        )
    }

    override fun close() {
        val activeBridge: Bridge?
        val activeStack: Stack?
        val activeEndpoint: CoapEndpoint?
        synchronized(lock) {
            if (closed && bridge == null && stack == null && coapEndpoint == null) return
            closed = true
            activeBridge = bridge
            activeStack = stack
            activeEndpoint = coapEndpoint
            bridge = null
            stack = null
            coapEndpoint = null
        }
        closeResources(activeEndpoint, activeStack, activeBridge)
    }

    private fun safeResponseMetadata(response: IncomingResponse): Map<String, String> {
        val metadata = linkedMapOf<String, String>()
        for (option in response.getOptions()) {
            val key = option.number.name.lowercase()
            val safeValue = when (val value = option.value) {
                is IntOptionValue -> value.value.toString()
                is StringOptionValue -> DiagnosticReportRedactor.redact(value.value)
                is OpaqueOptionValue -> "len=${value.value.size}"
                is EmptyOptionValue -> "present"
                else -> "present"
            }
            metadata[key] = safeValue
        }
        return metadata
    }

    private fun closeResources(endpoint: CoapEndpoint?, stack: Stack?, bridge: Bridge?) {
        runCatching { endpoint?.detach() }
            .onFailure { Log.w(TAG, "CoAP detach cleanup failed", it) }
        runCatching { endpoint?.close() }
            .onFailure { Log.w(TAG, "CoAP close cleanup failed", it) }
        runCatching { stack?.close() }
            .onFailure { Log.w(TAG, "Stack close cleanup failed", it) }
        runCatching { bridge?.close() }
            .onFailure { Log.w(TAG, "Bridge close cleanup failed", it) }
    }
}
