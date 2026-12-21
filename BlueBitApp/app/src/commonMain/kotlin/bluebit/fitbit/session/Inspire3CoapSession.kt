package bluebit.fitbit.session

import bluebit.fitbit.protocol.BootstrapDiagnosticRecorder
import bluebit.fitbit.protocol.BootstrapRawResponse
import bluebit.fitbit.protocol.ProtocolLayer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Typed result of a bootstrap-oriented request through the production Inspire 3 session.
 *
 * [Success] carries the existing transient [BootstrapRawResponse] so
 * [bluebit.fitbit.protocol.BootstrapDiagnosticSession] keeps owning metadata reduction and
 * redaction. Raw archive bodies are never stored in session state or exposed to the UI.
 */
sealed interface Inspire3BootstrapResult {
    data class Success(val response: BootstrapRawResponse) : Inspire3BootstrapResult
    data object Disconnected : Inspire3BootstrapResult
    data class TransportUnavailable(val layer: ProtocolLayer, val detail: String? = null) : Inspire3BootstrapResult
    data class AuthUnavailable(val detail: String? = null) : Inspire3BootstrapResult
    data class Timeout(val timeoutMs: Long? = null) : Inspire3BootstrapResult
    data class UnexpectedResponse(val detail: String) : Inspire3BootstrapResult
}

/**
 * Common bootstrap-facing view of the single Inspire 3 CoAP session.
 * Only GET /sync/dump is accepted; the session rejects every other path before I/O.
 */
interface Inspire3BootstrapTransport {
    suspend fun getForBootstrap(
        path: String,
        query: Map<String, String> = emptyMap(),
        onRequestSent: (Long) -> Unit = {},
    ): Inspire3BootstrapResult
}

/** Result of bringing up the single production Inspire 3 session owner. */
sealed interface Inspire3CoapInitialisationResult {
    /**
     * The BLE/GATT owner is established. [endpointReady] reports whether the
     * GoldenGate/DTLS/CoAP endpoint is usable; partial readiness is explicit rather than
     * being reported as a usable transport.
     */
    data class Connected(
        val endpointReady: Boolean,
        val dtlsEstablished: Boolean = false,
        val authPrerequisitesMet: Boolean = false,
        val unavailableLayer: ProtocolLayer? = null,
        val detail: String? = null,
    ) : Inspire3CoapInitialisationResult

    data class Failed(
        val layer: ProtocolLayer,
        val detail: String? = null,
    ) : Inspire3CoapInitialisationResult

    data object Disconnected : Inspire3CoapInitialisationResult
}

/**
 * Platform-owned transport lifecycle seam. The production Android implementation owns the
 * single GATT connection, Gattlink TX serialization, GoldenGate/DTLS stack and CoAP endpoint.
 * Hosts must be created only by [Inspire3CoapSessionManager]; no consumer creates its own stack.
 */
interface Inspire3CoapSessionHost {
    suspend fun initialize(
        ownerToken: Any,
        onProgress: (ProtocolLayer) -> Unit = {},
    ): Inspire3CoapInitialisationResult
    suspend fun sendGet(
        path: String,
        query: Map<String, String>,
        onRequestSent: (Long) -> Unit,
    ): Inspire3BootstrapResult

    suspend fun shutdown()
}

/** Observable lifecycle/readiness state of one Inspire 3 session. Payload-free. */
sealed interface Inspire3CoapSessionState {
    data object Disconnected : Inspire3CoapSessionState
    data class Initialising(val layer: ProtocolLayer) : Inspire3CoapSessionState

    data class Ready(
        val deviceAddress: String,
        val endpointReady: Boolean,
        val dtlsEstablished: Boolean = false,
        val authPrerequisitesMet: Boolean = false,
        val unavailableLayer: ProtocolLayer? = null,
        val detail: String? = null,
    ) : Inspire3CoapSessionState

    data class TransportUnavailable(val layer: ProtocolLayer, val detail: String? = null) : Inspire3CoapSessionState
    data class AuthUnavailable(val detail: String? = null) : Inspire3CoapSessionState
    data class Failed(val layer: ProtocolLayer, val detail: String? = null) : Inspire3CoapSessionState
}

/**
 * Peripherals can only be owned by one session at a time. Diagnostics use
 * [isOwnedByOther] before calling `connectGatt` so they never compete with production.
 */
class Inspire3PeripheralOwnership {
    data class Owner(val token: Any, val deviceAddress: String, val label: String)

