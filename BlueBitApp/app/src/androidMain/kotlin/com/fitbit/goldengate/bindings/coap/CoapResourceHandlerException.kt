package com.fitbit.goldengate.bindings.coap

/** Failure from production CoAP resource-handler registration, unregistration, or shutdown. */
class CoapResourceHandlerException(
    message: String,
    val errorCode: Int? = null,
    cause: Throwable? = null,
) : Exception(message, cause)
