package com.fitbit.goldengate.bindings.coap

import com.fitbit.goldengate.bindings.coap.handler.ResourceHandler
import com.fitbit.goldengate.bindings.coap.handler.ResourceHandlerInvoker
import com.fitbit.goldengate.bindings.coap.handler.TrackedResourceHandler

/**
 * Ownership record for one registered production CoAP resource handler.
 *
 * Strongly retains the application handler, its tracked wrapper, and a production invoker
 * instance until unregistration succeeds. Native also holds a JNI global reference to the
 * tracked wrapper while the handler is registered. After unregister/close, ownership fields are
 * cleared so retaining this handle does not pin the handler.
 */
class ResourceHandlerRegistration internal constructor(
    private val endpoint: CoapEndpoint,
    val path: String,
    val group: Byte,
    handler: ResourceHandler,
    trackedHandler: TrackedResourceHandler,
    invoker: ResourceHandlerInvoker,
) {
    internal var handler: ResourceHandler? = handler
        private set

    internal var trackedHandler: TrackedResourceHandler? = trackedHandler
        private set

    internal var invoker: ResourceHandlerInvoker? = invoker
        private set

    internal var nativeReference: Long = 0L
        private set

    val isRegistered: Boolean
        get() = nativeReference != 0L && trackedHandler?.isAccepting == true

    /** Unregisters by path. Returns false if this registration was already removed. */
    fun unregister(): Boolean = endpoint.unregisterResourceHandler(path)

    internal fun bindNativeReference(reference: Long) {
        nativeReference = reference
    }

    internal fun releaseOwnership() {
        nativeReference = 0L
        handler = null
        trackedHandler?.deactivate()
        trackedHandler = null
        invoker = null
    }
}