    private val owner = AtomicReference<Owner?>(null)

    fun tryClaim(deviceAddress: String, token: Any, label: String): Boolean {
        while (true) {
            val current = owner.get()
            if (current == null) {
                if (owner.compareAndSet(null, Owner(token, deviceAddress, label))) return true
            } else {
                return current.token === token
            }
        }
    }

    fun release(token: Any): Boolean {
        val current = owner.get() ?: return false
        return current.token === token && owner.compareAndSet(current, null)
    }

    fun currentOwner(): Owner? = owner.get()
    fun ownerLabel(): String? = owner.get()?.label
    fun ownerDeviceAddress(): String? = owner.get()?.deviceAddress
    fun isOwned(): Boolean = owner.get() != null

    /** True when an owner different from [token] holds the peripheral. A null token is a diagnostic caller. */
    fun isOwnedByOther(token: Any?): Boolean {
        val current = owner.get() ?: return false
        return current.token !== token
    }

    companion object {
        val global: Inspire3PeripheralOwnership = Inspire3PeripheralOwnership()
    }
}

/**
 * Single production owner of one connected Inspire 3 communication session.
 *
 * It owns lifecycle state, peripheral ownership, request timeout/invalidation and the
 * bootstrap-facing transport contract. All requests still flow through the existing
 * [bluebit.fitbit.protocol.BootstrapDiagnosticSession]; this class is not a second bootstrap
 * implementation and retains no response bodies.
 */
