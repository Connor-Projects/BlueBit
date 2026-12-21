package bluebit.fitbit.session

import bluebit.fitbit.protocol.BootstrapRawResponse
import bluebit.fitbit.protocol.ProtocolLayer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select

/**
 * Platform GoldenGate/Gattlink/DTLS/CoAP runtime owned by exactly one
 * [Inspire3CoapSession]. Implementations must not open a BLE/GATT connection: the
 * runtime receives raw Gattlink notifications from the session's single GATT owner
 * and sends every transport frame through [txSink].
 */
interface Inspire3GoldenGateRuntime {
    /** Construct Bridge/Stack/CoapEndpoint and start the native stack. */
    suspend fun start(onDtlsStatus: (state: Int, code: Int) -> Unit)

    /** Feed one Gattlink notification received on the owned GATT connection. */
    fun onNotification(data: ByteArray)

    /**
     * Send one non-blocking-safe GET through the session-owned CoAP endpoint.
     * The caller owns timeout/cancellation; [onRequestSent] records the send timestamp.
     */
    suspend fun get(
        path: String,
        query: Map<String, String>,
        onRequestSent: (Long) -> Unit,
    ): BootstrapRawResponse

    /** Release CoapEndpoint, Stack and Bridge exactly once in reverse construction order. */
    fun close()
}

/** Creates the platform runtime with the session-owned serialized TX callback. */
interface Inspire3GoldenGateRuntimeFactory {
    fun create(
        deviceAddress: String,
        negotiatedMtu: Int,
        txSink: (ByteArray) -> Int,
    ): Inspire3GoldenGateRuntime
}

