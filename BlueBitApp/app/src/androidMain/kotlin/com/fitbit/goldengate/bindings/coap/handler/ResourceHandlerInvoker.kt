package com.fitbit.goldengate.bindings.coap.handler

import com.fitbit.goldengate.bindings.coap.data.BytesArrayOutgoingBody
import com.fitbit.goldengate.bindings.coap.data.EmptyOptionValue
import com.fitbit.goldengate.bindings.coap.data.EmptyOutgoingBody
import com.fitbit.goldengate.bindings.coap.data.IncomingBody
import com.fitbit.goldengate.bindings.coap.data.IncomingRequest
import com.fitbit.goldengate.bindings.coap.data.IntOptionValue
import com.fitbit.goldengate.bindings.coap.data.Method
import com.fitbit.goldengate.bindings.coap.data.NoOpProgressObserver
import com.fitbit.goldengate.bindings.coap.data.OpaqueOptionValue
import com.fitbit.goldengate.bindings.coap.data.Option
import com.fitbit.goldengate.bindings.coap.data.OptionNumber
import com.fitbit.goldengate.bindings.coap.data.OptionValue
import com.fitbit.goldengate.bindings.coap.data.OutgoingBody
import com.fitbit.goldengate.bindings.coap.data.OutgoingResponse
import com.fitbit.goldengate.bindings.coap.data.OutgoingResponseBuilder
import com.fitbit.goldengate.bindings.coap.data.ProgressObserver
import com.fitbit.goldengate.bindings.coap.data.RawRequestMessage
import com.fitbit.goldengate.bindings.coap.data.ResponseCode
import com.fitbit.goldengate.bindings.coap.data.StringOptionValue
import java.util.LinkedList

/**
 * Exact JNI-required production invoker:
 *
 *   com.fitbit.goldengate.bindings.coap.handler.ResourceHandlerInvoker
 *   <init>(Lcom/fitbit/goldengate/bindings/coap/handler/ResourceHandler;)V
 *   invoke(Lcom/fitbit/goldengate/bindings/coap/data/RawRequestMessage;)
 *       Lcom/fitbit/goldengate/bindings/coap/data/OutgoingResponse;
 *
 * The native server callback instantiates this class on the GG RunLoop thread and expects a
 * non-null response. This boundary catches handler and validation failures and returns a fresh
 * deterministic 5.00 response; it never throws or returns null into JNI.
 */
class ResourceHandlerInvoker(
    private val resourceHandler: ResourceHandler,
) {
    fun invoke(rawRequestMessage: RawRequestMessage): OutgoingResponse {
        var phase = ResourceHandlerFailurePhase.HANDLER_EXCEPTION
        return try {
            val request = RawIncomingRequest(rawRequestMessage)
            val responseBuilder = OutgoingResponseBuilder()
            val response: OutgoingResponse? = when (rawRequestMessage.method) {
                Method.GET -> resourceHandler.onGet(request, responseBuilder)
                Method.POST -> resourceHandler.onPost(request, responseBuilder)
                Method.PUT -> resourceHandler.onPut(request, responseBuilder)
                Method.DELETE -> resourceHandler.onDelete(request, responseBuilder)
            }
            phase = ResourceHandlerFailurePhase.RESPONSE_VALIDATION
            validateResponse(response)
        } catch (t: Throwable) {
            // Ordinary handler exceptions and response-validation errors are contained here.
            // Process-level failures (OOM, VM/internal errors) are not made recoverable by this catch.
            ResourceHandlerDiagnostics.record(handlerClassName(), phase, t)
            errorResponse()
        }
    }

    private fun handlerClassName(): String =
        (resourceHandler as? ResourceHandlerMetadata)?.handlerClassName
            ?: resourceHandler.javaClass.name

    private fun validateResponse(response: OutgoingResponse?): OutgoingResponse {
        if (response == null) {
            throw IllegalStateException("handler returned null response")
        }
        if (response.autogenerateBlockwiseConfig) {
            // Native GET blockwise responses allocate a block_source global ref that native
            // teardown never deletes; reject the feature until that lifecycle defect is fixed.
            throw IllegalStateException("blockwise autogeneration is not supported")
        }
        val responseCode: ResponseCode = response.getResponseCode()
            ?: throw IllegalStateException("handler returned null response code")
        val responseClass = responseCode.responseClass.toInt()
        val detail = responseCode.detail.toInt()
        if (responseClass !in 0..7 || detail !in 0..31) {
            throw IllegalStateException("invalid response code")
        }
        val body: OutgoingBody? = response.getBody()
        if (body !is EmptyOutgoingBody && body !is BytesArrayOutgoingBody) {
            throw IllegalStateException("unsupported outgoing body type")
        }
        if (body is BytesArrayOutgoingBody) {
            val bodyBytes: ByteArray? = body.data
            if (bodyBytes == null) {
                throw IllegalStateException("handler returned null body data")
            }
        }
        val options: LinkedList<Option> = response.getOptions()
            ?: throw IllegalStateException("handler returned null response options")
        for (option in options) {
            val optionNumber: OptionNumber? = option.number
            if (optionNumber == null) {
                throw IllegalStateException("handler returned null option number")
            }
            val optionValue: OptionValue? = option.value
            if (optionValue == null) {
                throw IllegalStateException("handler returned null option value")
            }
            when (optionValue) {
                is IntOptionValue -> Unit
                is StringOptionValue -> {
                    val value: String? = optionValue.value
                    if (value == null) throw IllegalStateException("handler returned null string option")
                }
                is OpaqueOptionValue -> {
                    val value: ByteArray? = optionValue.value
                    if (value == null) throw IllegalStateException("handler returned null opaque option")
                }
                is EmptyOptionValue -> Unit
                else -> throw IllegalStateException("unsupported response option value type")
            }
        }
        return response
    }

    private fun errorResponse(): OutgoingResponse =
        OutgoingResponseBuilder()
            .responseCode(ResponseCode.internalServerError)
            .build()

    private class RawIncomingRequest(
        private val raw: RawRequestMessage,
    ) : IncomingRequest {
        override fun getMethod(): Method = raw.method
        override fun getOptions(): LinkedList<Option> = raw.options
        override fun getBody(): IncomingBody = object : IncomingBody {
            override fun asData(): ByteArray = raw.data
        }
        override fun getProgressObserver(): ProgressObserver = NoOpProgressObserver
    }
}