class Inspire3CoapSession(
    val deviceAddress: String,
    private val host: Inspire3CoapSessionHost,
    private val ownership: Inspire3PeripheralOwnership = Inspire3PeripheralOwnership.global,
    private val requestTimeoutMs: Long = DEFAULT_REQUEST_TIMEOUT_MS,
) : Inspire3BootstrapTransport {

    companion object {
        const val DEFAULT_REQUEST_TIMEOUT_MS: Long = 10_000L
    }

    init {
        require(requestTimeoutMs > 0L) { "requestTimeoutMs must be positive" }
    }

    private val initMutex = Mutex()
    private val ownerToken = Any()
    private val generation = AtomicLong(0L)
    private val hostInitializeStarted = AtomicBoolean(false)
    private val hostShutdownDone = AtomicBoolean(false)
    private val activeRequestsLock = Any()
    private val activeRequests = mutableSetOf<Job>()

    @Volatile
    private var closed = false

    @Volatile
    private var ownershipClaimed = false

    private val _state = MutableStateFlow<Inspire3CoapSessionState>(Inspire3CoapSessionState.Disconnected)
    val state: StateFlow<Inspire3CoapSessionState> = _state.asStateFlow()

    val isClosed: Boolean get() = closed

    /** Bring up the single session owner. Idempotent while already Ready. */
    suspend fun initialise(): Inspire3CoapSessionState = initMutex.withLock {
        if (closed) return Inspire3CoapSessionState.Disconnected
        val current = _state.value
        if (current is Inspire3CoapSessionState.Ready || current is Inspire3CoapSessionState.Initialising) return current

        if (!ownership.tryClaim(deviceAddress, ownerToken, "Inspire3CoapSession")) {
            closed = true
            val blocked = Inspire3CoapSessionState.TransportUnavailable(
                ProtocolLayer.BLE,
                "Inspire 3 peripheral $deviceAddress is already owned by ${ownership.ownerLabel() ?: "another owner"}",
            )
            _state.value = blocked
            return blocked
        }
        ownershipClaimed = true
        val initialGeneration = generation.incrementAndGet()
        _state.value = Inspire3CoapSessionState.Initialising(ProtocolLayer.BLE)

        hostInitializeStarted.set(true)
        val result = try {
            host.initialize(ownerToken) { layer ->
                if (!closed && generation.get() == initialGeneration) {
                    _state.value = Inspire3CoapSessionState.Initialising(layer)
                }
            }
        } catch (e: CancellationException) {
            rollbackInitialisation()
            throw e
        } catch (e: Throwable) {
            rollbackInitialisation()
            val failed = Inspire3CoapSessionState.Failed(
                ProtocolLayer.BLE,
                "Session initialisation failed: ${e.message ?: e::class.java.simpleName}",
            )
            _state.value = failed
            return failed
        }

        if (closed) {
            rollbackInitialisation()
            _state.value = Inspire3CoapSessionState.Disconnected
            return Inspire3CoapSessionState.Disconnected
        }

        return when (result) {
            is Inspire3CoapInitialisationResult.Connected -> {
                // Never infer authentication from BLE/DTLS: only explicit host evidence is used.
                val ready = Inspire3CoapSessionState.Ready(
                    deviceAddress = deviceAddress,
                    endpointReady = result.endpointReady,
                    dtlsEstablished = result.dtlsEstablished,
                    authPrerequisitesMet = result.authPrerequisitesMet,
                    unavailableLayer = if (result.endpointReady) result.unavailableLayer else {
                        result.unavailableLayer ?: ProtocolLayer.DTLS
                    },
                    detail = result.detail,
                )
                _state.value = ready
                ready
            }

            is Inspire3CoapInitialisationResult.Failed -> {
                rollbackInitialisation()
                val failed = Inspire3CoapSessionState.Failed(
                    result.layer,
                    result.detail ?: "Transport initialisation failed",
                )
                _state.value = failed
                failed
            }

            Inspire3CoapInitialisationResult.Disconnected -> {
                rollbackInitialisation()
                _state.value = Inspire3CoapSessionState.Disconnected
                Inspire3CoapSessionState.Disconnected
            }
        }
    }

    override suspend fun getForBootstrap(
        path: String,
        query: Map<String, String>,
        onRequestSent: (Long) -> Unit,
    ): Inspire3BootstrapResult {
        if (path != BootstrapDiagnosticRecorder.SYNC_DUMP_PATH) {
            return Inspire3BootstrapResult.UnexpectedResponse("Bootstrap transport only permits GET /sync/dump")
        }
        bootstrapPrecondition()?.let { return it }

        val generationAtStart = generation.get()
        return coroutineScope {
            val requestJob = async(start = CoroutineStart.LAZY) {
                val timed = withTimeoutOrNull(requestTimeoutMs) {
                    host.sendGet(path, query, onRequestSent)
                }
                timed ?: Inspire3BootstrapResult.Timeout(requestTimeoutMs)
            }
            synchronized(activeRequestsLock) { activeRequests.add(requestJob) }
            try {
                requestJob.start()
                val result = requestJob.await()
                if (invalidatedSince(generationAtStart)) Inspire3BootstrapResult.Disconnected else result
            } catch (e: CancellationException) {
                if (invalidatedSince(generationAtStart)) {
                    Inspire3BootstrapResult.Disconnected
                } else {
                    throw e
                }
            } catch (e: Throwable) {
                if (invalidatedSince(generationAtStart)) {
                    Inspire3BootstrapResult.Disconnected
                } else {
                    Inspire3BootstrapResult.UnexpectedResponse(e.message ?: e::class.java.simpleName)
                }
            } finally {
                synchronized(activeRequestsLock) { activeRequests.remove(requestJob) }
            }
        }
    }

    /** Cancel pending work, release the peripheral, roll back host resources. Idempotent. */
    suspend fun disconnect() {
        generation.incrementAndGet()
        closed = true
        val jobs = synchronized(activeRequestsLock) {
            activeRequests.toList().also { activeRequests.clear() }
        }
        jobs.forEach { it.cancel() }
        _state.value = Inspire3CoapSessionState.Disconnected
        shutdownHostOnce()
        if (ownershipClaimed) {
            ownership.release(ownerToken)
            ownershipClaimed = false
        }
    }

    private fun bootstrapPrecondition(): Inspire3BootstrapResult? {
        if (closed) return Inspire3BootstrapResult.Disconnected
        return when (val current = _state.value) {
            Inspire3CoapSessionState.Disconnected -> Inspire3BootstrapResult.Disconnected
            is Inspire3CoapSessionState.Initialising ->
                Inspire3BootstrapResult.TransportUnavailable(current.layer, "Inspire 3 transport is initialising")
            is Inspire3CoapSessionState.TransportUnavailable ->
                Inspire3BootstrapResult.TransportUnavailable(current.layer, current.detail)
            is Inspire3CoapSessionState.AuthUnavailable ->
                Inspire3BootstrapResult.AuthUnavailable(current.detail)
            is Inspire3CoapSessionState.Failed ->
                Inspire3BootstrapResult.TransportUnavailable(current.layer, current.detail)
            is Inspire3CoapSessionState.Ready -> when {
                !current.endpointReady -> Inspire3BootstrapResult.TransportUnavailable(
                    current.unavailableLayer ?: ProtocolLayer.DTLS,
                    current.detail,
                )
                !current.authPrerequisitesMet ->
                    Inspire3BootstrapResult.AuthUnavailable("Authentication prerequisites are not established")
                else -> null
            }
        }
    }

    private fun invalidatedSince(generationAtStart: Long): Boolean =
        closed || generation.get() != generationAtStart || _state.value !is Inspire3CoapSessionState.Ready

    private suspend fun rollbackInitialisation() {
        closed = true
        generation.incrementAndGet()
        shutdownHostOnce()
        if (ownershipClaimed) {
            ownership.release(ownerToken)
            ownershipClaimed = false
        }
    }

    private suspend fun shutdownHostOnce() {
        if (hostInitializeStarted.get() && hostShutdownDone.compareAndSet(false, true)) {
            try {
                host.shutdown()
            } catch (_: Throwable) {
                // Shutdown is best-effort; ownership is still released by the caller.
            }
        }
    }
}