/** Startup failure attributed to the layer that failed. */
class Inspire3TransportStartupException(
    val layer: ProtocolLayer,
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

/**
 * Adapter over the single GATT owner. Implementations must route pairing, session hooks,
 * serialized GATT writes and disconnect through the existing owner rather than opening
 * another BluetoothGatt.
 */
interface Inspire3PairingTransportOwner {
    suspend fun pair(deviceAddress: String, ownerToken: Any): Boolean
    fun negotiatedMtu(): Int
    fun attachSession(onNotification: (ByteArray) -> Unit, onWriteComplete: (Int) -> Unit)
    fun detachSession()
    fun submitSerializedWrite(seq: Int, data: ByteArray): Int
    fun disconnect()
}

/**
 * Production session host shared by Android and deterministic tests.
 *
 * Lifecycle: pair/validate the existing GATT owner -> prepare serializer -> construct the
 * platform runtime -> attach RX/TX hooks -> start stack -> wait for DTLS session -> publish
 * endpoint readiness. Any failure rolls back every owned resource. Authentication is
 * deliberately never inferred: even after a DTLS session, `authPrerequisitesMet` stays false
 * unless a future evidence-backed authentication flow supplies it.
 */
class Inspire3GoldenGateSessionHost(
    private val deviceAddress: String,
    private val pairingOwner: Inspire3PairingTransportOwner,
    private val runtimeFactory: Inspire3GoldenGateRuntimeFactory,
    private val dtlsHandshakeTimeoutMs: Long = Inspire3DtlsHandshake.DEFAULT_TIMEOUT_MS,
) : Inspire3CoapSessionHost {

    private val lifecycleLock = Any()
    private val txPipeline = Inspire3GattlinkTxPipeline(
        submitWrite = { seq, data -> pairingOwner.submitSerializedWrite(seq, data) },
        nowMs = { System.currentTimeMillis() },
    )

    @Volatile
    private var runtime: Inspire3GoldenGateRuntime? = null

    @Volatile
    private var endpointReady = false

    @Volatile
    private var sessionAttached = false

    @Volatile
    private var cleanupDone = false

    @Volatile
    private var transportUnavailableLayer: ProtocolLayer? = null

    @Volatile
    private var transportUnavailableDetail: String? = null
    private val shutdownSignal = CompletableDeferred<Unit>()

    override suspend fun initialize(
        ownerToken: Any,
        onProgress: (ProtocolLayer) -> Unit,
    ): Inspire3CoapInitialisationResult {
        if (synchronized(lifecycleLock) { cleanupDone }) {
            return Inspire3CoapInitialisationResult.Disconnected
        }
        onProgress(ProtocolLayer.GATT)
        val paired = try {
            pairingOwner.pair(deviceAddress, ownerToken)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            rollback()
            return Inspire3CoapInitialisationResult.Failed(
                ProtocolLayer.GATT,
                "Inspire 3 pairing failed: ${e.message ?: e::class.java.simpleName}",
            )
        }
        if (!paired) {
            rollback()
            return Inspire3CoapInitialisationResult.Failed(
                ProtocolLayer.GATT,
                "Inspire 3 pairing/GATT validation failed",
            )
        }
        if (cleanupDone) return Inspire3CoapInitialisationResult.Disconnected

        txPipeline.reset()
        onProgress(ProtocolLayer.GATTLINK)

        val createdRuntime = try {
            runtimeFactory.create(
                deviceAddress = deviceAddress,
                negotiatedMtu = pairingOwner.negotiatedMtu(),
                txSink = { data -> txPipeline.enqueue(data) },
            )
        } catch (e: CancellationException) {
            rollback()
            throw e
        } catch (e: Throwable) {
            rollbackTransport(
                ProtocolLayer.GOLDENGATE,
                "GoldenGate runtime construction failed: ${e.message ?: e::class.java.simpleName}",
            )
            return Inspire3CoapInitialisationResult.Connected(
                endpointReady = false,
                dtlsEstablished = false,
                authPrerequisitesMet = false,
                unavailableLayer = ProtocolLayer.GOLDENGATE,
                detail = transportUnavailableDetail,
            )
        }

        val discarded = synchronized(lifecycleLock) {
            if (cleanupDone) {
                true
            } else {
                runtime = createdRuntime
                false
            }
        }
        if (discarded) {
            runCatching { createdRuntime.close() }
            return Inspire3CoapInitialisationResult.Disconnected
        }
        val handshake = Inspire3DtlsHandshake(dtlsHandshakeTimeoutMs)

        try {
            pairingOwner.attachSession(
                onNotification = { data -> createdRuntime.onNotification(data) },
                onWriteComplete = { status -> txPipeline.onWriteCompleted(status) },
            )
            sessionAttached = true
            createdRuntime.start { state, code -> handshake.onStatus(state, code) }
        } catch (e: CancellationException) {
            rollback()
            throw e
        } catch (e: Inspire3TransportStartupException) {
            val detail = e.message ?: "GoldenGate transport start failed"
            rollbackTransport(e.layer, detail)
            return Inspire3CoapInitialisationResult.Connected(
                endpointReady = false,
                dtlsEstablished = false,
                authPrerequisitesMet = false,
                unavailableLayer = e.layer,
                detail = detail,
            )
        } catch (e: Throwable) {
            val detail = "GoldenGate transport start failed: ${e.message ?: e::class.java.simpleName}"
            rollbackTransport(ProtocolLayer.GOLDENGATE, detail)
            return Inspire3CoapInitialisationResult.Connected(
                endpointReady = false,
                dtlsEstablished = false,
                authPrerequisitesMet = false,
                unavailableLayer = ProtocolLayer.GOLDENGATE,
                detail = detail,
            )
        }

        if (cleanupDone) return Inspire3CoapInitialisationResult.Disconnected
        onProgress(ProtocolLayer.DTLS)
        val outcome = try {
            coroutineScope {
                val handshakeDeferred = async { handshake.await() }
                val shutdownDeferred = async {
                    shutdownSignal.await()
                    null
                }
                val result = select<Inspire3DtlsHandshakeOutcome?> {
                    handshakeDeferred.onAwait { it }
                    shutdownDeferred.onAwait { null }
                }
                handshakeDeferred.cancel()
                shutdownDeferred.cancel()
                result
            }
        } catch (e: CancellationException) {
            rollback()
            throw e
        }
        if (outcome == null) {
            return Inspire3CoapInitialisationResult.Disconnected
        }

        return when (outcome) {
            is Inspire3DtlsHandshakeOutcome.Established -> {
                transportUnavailableLayer = null
                transportUnavailableDetail = null
                endpointReady = true
                Inspire3CoapInitialisationResult.Connected(
                    endpointReady = true,
                    dtlsEstablished = true,
                    authPrerequisitesMet = false,
                    unavailableLayer = null,
                    detail = "DTLS established; bootstrap authentication prerequisites are not established",
                )
            }

            is Inspire3DtlsHandshakeOutcome.Failed -> {
                val detail = outcome.error.ifBlank { "DTLS handshake failed" }
                rollbackTransport(ProtocolLayer.DTLS, detail)
                Inspire3CoapInitialisationResult.Connected(
                    endpointReady = false,
                    dtlsEstablished = false,
                    authPrerequisitesMet = false,
                    unavailableLayer = ProtocolLayer.DTLS,
                    detail = detail,
                )
            }

            is Inspire3DtlsHandshakeOutcome.TimedOut -> {
                val detail = "DTLS handshake timed out after ${outcome.timeoutMs}ms"
                rollbackTransport(ProtocolLayer.DTLS, detail)
                Inspire3CoapInitialisationResult.Connected(
                    endpointReady = false,
                    dtlsEstablished = false,
                    authPrerequisitesMet = false,
                    unavailableLayer = ProtocolLayer.DTLS,
                    detail = detail,
                )
            }
        }
    }

    override suspend fun sendGet(
        path: String,
        query: Map<String, String>,
        onRequestSent: (Long) -> Unit,
    ): Inspire3BootstrapResult {
        if (cleanupDone) return Inspire3BootstrapResult.Disconnected
        val active: Inspire3GoldenGateRuntime
        synchronized(lifecycleLock) {
            if (!endpointReady) {
                return Inspire3BootstrapResult.TransportUnavailable(
                    transportUnavailableLayer ?: ProtocolLayer.DTLS,
                    transportUnavailableDetail ?: "Inspire 3 endpoint is not ready",
                )
            }
            active = runtime ?: return Inspire3BootstrapResult.Disconnected
        }
        return try {
            Inspire3BootstrapResult.Success(active.get(path, query, onRequestSent))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Inspire3BootstrapResult.UnexpectedResponse(
                e.message ?: e::class.java.simpleName,
            )
        }
    }

    override suspend fun shutdown() {
        rollback()
    }

    private fun rollbackTransport(layer: ProtocolLayer, detail: String) {
        endpointReady = false
        transportUnavailableLayer = layer
        transportUnavailableDetail = detail
        val active: Inspire3GoldenGateRuntime?
        synchronized(lifecycleLock) {
            active = runtime
            runtime = null
        }
        runCatching { active?.close() }
        if (sessionAttached) {
            runCatching { pairingOwner.detachSession() }
            sessionAttached = false
        }
        runCatching { txPipeline.abort("transport initialization failed") }
        txPipeline.reset()
    }

    private suspend fun rollback() {
        val active: Inspire3GoldenGateRuntime?
        synchronized(lifecycleLock) {
            if (cleanupDone) return
            cleanupDone = true
            endpointReady = false
            transportUnavailableLayer = null
            transportUnavailableDetail = null
            active = runtime
            runtime = null
        }
        shutdownSignal.complete(Unit)
        runCatching { active?.close() }
        if (sessionAttached) {
            runCatching { pairingOwner.detachSession() }
            sessionAttached = false
        }
        runCatching { txPipeline.abort("session shutdown") }
        txPipeline.reset()
        runCatching { pairingOwner.disconnect() }
    }
}
