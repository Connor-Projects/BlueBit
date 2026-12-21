package bluebit.fitbit.session

import bluebit.fitbit.diagnostics.GattlinkTxSerializer

/**
 * Production gattlink TX path for the Inspire 3 session.
 *
 * Every transport frame after pairing is enqueued through [GattlinkTxSerializer]; the
 * single-submission invariant is enforced under a lock because Android callbacks arrive on
 * different threads. The session's Android host is the only caller and routes both
 * enqueue and completion through this pipeline.
 */
class Inspire3GattlinkTxPipeline(
    submitWrite: (seq: Int, data: ByteArray) -> Int,
    nowMs: () -> Long,
) {
    companion object {
        /** Same GATT-style status the GoldenGate diagnostic propagates when TX is unavailable. */
        const val TX_STATUS_TRANSPORT_FAILED: Int = 133
    }

    private val lock = Any()
    private val serializer = GattlinkTxSerializer(submitWrite, nowMs)

    /** Enqueue one frame. Returns 0 when accepted, a non-zero platform status when rejected. */
    fun enqueue(data: ByteArray): Int = synchronized(lock) {
        when (val result = serializer.enqueue(data)) {
            is GattlinkTxSerializer.EnqueueResult.Accepted -> 0
            is GattlinkTxSerializer.EnqueueResult.Rejected -> result.status
            GattlinkTxSerializer.EnqueueResult.NotAccepted -> TX_STATUS_TRANSPORT_FAILED
        }
    }

    /** Handle the GATT completion callback for the in-flight write. */
    fun onWriteCompleted(status: Int): GattlinkTxSerializer.CompletionResult = synchronized(lock) {
        serializer.complete(status)
    }

    /** Expire an in-flight write after its completion timeout. */
    fun timeout(seq: Int): GattlinkTxSerializer.TimedOut? = synchronized(lock) {
        serializer.timeout(seq)
    }

    /** Abort all outstanding writes during session cleanup. */
    fun abort(reason: String): List<GattlinkTxSerializer.PendingWrite> = synchronized(lock) {
        serializer.abortAll(reason)
    }

    fun reset() = synchronized(lock) { serializer.reset() }
    fun outstanding(): Int = synchronized(lock) { serializer.outstanding }
    fun queueDepth(): Int = synchronized(lock) { serializer.queueDepth }
    fun isFailed(): Boolean = synchronized(lock) { serializer.isFailed }
    fun failureReason(): String? = synchronized(lock) { serializer.failureReason }
    fun inFlightSeq(): Int? = synchronized(lock) { serializer.inFlight?.seq }
}
