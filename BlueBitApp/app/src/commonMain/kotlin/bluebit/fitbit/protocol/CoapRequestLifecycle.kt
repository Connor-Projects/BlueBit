package bluebit.fitbit.protocol

import java.util.concurrent.atomic.AtomicBoolean

/**
 * Idempotent cleanup handle for a single native CoAP response listener.
 *
 * The native reference can arrive before or after cleanup (normal completion, error,
 * exception, coroutine cancellation). [cleanupOnce] cancels exactly once; a reference
 * registered after cleanup is cancelled immediately so it cannot leak.
 */
class CoapNativeListenerCleanup(
    private val cancelNative: (Long) -> Unit,
) {
    private val lock = Any()
    private val cleanedUp = AtomicBoolean(false)
    private var nativeReference: Long = 0L

    fun setNativeReference(reference: Long) {
        val cancelImmediately = synchronized(lock) {
            nativeReference = reference
            reference != 0L && cleanedUp.get()
        }
        if (cancelImmediately) cancelNative(reference)
    }

    fun cleanupOnce() {
        val referenceToCancel = synchronized(lock) {
            if (cleanedUp.compareAndSet(false, true)) {
                val reference = nativeReference
                nativeReference = 0L
                reference
            } else {
                0L
            }
        }
        if (referenceToCancel != 0L) cancelNative(referenceToCancel)
    }

    fun isCleanedUp(): Boolean = cleanedUp.get()
}

/**
 * Guarantees listener cleanup on every completion path, including exceptions and coroutine
 * cancellation. Used by `CoapEndpoint.sendRequest`.
 */
suspend fun <T> withCoapListenerCleanup(
    cleanup: () -> Unit,
    block: suspend () -> T,
): T {
    try {
        return block()
    } finally {
        cleanup()
    }
}
