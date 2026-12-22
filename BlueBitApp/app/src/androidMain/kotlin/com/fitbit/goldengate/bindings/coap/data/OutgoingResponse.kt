package com.fitbit.goldengate.bindings.coap.data

/**
 * Concrete response returned from a [com.fitbit.goldengate.bindings.coap.handler.ResourceHandler]
 * to the native server binding.
 *
 * Native JNI reads these exact getters:
 *   getAutogenerateBlockwiseConfig()Z
 *   getResponseCode()Lcom/fitbit/goldengate/bindings/coap/data/ResponseCode;
 *   getBody()Lcom/fitbit/goldengate/bindings/coap/data/OutgoingBody;
 *   getOptions()Ljava/util/LinkedList;
 */
interface OutgoingResponse : OutgoingMessage, BaseResponse {
    /**
     * Requests native automatic blockwise handling. BlueBit production validation rejects
     * `true` until the native `block_source` global-reference lifecycle is fixed.
     */
    val autogenerateBlockwiseConfig: Boolean
}
