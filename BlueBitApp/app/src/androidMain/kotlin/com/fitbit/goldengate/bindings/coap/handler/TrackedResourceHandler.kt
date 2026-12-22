package com.fitbit.goldengate.bindings.coap.handler

import com.fitbit.goldengate.bindings.coap.CoapCallbackContext
import com.fitbit.goldengate.bindings.coap.data.IncomingRequest
import com.fitbit.goldengate.bindings.coap.data.OutgoingResponse
import com.fitbit.goldengate.bindings.coap.data.OutgoingResponseBuilder
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Registration-owned wrapper passed to native `addResourceHandler`.
 *
 * Native holds a JNI global reference to this wrapper, which strongly retains the application
 * handler while registered. The wrapper tracks active callbacks and rejects dispatch after
 * Kotlin unregistration has completed.
 */
internal class TrackedResourceHandler(
    private val delegate: ResourceHandler,
    private val onCallbackStart: () -> Unit,
    private val onCallbackEnd: () -> Unit,
) : ResourceHandler, ResourceHandlerMetadata {
    private val accepting = AtomicBoolean(true)

    override val handlerClassName: String
        get() = delegate.javaClass.name

    val isAccepting: Boolean
        get() = accepting.get()

    fun deactivate() {
        accepting.set(false)
    }

    private inline fun dispatch(block: (ResourceHandler) -> OutgoingResponse): OutgoingResponse {
        if (!accepting.get()) {
            throw IllegalStateException("Resource handler is no longer registered")
        }
        CoapCallbackContext.enter()
        try {
            onCallbackStart()
            return block(delegate)
        } finally {
            onCallbackEnd()
            CoapCallbackContext.exit()
        }
    }

    override fun onGet(request: IncomingRequest, responseBuilder: OutgoingResponseBuilder): OutgoingResponse =
        dispatch { it.onGet(request, responseBuilder) }

    override fun onPost(request: IncomingRequest, responseBuilder: OutgoingResponseBuilder): OutgoingResponse =
        dispatch { it.onPost(request, responseBuilder) }

    override fun onPut(request: IncomingRequest, responseBuilder: OutgoingResponseBuilder): OutgoingResponse =
        dispatch { it.onPut(request, responseBuilder) }

    override fun onDelete(request: IncomingRequest, responseBuilder: OutgoingResponseBuilder): OutgoingResponse =
        dispatch { it.onDelete(request, responseBuilder) }
}
