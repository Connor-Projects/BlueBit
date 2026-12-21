package bluebit.fitbit.session

import bluebit.fitbit.diagnostics.DtlsProbeStateMachine
import bluebit.fitbit.diagnostics.DtlsStatusInterpretation
import bluebit.fitbit.diagnostics.ProbeStage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/** Outcome of waiting for the production DTLS handshake. */
sealed interface Inspire3DtlsHandshakeOutcome {
    data class Established(
        val state: Int?,
        val code: Int?,
        val transientErrorCount: Int,
    ) : Inspire3DtlsHandshakeOutcome

    data class Failed(
        val state: Int?,
        val code: Int?,
        val error: String,
        val transientErrorCount: Int,
    ) : Inspire3DtlsHandshakeOutcome

    data class TimedOut(
        val timeoutMs: Long,
        val state: Int?,
        val code: Int?,
        val transientErrorCount: Int,
    ) : Inspire3DtlsHandshakeOutcome
}

/**
 * Production DTLS readiness gate.
 *
 * Reuses the existing [DtlsProbeStateMachine] semantics: TLS state 2 establishes the
 * session, transient `-10601` errors keep waiting, terminal errors fail, and late
 * session notifications cannot resurrect a terminal failure. The caller owns the
 * timeout budget and native stack cleanup.
 */
class Inspire3DtlsHandshake(
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
) {
    companion object {
        const val DEFAULT_TIMEOUT_MS: Long = DtlsProbeStateMachine.DEFAULT_HANDSHAKE_TIMEOUT_MS
    }

    private val machine = DtlsProbeStateMachine()
    private val completion = CompletableDeferred<DtlsStatusInterpretation>()

    init {
        require(timeoutMs > 0L) { "timeoutMs must be positive" }
        machine.transitionTo(ProbeStage.BLE_CONNECTION)
        machine.transitionTo(ProbeStage.BLE_DISCOVERY)
        machine.transitionTo(ProbeStage.GATTLINK_SERVICE_CHECK)
        machine.transitionTo(ProbeStage.GATTLINK_SETUP)
        machine.transitionTo(ProbeStage.DTLS_HANDSHAKE)
    }

    val transientErrorCount: Int get() = machine.transientErrorCount
    val dtlsState: Int? get() = machine.dtlsState
    val dtlsCode: Int? get() = machine.dtlsCode
    val error: String? get() = machine.error

    /** Forward a native DTLS status callback. Safe to call after completion. */
    fun onStatus(state: Int, code: Int): DtlsStatusInterpretation {
        val interpretation = machine.onDtlsStatusChange(state, code)
        when (interpretation) {
            DtlsStatusInterpretation.SESSION_ESTABLISHED ->
                completion.complete(DtlsStatusInterpretation.SESSION_ESTABLISHED)

            DtlsStatusInterpretation.ERROR ->
                completion.complete(DtlsStatusInterpretation.ERROR)

            DtlsStatusInterpretation.PENDING -> Unit
        }
        return interpretation
    }

    suspend fun await(): Inspire3DtlsHandshakeOutcome {
        val interpretation = withTimeoutOrNull(timeoutMs) { completion.await() }
        return when (interpretation) {
            DtlsStatusInterpretation.SESSION_ESTABLISHED -> Inspire3DtlsHandshakeOutcome.Established(
                state = machine.dtlsState,
                code = machine.dtlsCode,
                transientErrorCount = machine.transientErrorCount,
            )

            DtlsStatusInterpretation.ERROR -> Inspire3DtlsHandshakeOutcome.Failed(
                state = machine.dtlsState,
                code = machine.dtlsCode,
                error = machine.error ?: "DTLS handshake failed",
                transientErrorCount = machine.transientErrorCount,
            )

            null -> Inspire3DtlsHandshakeOutcome.TimedOut(
                timeoutMs = timeoutMs,
                state = machine.dtlsState,
                code = machine.dtlsCode,
                transientErrorCount = machine.transientErrorCount,
            )

            DtlsStatusInterpretation.PENDING -> Inspire3DtlsHandshakeOutcome.TimedOut(
                timeoutMs = timeoutMs,
                state = machine.dtlsState,
                code = machine.dtlsCode,
                transientErrorCount = machine.transientErrorCount,
            )
        }
    }
}
