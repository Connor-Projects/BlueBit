package com.fitbit.goldengate.bindings.coap

import java.util.concurrent.atomic.AtomicInteger

/**
 * Tracks whether the current thread is executing a native-dispatched CoAP handler callback.
 *
 * Native endpoint lifecycle operations use `Loop_InvokeSync`; invoking them from a callback
 * running on the single GG RunLoop thread would block the loop against itself. Kotlin lifecycle
 * entry points call [assertNotInCallback] before touching native state.
 */
internal object CoapCallbackContext {
    private val depth = AtomicInteger(0)

    @Volatile
    private var activeThreadId: Long = 0L

    fun enter() {
        val previous = depth.getAndIncrement()
        if (previous == 0) {
            activeThreadId = Thread.currentThread().id
        }
    }

    fun exit() {
        val remaining = depth.decrementAndGet()
        if (remaining == 0) {
            activeThreadId = 0L
        }
    }

    fun isCurrentThreadInCallback(): Boolean =
        depth.get() > 0 && activeThreadId == Thread.currentThread().id

    fun assertNotInCallback() {
        if (isCurrentThreadInCallback()) {
            throw CoapResourceHandlerException(
                "Cannot perform CoAP endpoint lifecycle operation from inside a handler callback on the GG RunLoop thread",
            )
        }
    }
}