/** Session owner consumed by [bluebit.fitbit.FitbitProvider] for Inspire 3 connections. */
interface Inspire3ConnectionSessionOwner {
    suspend fun connect(deviceAddress: String): Result<Inspire3CoapSession>
    suspend fun disconnect(deviceAddress: String? = null)
    fun activeSession(): Inspire3CoapSession?
}

/**
 * Enforces one active Inspire 3 session. Reconnecting the same address safely reuses a
 * live session; a different address or closed session closes the old owner first and
 * creates a fresh session (never reusing stale transport state).
 */
class Inspire3CoapSessionManager(
    private val hostFactory: (deviceAddress: String) -> Inspire3CoapSessionHost,
    private val ownership: Inspire3PeripheralOwnership = Inspire3PeripheralOwnership.global,
    private val requestTimeoutMs: Long = Inspire3CoapSession.DEFAULT_REQUEST_TIMEOUT_MS,
) : Inspire3ConnectionSessionOwner {

    private val mutex = Mutex()

    @Volatile
    private var currentSession: Inspire3CoapSession? = null

    @Volatile
    private var currentAddress: String? = null

    private val _activeSession = MutableStateFlow<Inspire3CoapSession?>(null)
    val activeSessionFlow: StateFlow<Inspire3CoapSession?> = _activeSession.asStateFlow()

    override fun activeSession(): Inspire3CoapSession? = currentSession

    override suspend fun connect(deviceAddress: String): Result<Inspire3CoapSession> = mutex.withLock {
        val existing = currentSession
        if (existing != null && !existing.isClosed && currentAddress == deviceAddress) {
            return@withLock Result.success(existing)
        }
        if (existing != null) closeActiveLocked()

        val host = try {
            hostFactory(deviceAddress)
        } catch (e: Throwable) {
            return@withLock Result.failure(
                IllegalStateException(
                    "Failed to create Inspire 3 session host: ${e.message ?: e::class.java.simpleName}",
                    e,
                ),
            )
        }
        val session = Inspire3CoapSession(deviceAddress, host, ownership, requestTimeoutMs)
        val state = session.initialise()
        if (state is Inspire3CoapSessionState.Ready) {
            currentSession = session
            currentAddress = deviceAddress
            _activeSession.value = session
            Result.success(session)
        } else {
            session.disconnect()
            Result.failure(
                IllegalStateException("Inspire 3 session initialisation failed: ${failureMessage(state)}"),
            )
        }
    }

    override suspend fun disconnect(deviceAddress: String?) = mutex.withLock {
        if (currentSession == null) return@withLock
        if (deviceAddress == null || currentAddress == deviceAddress) closeActiveLocked()
    }

    suspend fun disconnectAll() = disconnect(null)

    private suspend fun closeActiveLocked() {
        val session = currentSession
        currentSession = null
        currentAddress = null
        _activeSession.value = null
        session?.disconnect()
    }

    private fun failureMessage(state: Inspire3CoapSessionState): String = when (state) {
        is Inspire3CoapSessionState.Failed ->
            "${state.layer.displayName}${state.detail?.let { ": $it" } ?: ""}"
        is Inspire3CoapSessionState.TransportUnavailable ->
            "${state.layer.displayName}${state.detail?.let { ": $it" } ?: ""}"
        is Inspire3CoapSessionState.AuthUnavailable -> "auth unavailable${state.detail?.let { ": $it" } ?: ""}"
        is Inspire3CoapSessionState.Initialising -> "initialising at ${state.layer.displayName}"
        Inspire3CoapSessionState.Disconnected -> "disconnected"
        is Inspire3CoapSessionState.Ready -> "ready"
    }
}
