package com.fitbit.goldengate.bindings.coap.data

import java.util.LinkedList

/**
 * JNI-created representation of an inbound CoAP request.
 *
 * The native server binding constructs this class with the exact descriptor:
 *   (Lcom/fitbit/goldengate/bindings/coap/data/Method;
 *    Ljava/util/LinkedList;[B)V
 *
 * It is a transport-boundary value passed to [com.fitbit.goldengate.bindings.coap.handler.ResourceHandlerInvoker].
 * Handlers receive an [IncomingRequest] view instead.
 */
class RawRequestMessage(
    val method: Method,
    val options: LinkedList<Option>,
    val data: ByteArray,
)
