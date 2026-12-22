package bluebit.coaptest

import android.os.Looper
import com.fitbit.goldengate.bindings.coap.data.EmptyOutgoingBody
import com.fitbit.goldengate.bindings.coap.data.IncomingRequest
import com.fitbit.goldengate.bindings.coap.data.InputStreamOutgoingBody
import com.fitbit.goldengate.bindings.coap.data.Option
import com.fitbit.goldengate.bindings.coap.data.OptionNumber
import com.fitbit.goldengate.bindings.coap.data.OptionValue
import com.fitbit.goldengate.bindings.coap.data.OutgoingBody
import com.fitbit.goldengate.bindings.coap.data.OutgoingResponse
import com.fitbit.goldengate.bindings.coap.data.OutgoingResponseBuilder
import com.fitbit.goldengate.bindings.coap.data.ResponseCode
import com.fitbit.goldengate.bindings.coap.data.StringOptionValue
import com.fitbit.goldengate.bindings.coap.handler.ResourceHandler
import java.io.ByteArrayInputStream
import java.util.Collections
import java.util.LinkedList
import java.util.concurrent.CountDownLatch

enum class TestFailureMode {
    NONE,
    RUNTIME,
    ILLEGAL_STATE,
    INVALID_RESPONSE,
    INVALID_BODY,
    INVALID_CODE,
    INVALID_OPTION,
    BLOCKWISE,
    EMPTY_BODY,
}

data class RecordedRequest(
    val method: com.fitbit.goldengate.bindings.coap.data.Method,
    val path: String,
    val payloadLength: Int,
    val payload: ByteArray,
    val optionCount: Int,
    val threadId: Long,
    val threadName: String,
    val onMainThread: Boolean,
)

/**
 * Production-contract test handler. It is invoked through the native-dispatched production
 * ResourceHandlerInvoker, records method/URI/payload/thread, returns deterministic responses,
 * and performs no device operation or payload interpretation.
 */
class IntegrationResourceHandler : ResourceHandler {

    val records: MutableList<RecordedRequest> = Collections.synchronizedList(mutableListOf())

    @Volatile
    var throwOnHandle: Boolean = false

    @Volatile
    var failureMode: TestFailureMode = TestFailureMode.NONE

    @Volatile
    var handlerDelayMs: Long = 0L

    @Volatile
    var enteredLatch: CountDownLatch? = null

    /** Optional test hook executed inside the native callback; exceptions are contained by production invoker. */
    @Volatile
    var callbackAction: (() -> Unit)? = null

    private fun handle(
        request: IncomingRequest,
        responseBuilder: OutgoingResponseBuilder,
    ): OutgoingResponse {
        val thread = Thread.currentThread()
        val options = request.getOptions()
        val path = options
            .filter { it.number == OptionNumber.URI_PATH }
            .mapNotNull { (it.value as? StringOptionValue)?.value }
            .joinToString("/")
        val payload = request.getBody().asData()
        val record = RecordedRequest(
            method = request.getMethod(),
            path = path,
            payloadLength = payload.size,
            payload = payload.copyOf(),
            optionCount = options.size,
            threadId = thread.id,
            threadName = thread.name,
            onMainThread = thread === Looper.getMainLooper().thread,
        )
        records.add(record)

        enteredLatch?.countDown()
        val delay = handlerDelayMs
        if (delay > 0L) {
            Thread.sleep(delay)
        }
        callbackAction?.invoke()

        val mode = if (throwOnHandle) TestFailureMode.ILLEGAL_STATE else failureMode
        when (mode) {
            TestFailureMode.NONE -> Unit
            TestFailureMode.RUNTIME -> throw RuntimeException(
                "synthetic runtime failure; sensitivePayloadMarker=$SENSITIVE_EXCEPTION_MARKER"
            )
            TestFailureMode.ILLEGAL_STATE -> throw IllegalStateException("synthetic handler exception (test-only)")
            TestFailureMode.INVALID_RESPONSE -> return InvalidResponse
            TestFailureMode.INVALID_BODY -> return InvalidBodyResponse
            TestFailureMode.INVALID_CODE -> return InvalidCodeResponse
            TestFailureMode.INVALID_OPTION -> return InvalidOptionResponse
            TestFailureMode.BLOCKWISE -> return BlockwiseResponse
            TestFailureMode.EMPTY_BODY -> return responseBuilder
                .responseCode(ResponseCode.changed)
                .build()
        }

        return when (record.method) {
            com.fitbit.goldengate.bindings.coap.data.Method.POST -> responseBuilder
                .responseCode(ResponseCode.changed)
                .body(RESPONSE_BODY)
                .build()
            com.fitbit.goldengate.bindings.coap.data.Method.GET,
            com.fitbit.goldengate.bindings.coap.data.Method.PUT,
            com.fitbit.goldengate.bindings.coap.data.Method.DELETE,
            -> responseBuilder
                .responseCode(ResponseCode.methodNotAllowed)
                .build()
        }
    }

