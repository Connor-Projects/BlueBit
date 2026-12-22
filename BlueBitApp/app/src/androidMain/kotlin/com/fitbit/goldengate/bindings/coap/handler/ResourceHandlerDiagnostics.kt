package com.fitbit.goldengate.bindings.coap.handler

import android.util.Log

enum class ResourceHandlerFailurePhase {
    HANDLER_EXCEPTION,
    RESPONSE_VALIDATION,
}

/**
 * Sanitized diagnostic record for a contained handler failure. Intentionally excludes exception
 * messages, stack traces, request payloads, response bodies, and native references.
 */
data class ResourceHandlerFailure(
    val sequence: Long,
    val phase: ResourceHandlerFailurePhase,
    val handlerClassName: String,
    val exceptionType: String,
    val timestampMs: Long,
)

/**
 * Bounded, process-local sanitized failure buffer. No Throwable or native object is retained.
 * Callbacks run on the GG RunLoop thread, so recording is a short synchronized append plus a
 * fixed log line.
 */
object ResourceHandlerDiagnostics {
    private const val TAG = "BlueBitCoapHandler"
    private const val MAX_RETAINED_FAILURES = 64

    private val lock = Any()
    private var sequence = 0L
    private val entries = ArrayDeque<ResourceHandlerFailure>()

    internal fun record(
        handlerClassName: String,
        phase: ResourceHandlerFailurePhase,
        throwable: Throwable,
    ): ResourceHandlerFailure {
        val failure = synchronized(lock) {
            val next = ++sequence
            val value = ResourceHandlerFailure(
                sequence = next,
                phase = phase,
                handlerClassName = handlerClassName,
                exceptionType = throwable.javaClass.name,
                timestampMs = System.currentTimeMillis(),
            )
            entries.addLast(value)
            while (entries.size > MAX_RETAINED_FAILURES) {
                entries.removeFirst()
            }
            value
        }
        Log.w(
            TAG,
            "CoAP handler failure phase=${failure.phase.name} handler=${failure.handlerClassName} " +
                "exception=${failure.exceptionType}; returning 5.00",
        )
        return failure
    }

    fun snapshot(): List<ResourceHandlerFailure> = synchronized(lock) { entries.toList() }

    /** Clears retained diagnostics and sequence state. Useful for diagnostic sessions and tests. */
    fun clear() {
        synchronized(lock) {
            entries.clear()
            sequence = 0L
        }
    }
}
