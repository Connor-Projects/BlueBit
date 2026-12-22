package com.fitbit.goldengate.bindings.coap.data

/**
 * Builds a non-blockwise [OutgoingResponse] matching the upstream GoldenGate response semantics:
 * default response code is 2.01 Created, empty body, empty options, and automatic blockwise
 * handling disabled.
 */
class OutgoingResponseBuilder : BaseOutgoingMessageBuilder<OutgoingResponse>() {
    private var responseCode: ResponseCode = ResponseCode.created
    private var autogenerateBlockwiseConfig: Boolean = false

    fun responseCode(code: ResponseCode): OutgoingResponseBuilder {
        responseCode = code
        return this
    }

    fun autogenerateBlockwiseConfig(value: Boolean): OutgoingResponseBuilder {
        autogenerateBlockwiseConfig = value
        return this
    }

    override fun body(bArr: ByteArray): OutgoingResponseBuilder {
        super.body(bArr)
        return this
    }

    override fun option(option: Option): OutgoingResponseBuilder {
        super.option(option)
        return this
    }

    override fun build(): OutgoingResponse = object : OutgoingResponse {
        override val autogenerateBlockwiseConfig: Boolean
            get() = this@OutgoingResponseBuilder.autogenerateBlockwiseConfig
        override fun getResponseCode(): ResponseCode = responseCode
        override fun getBody(): OutgoingBody = body
        override fun getOptions(): java.util.LinkedList<Option> = options
    }
}
