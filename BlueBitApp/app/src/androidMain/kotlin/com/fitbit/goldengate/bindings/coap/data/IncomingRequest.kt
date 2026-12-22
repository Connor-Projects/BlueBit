package com.fitbit.goldengate.bindings.coap.data

/**
 * Inbound CoAP request delivered to a [com.fitbit.goldengate.bindings.coap.handler.ResourceHandler].
 *
 * Method, options, and body are exposed through the existing binding getters. The request is
 * valid only for the duration of the synchronous handler callback; do not retain it or its
 * body beyond the callback.
 */
interface IncomingRequest : IncomingMessage, BaseRequest
