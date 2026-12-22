package com.fitbit.goldengate.bindings.coap.handler

import com.fitbit.goldengate.bindings.coap.data.IncomingRequest
import com.fitbit.goldengate.bindings.coap.data.OutgoingResponse
import com.fitbit.goldengate.bindings.coap.data.OutgoingResponseBuilder

/**
 * Production resource handler contract for native-dispatched inbound CoAP requests.
 *
 * Native JNI does not reflect these methods; it passes an opaque handler to
 * [ResourceHandlerInvoker]'s exact `(ResourceHandler)V` constructor and invokes the invoker's
 * `invoke(RawRequestMessage)OutgoingResponse` method synchronously on the GG RunLoop thread.
 *
 * The synchronous return type is intentional. BlueBit uses RxJava3 while upstream bindings use
 * RxJava2, but no RxJava type appears in the native JNI descriptors. Handlers must return
 * promptly and must never block, perform I/O, or start asynchronous response work.
 */
interface ResourceHandler {
    fun onGet(request: IncomingRequest, responseBuilder: OutgoingResponseBuilder): OutgoingResponse
    fun onPost(request: IncomingRequest, responseBuilder: OutgoingResponseBuilder): OutgoingResponse
    fun onPut(request: IncomingRequest, responseBuilder: OutgoingResponseBuilder): OutgoingResponse
    fun onDelete(request: IncomingRequest, responseBuilder: OutgoingResponseBuilder): OutgoingResponse
}

/** Internal metadata used to report the user handler class in sanitized diagnostics. */
internal interface ResourceHandlerMetadata {
    val handlerClassName: String
}