    override fun onGet(request: IncomingRequest, responseBuilder: OutgoingResponseBuilder): OutgoingResponse =
        handle(request, responseBuilder)

    override fun onPost(request: IncomingRequest, responseBuilder: OutgoingResponseBuilder): OutgoingResponse =
        handle(request, responseBuilder)

    override fun onPut(request: IncomingRequest, responseBuilder: OutgoingResponseBuilder): OutgoingResponse =
        handle(request, responseBuilder)

    override fun onDelete(request: IncomingRequest, responseBuilder: OutgoingResponseBuilder): OutgoingResponse =
        handle(request, responseBuilder)

    private object InvalidResponse : OutgoingResponse {
        override val autogenerateBlockwiseConfig: Boolean
            get() = throw IllegalStateException("invalid response construction")
        override fun getResponseCode(): ResponseCode = throw IllegalStateException("invalid response construction")
        override fun getBody(): OutgoingBody = throw IllegalStateException("invalid response construction")
        override fun getOptions(): LinkedList<Option> = throw IllegalStateException("invalid response construction")
    }

    private object InvalidBodyResponse : OutgoingResponse {
        override val autogenerateBlockwiseConfig: Boolean = false
        override fun getResponseCode(): ResponseCode = ResponseCode.changed
        override fun getBody(): OutgoingBody = InputStreamOutgoingBody(ByteArrayInputStream(RESPONSE_BODY))
        override fun getOptions(): LinkedList<Option> = LinkedList()
    }

    private object InvalidCodeResponse : OutgoingResponse {
        override val autogenerateBlockwiseConfig: Boolean = false
        override fun getResponseCode(): ResponseCode = ResponseCode(9, 0)
        override fun getBody(): OutgoingBody = EmptyOutgoingBody()
        override fun getOptions(): LinkedList<Option> = LinkedList()
    }

    private object InvalidOptionResponse : OutgoingResponse {
        override val autogenerateBlockwiseConfig: Boolean = false
        override fun getResponseCode(): ResponseCode = ResponseCode.changed
        override fun getBody(): OutgoingBody = EmptyOutgoingBody()
        override fun getOptions(): LinkedList<Option> = LinkedList<Option>().also { list ->
            list.add(
                object : Option(OptionNumber.URI_PATH, object : OptionValue() {}) {},
            )
        }
    }

    private object BlockwiseResponse : OutgoingResponse {
        override val autogenerateBlockwiseConfig: Boolean = true
        override fun getResponseCode(): ResponseCode = ResponseCode.changed
        override fun getBody(): OutgoingBody = EmptyOutgoingBody()
        override fun getOptions(): LinkedList<Option> = LinkedList()
    }

    companion object {
        const val SENSITIVE_EXCEPTION_MARKER = "SENSITIVE_TEST_PAYLOAD_9F3A2B"
        val RESPONSE_BODY: ByteArray = byteArrayOf(0x2A)
    }
}
