package bluebit.coaptest

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import com.fitbit.goldengate.bindings.DataSinkDataSource
import com.fitbit.goldengate.bindings.GoldenGate
import com.fitbit.goldengate.bindings.coap.CoapEndpoint
import com.fitbit.goldengate.bindings.coap.CoapGroupRequestFilterMode
import com.fitbit.goldengate.bindings.coap.CoapResourceHandlerException
import com.fitbit.goldengate.bindings.coap.ResourceHandlerRegistration
import com.fitbit.goldengate.bindings.coap.data.IncomingResponse
import com.fitbit.goldengate.bindings.coap.data.Method
import com.fitbit.goldengate.bindings.coap.data.OutgoingRequest
import com.fitbit.goldengate.bindings.coap.data.OutgoingRequestBuilder
import com.fitbit.goldengate.bindings.coap.handler.ResourceHandler
import com.fitbit.goldengate.bindings.coap.handler.ResourceHandlerDiagnostics
import com.fitbit.goldengate.bindings.coap.handler.ResourceHandlerFailurePhase
import com.fitbit.goldengate.bindings.io.RxSource
import com.fitbit.goldengate.bindings.io.TxSink
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.lang.ref.WeakReference
import java.lang.reflect.Method as ReflectMethod
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Test-only Android instrumentation runner for Phase 13/14/15 emulator CoAP integration testing.
 *
 * It does not connect to a physical device and does not touch BLE/GATT/pairing/DTLS.
 * Native request dispatch is exercised through two real CoapEndpoint instances linked via
 * their native DataSource/DataSink pointers:
 *
 *   client CoapEndpoint
 *       -> server CoapEndpoint (native GG_CoapEndpoint_PutData / OnRequest)
 *       -> production JNI ResourceHandlerInvoker.invoke(RawRequestMessage)
 *       -> production ResourceHandler / test IntegrationResourceHandler
 *       -> production OutgoingResponse -> native response -> client IncomingResponse
 *
 * Production handler registration, invoker, request/response bindings, diagnostics, and
 * lifecycle code are exercised; no test-only JNI shim is present.
 */
class CoapIntegrationRunner : Instrumentation() {

    private val results = StringBuilder()
    private var passed = 0
    private var failed = 0
    private var testArguments: Bundle? = null

    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        testArguments = arguments
        start()
    }

    override fun onStart() {
        val output = Bundle()
        var overallOk = false
        try {
            val mode = testArguments?.getString("mode") ?: "full"
            results.append("mode=$mode\n")
            results.append("nativeLibrary=${System.getProperty("java.vm.version")}\n")
            System.loadLibrary("xp")
            results.append("loadLibrary(xp)=OK\n")
            GoldenGate.init()
            results.append("GoldenGate.init=OK version=${GoldenGate.getVersion()}\n")

            when (mode) {
                "close-unsafe" -> runCloseUnsafeTest()
                "exception-raw" -> {
                    // Phase 15 replaced the test-only invoker with the production invoker, which
                    // always contains exceptions. The intentionally-crashing raw invoker shim no
                    // longer exists; keep this mode explicit rather than silently running another suite.
                    results.append("exception-raw retired: production ResourceHandlerInvoker always returns non-null\n")
                }
                else -> runSafeSuite()
            }
            results.append("summary passed=$passed failed=$failed\n")
            overallOk = failed == 0
        } catch (t: Throwable) {
            results.append("FATAL=${t.javaClass.name}: ${t.message}\n")
            results.append(Log.getStackTraceString(t))
            Log.e(TAG, "Runner fatal", t)
        } finally {
            Log.i(TAG, results.toString())
            output.putString("phase12", results.toString())
            finish(if (overallOk) Activity.RESULT_OK else Activity.RESULT_CANCELED, output)
        }
    }

    private fun runSafeSuite() {
        results.append("productionInvoker=true\n")
        // Original Phase 13/14 28-case safe suite.
        runCase("synthetic_post_events_rset") { testPostEventsRset() }
        runCase("empty_payload_post_events") { testEmptyPayload() }
        runCase("arbitrary_payload_post_events") { testArbitraryPayload() }
        runCase("unknown_uri") { testUnknownUri() }
        runCase("get_events_method_not_allowed") { testGetMethodNotAllowed() }
        runCase("immediate_unregistration") { testImmediateUnregistration() }
        runCase("duplicate_requests") { testDuplicateRequests() }
        runCase("repeated_registration") { testRepeatedRegistration() }
        runCase("handler_exception_safe") { testHandlerExceptionSafe() }
        runCase("empty_uri_request") { testEmptyUri() }
        runCase("raw_wire_captured_frame") { testRawWireCapturedFrame() }
        runCase("malformed_datagrams_drop") { testMalformedDatagramsDrop() }
        runCase("shutdown_no_callback_after_close") { testShutdownNoCallback() }
        runCase("handler_runtime_exception_safe") { testHandlerRuntimeExceptionSafe() }
        runCase("handler_illegal_state_exception_safe") { testHandlerIllegalStateExceptionSafe() }
        runCase("handler_invalid_response_safe") { testHandlerInvalidResponseSafe() }
        runCase("handler_unsupported_body_safe") { testHandlerUnsupportedBodySafe() }
        runCase("handler_empty_payload_exception_safe") { testHandlerEmptyPayloadExceptionSafe() }
        runCase("handler_repeated_failures_recovery") { testHandlerRepeatedFailuresRecovery() }
        runCase("lifecycle_unregister_detach_close") { testLifecycleUnregisterDetachClose() }
        runCase("lifecycle_close_while_callback_pending") { testCloseWhileCallbackPending() }
        runCase("lifecycle_callback_after_unregister") { testCallbackAfterUnregister() }
        runCase("lifecycle_duplicate_unregister") { testDuplicateUnregister() }
        runCase("lifecycle_duplicate_detach") { testDuplicateDetach() }
        runCase("lifecycle_duplicate_close") { testDuplicateClose() }
        runCase("lifecycle_production_close_detaches") { testProductionCloseDetaches() }
        runCase("lifecycle_gc_registered_handler") { testGcRegisteredHandler() }
        runCase("lifecycle_repeated_create_destroy_cycles") { testRepeatedCreateDestroyCycles() }

        // Phase 15 production registration, validation, filter, and shutdown tests.
        runCase("phase15_invalid_uri_path_rejected") { testInvalidUriPathRejected() }
        runCase("phase15_duplicate_path_rejected") { testDuplicatePathRejected() }
        runCase("phase15_registration_after_shutdown_rejected") { testRegistrationAfterShutdownRejected() }
        runCase("phase15_unregister_unknown_path") { testUnregisterUnknownPath() }
        runCase("phase15_native_registration_failure_rollback") { testNativeRegistrationFailureRollback() }
        runCase("phase15_native_unregistration_failure_retains_tracking") { testNativeUnregistrationFailureRetainsTracking() }
        runCase("phase15_close_unregister_failure_blocks_destroy") { testCloseUnregisterFailureBlocksDestroy() }
        runCase("phase15_close_unregisters_handlers") { testCloseUnregistersHandlers() }
        runCase("phase15_handler_invalid_code_safe") { testHandlerInvalidCodeSafe() }
        runCase("phase15_handler_invalid_option_safe") { testHandlerInvalidOptionSafe() }
        runCase("phase15_handler_blockwise_rejected_safe") { testHandlerBlockwiseRejectedSafe() }
        runCase("phase15_handler_empty_response_body_safe") { testHandlerEmptyResponseBodySafe() }
        runCase("phase15_filter_semantics") { testFilterSemantics() }
        runCase("phase15_shutdown_while_callback_pending") { testShutdownWhileCallbackPending() }
        runCase("phase15_lifecycle_from_callback_rejected") { testLifecycleFromCallbackRejected() }
    }

    private fun runCase(name: String, block: () -> Unit) {
        val start = SystemClock.elapsedRealtime()
        try {
            block()
            passed++
            results.append("PASS $name (${SystemClock.elapsedRealtime() - start}ms)\n")
        } catch (t: Throwable) {
            failed++
            results.append("FAIL $name: ${t.javaClass.name}: ${t.message}\n")
            results.append(Log.getStackTraceString(t))
            Log.e(TAG, "CASE FAILED $name", t)
        }
    }

    private fun testPostEventsRset() {
        withLinkedEndpoints { client, server ->
            val handler = IntegrationResourceHandler()
            val registered = server.registerResourceHandler("events", handler)
            check(registered.isRegistered, "registration is not active")
            check(registered.nativeReference != 0L, "handlerNativeReference is zero")
            results.append("  registration=OK path=${registered.path} group=${registered.group} ref=${registered.nativeReference}\n")

            val payload = RSET_PAYLOAD
            val response = send(client, request("events", Method.POST, payload))
            checkResponseCode(response, 2, 4, "POST /events response")
            check(response.getBody().asData().contentEquals(IntegrationResourceHandler.RESPONSE_BODY), "response body mismatch")

            val record = handler.records.singleOrNull() ?: error("expected exactly one handler record, got ${handler.records.size}")
            check(record.method == Method.POST, "method mismatch: ${record.method}")
            check(record.path == "events", "path mismatch: ${record.path}")
            check(record.payloadLength == payload.size, "payloadLength mismatch: ${record.payloadLength}")
            check(record.payload.contentEquals(payload), "payload bytes changed: ${record.payload.joinToString("") { "%02X".format(it) }}")
            check(!record.onMainThread, "handler callback must not run on Android main thread")
            check(record.threadName != Thread.currentThread().name, "handler callback must not run on instrumentation test thread")
            assertRunLoopThread(record)
            results.append("  callbackThread=${record.threadName} onMain=${record.onMainThread} options=${record.optionCount}\n")

            check(registered.unregister(), "unregistration failed")
            check(!registered.isRegistered, "registration still active after unregister")
            results.append("  unregistration=OK\n")

            val second = send(client, request("events", Method.POST, payload))
            checkResponseCode(second, 4, 4, "after unregister POST /events should be 4.04")
            check(handler.records.size == 1, "handler invoked after unregistration: ${handler.records.size}")
        }
    }

    private fun testEmptyPayload() {
        withLinkedEndpoints { client, server ->
            val handler = IntegrationResourceHandler()
            server.registerResourceHandler("events", handler)
            val response = send(client, request("events", Method.POST, ByteArray(0)))
            checkResponseCode(response, 2, 4, "empty payload POST response")
            val record = handler.records.singleOrNull() ?: error("expected one record")
            check(record.payloadLength == 0 && record.payload.isEmpty(), "empty payload was not preserved")
            check(server.unregisterResourceHandler("events"), "unregistration failed")
        }
    }

    private fun testArbitraryPayload() {
        withLinkedEndpoints { client, server ->
            val handler = IntegrationResourceHandler()
            server.registerResourceHandler("events", handler)
            val payload = byteArrayOf(0x00, 0x01, 0x7F, 0x80.toByte(), 0xFF.toByte())
            val response = send(client, request("events", Method.POST, payload))
            checkResponseCode(response, 2, 4, "arbitrary payload POST response")
            val record = handler.records.singleOrNull() ?: error("expected one record")
            check(record.payloadLength == payload.size, "arbitrary payload length mismatch: ${record.payloadLength}")
            check(record.payload.contentEquals(payload), "arbitrary payload bytes changed: ${hex(record.payload)}")
            check(server.unregisterResourceHandler("events"), "unregistration failed")
        }
    }

    private fun testUnknownUri() {
        withLinkedEndpoints { client, server ->
            val handler = IntegrationResourceHandler()
            server.registerResourceHandler("events", handler)
            val response = send(client, request("unknown/path", Method.POST, RSET_PAYLOAD))
            checkResponseCode(response, 4, 4, "unknown URI response")
            check(handler.records.isEmpty(), "handler invoked for unknown URI")
            check(server.unregisterResourceHandler("events"), "unregistration failed")
        }
    }

    private fun testGetMethodNotAllowed() {
        withLinkedEndpoints { client, server ->
            val handler = IntegrationResourceHandler()
            server.registerResourceHandler("events", handler)
            val response = send(client, request("events", Method.GET, ByteArray(0)))
            checkResponseCode(response, 4, 5, "GET /events should return handler's 4.05")
            val record = handler.records.singleOrNull() ?: error("expected one handler record for GET")
            check(record.method == Method.GET, "GET method not preserved: ${record.method}")
            check(server.unregisterResourceHandler("events"), "unregistration failed")
        }
    }

    private fun testImmediateUnregistration() {
        withLinkedEndpoints { client, server ->
            val handler = IntegrationResourceHandler()
            server.registerResourceHandler("events", handler)
            check(server.unregisterResourceHandler("events"), "immediate unregistration failed")
            val response = send(client, request("events", Method.POST, RSET_PAYLOAD))
            checkResponseCode(response, 4, 4, "request after immediate unregistration")
            check(handler.records.isEmpty(), "handler invoked after immediate unregistration")
        }
    }

    private fun testDuplicateRequests() {
        withLinkedEndpoints { client, server ->
            val handler = IntegrationResourceHandler()
            server.registerResourceHandler("events", handler)
            val first = send(client, request("events", Method.POST, RSET_PAYLOAD))
            val second = send(client, request("events", Method.POST, RSET_PAYLOAD))
            checkResponseCode(first, 2, 4, "first duplicate request")
            checkResponseCode(second, 2, 4, "second duplicate request")
            check(handler.records.size == 2, "expected two handler records, got ${handler.records.size}")
            check(handler.records[0].payload.contentEquals(RSET_PAYLOAD) && handler.records[1].payload.contentEquals(RSET_PAYLOAD), "duplicate payload mismatch")
            check(server.unregisterResourceHandler("events"), "unregistration failed")
        }
    }

    private fun testRepeatedRegistration() {
        withLinkedEndpoints { client, server ->
            val handler1 = IntegrationResourceHandler()
            val handler2 = IntegrationResourceHandler()
            server.registerResourceHandler("events", handler1)
            val duplicate = runCatching {
                server.registerResourceHandler("events", handler2)
            }.exceptionOrNull()
            check(duplicate is CoapResourceHandlerException, "duplicate registration must be rejected with CoapResourceHandlerException: $duplicate")
            check(server.registeredResourceHandlerPaths() == setOf("events"), "duplicate changed tracked paths: ${server.registeredResourceHandlerPaths()}")
            val response = send(client, request("events", Method.POST, RSET_PAYLOAD))
            checkResponseCode(response, 2, 4, "duplicate registration dispatch response")
            check(handler1.records.size == 1 && handler2.records.isEmpty(), "first-registered handler was not the first match")
            results.append("  duplicateRegistrationRejected=true\n")
            check(server.unregisterResourceHandler("events"), "unregister first handler failed")
        }
    }

    private fun testHandlerExceptionSafe() {
        ResourceHandlerDiagnostics.clear()
        withLinkedEndpoints { client, server ->
            val handler = IntegrationResourceHandler().apply { throwOnHandle = true }
            server.registerResourceHandler("events", handler)
            val response = send(client, request("events", Method.POST, RSET_PAYLOAD))
            checkResponseCode(response, 5, 0, "handler exception safe-wrapper response")
            check(ResourceHandlerDiagnostics.snapshot().size == 1, "production invoker did not record failure")
            check(server.unregisterResourceHandler("events"), "unregistration failed")
        }
    }

    private fun testHandlerRuntimeExceptionSafe() {
        ResourceHandlerDiagnostics.clear()
        withLinkedEndpoints { client, server ->
            val handler = IntegrationResourceHandler().apply { failureMode = TestFailureMode.RUNTIME }
            server.registerResourceHandler("events", handler)
            val response = send(client, request("events", Method.POST, RSET_PAYLOAD))
            checkResponseCode(response, 5, 0, "runtime exception safe response")
            checkSanitizedFailure(
                ResourceHandlerFailurePhase.HANDLER_EXCEPTION,
                RuntimeException::class.java.name,
            )
            handler.failureMode = TestFailureMode.NONE
            val recovery = send(client, request("events", Method.POST, RSET_PAYLOAD))
            checkResponseCode(recovery, 2, 4, "valid request after RuntimeException")
            check(handler.records.size == 2, "expected failed + valid records, got ${handler.records.size}")
            check(server.unregisterResourceHandler("events"), "unregistration failed")
        }
    }

    private fun testHandlerIllegalStateExceptionSafe() {
        ResourceHandlerDiagnostics.clear()
        withLinkedEndpoints { client, server ->
            val handler = IntegrationResourceHandler().apply { failureMode = TestFailureMode.ILLEGAL_STATE }
            server.registerResourceHandler("events", handler)
            val response = send(client, request("events", Method.POST, RSET_PAYLOAD))
            checkResponseCode(response, 5, 0, "IllegalStateException safe response")
            checkSanitizedFailure(
                ResourceHandlerFailurePhase.HANDLER_EXCEPTION,
                IllegalStateException::class.java.name,
            )
            handler.failureMode = TestFailureMode.NONE
            val recovery = send(client, request("events", Method.POST, RSET_PAYLOAD))
            checkResponseCode(recovery, 2, 4, "valid request after IllegalStateException")
            check(handler.records.size == 2, "expected failed + valid records, got ${handler.records.size}")
            check(server.unregisterResourceHandler("events"), "unregistration failed")
        }
    }

    private fun testHandlerInvalidResponseSafe() {
        ResourceHandlerDiagnostics.clear()
        withLinkedEndpoints { client, server ->
            val handler = IntegrationResourceHandler().apply { failureMode = TestFailureMode.INVALID_RESPONSE }
            server.registerResourceHandler("events", handler)
            val response = send(client, request("events", Method.POST, RSET_PAYLOAD))
            checkResponseCode(response, 5, 0, "invalid response safe error response")
            checkSanitizedFailure(
                ResourceHandlerFailurePhase.RESPONSE_VALIDATION,
                IllegalStateException::class.java.name,
            )
            handler.failureMode = TestFailureMode.NONE
            val recovery = send(client, request("events", Method.POST, RSET_PAYLOAD))
            checkResponseCode(recovery, 2, 4, "valid request after invalid response construction")
            check(handler.records.size == 2, "expected invalid + valid records, got ${handler.records.size}")
            check(server.unregisterResourceHandler("events"), "unregistration failed")
        }
    }

    private fun testHandlerUnsupportedBodySafe() {
        ResourceHandlerDiagnostics.clear()
        withLinkedEndpoints { client, server ->
            val handler = IntegrationResourceHandler().apply { failureMode = TestFailureMode.INVALID_BODY }
            server.registerResourceHandler("events", handler)
            val response = send(client, request("events", Method.POST, RSET_PAYLOAD))
            checkResponseCode(response, 5, 0, "unsupported body safe error response")
            checkSanitizedFailure(
                ResourceHandlerFailurePhase.RESPONSE_VALIDATION,
                IllegalStateException::class.java.name,
            )
            handler.failureMode = TestFailureMode.NONE
            val recovery = send(client, request("events", Method.POST, RSET_PAYLOAD))
            checkResponseCode(recovery, 2, 4, "valid request after unsupported body")
            check(handler.records.size == 2, "expected invalid-body + valid records, got ${handler.records.size}")
            check(server.unregisterResourceHandler("events"), "unregistration failed")
        }
    }

    private fun testHandlerEmptyPayloadExceptionSafe() {
        ResourceHandlerDiagnostics.clear()
        withLinkedEndpoints { client, server ->
            val handler = IntegrationResourceHandler().apply { failureMode = TestFailureMode.RUNTIME }
            server.registerResourceHandler("events", handler)
            val response = send(client, request("events", Method.POST, ByteArray(0)))
            checkResponseCode(response, 5, 0, "empty-payload exception safe response")
            val failedRecord = handler.records.singleOrNull() ?: error("expected one failed request record")
            check(failedRecord.payloadLength == 0 && failedRecord.payload.isEmpty(), "empty payload was not preserved before handler failure")
            checkSanitizedFailure(
                ResourceHandlerFailurePhase.HANDLER_EXCEPTION,
                RuntimeException::class.java.name,
            )
            handler.failureMode = TestFailureMode.NONE
            val recovery = send(client, request("events", Method.POST, RSET_PAYLOAD))
            checkResponseCode(recovery, 2, 4, "valid request after empty-payload exception")
            check(handler.records.size == 2, "expected failed + valid records, got ${handler.records.size}")
            check(handler.records[1].payload.contentEquals(RSET_PAYLOAD), "recovery payload changed")
            check(server.unregisterResourceHandler("events"), "unregistration failed")
        }
    }

    private fun testHandlerRepeatedFailuresRecovery() {
        ResourceHandlerDiagnostics.clear()
        withLinkedEndpoints { client, server ->
            val handler = IntegrationResourceHandler().apply { failureMode = TestFailureMode.RUNTIME }
            server.registerResourceHandler("events", handler)
            val payloads = listOf(
                RSET_PAYLOAD,
                ByteArray(0),
                byteArrayOf(0x01, 0x02, 0x03),
                RSET_PAYLOAD,
                RSET_PAYLOAD,
            )
            for (payload in payloads) {
                val response = send(client, request("events", Method.POST, payload))
                checkResponseCode(response, 5, 0, "repeated failure safe response")
            }
            check(handler.records.size == payloads.size, "expected ${payloads.size} failed records, got ${handler.records.size}")
            checkSanitizedFailure(
                ResourceHandlerFailurePhase.HANDLER_EXCEPTION,
                RuntimeException::class.java.name,
                expectedCount = payloads.size,
            )
            handler.failureMode = TestFailureMode.NONE
            val recovery = send(client, request("events", Method.POST, RSET_PAYLOAD))
            checkResponseCode(recovery, 2, 4, "valid request after repeated failures")
            check(handler.records.size == payloads.size + 1, "expected recovery record")
            check(handler.records.last().payload.contentEquals(RSET_PAYLOAD), "recovery payload changed")
            check(server.unregisterResourceHandler("events"), "unregistration failed")
        }
    }

    private fun checkSanitizedFailure(
        expectedPhase: ResourceHandlerFailurePhase,
        expectedExceptionType: String,
        expectedCount: Int = 1,
    ) {
        val diagnostics = ResourceHandlerDiagnostics.snapshot()
        check(diagnostics.size == expectedCount, "expected $expectedCount sanitized diagnostics, got ${diagnostics.size}")
        check(diagnostics.all { it.phase == expectedPhase }, "diagnostic phase mismatch: ${diagnostics.map { it.phase }}")
        check(diagnostics.all { it.exceptionType == expectedExceptionType }, "diagnostic exception mismatch: ${diagnostics.map { it.exceptionType }}")
        check(
            diagnostics.all { it.handlerClassName == IntegrationResourceHandler::class.java.name },
            "diagnostic handler class mismatch: ${diagnostics.map { it.handlerClassName }}",
        )
        check(
            diagnostics.none { it.toString().contains(IntegrationResourceHandler.SENSITIVE_EXCEPTION_MARKER) },
            "sanitized diagnostic leaked sensitive test marker",
        )
        results.append("  sanitizedFailures=$expectedCount phase=$expectedPhase exception=$expectedExceptionType\n")
    }

    private fun testEmptyUri() {
        withLinkedEndpoints { client, server ->
            val handler = IntegrationResourceHandler()
            server.registerResourceHandler("events", handler)
            val response = send(client, request("", Method.POST, RSET_PAYLOAD))
            checkResponseCode(response, 4, 4, "empty-URI request response")
            check(handler.records.isEmpty(), "handler invoked for empty URI")
            check(server.unregisterResourceHandler("events"), "unregistration failed")
        }
    }

    private fun testRawWireCapturedFrame() {
        val handler = IntegrationResourceHandler()
        withRawServer(handler) { _, rx, _, frames ->
            results.append("  raw request hex=${hex(RAW_CAPTURED_FRAME)} len=${RAW_CAPTURED_FRAME.size}\n")
            val receiveResult = rx.receiveData(RAW_CAPTURED_FRAME)
            results.append("  RxSource.receiveData=$receiveResult\n")
            check(receiveResult == 0, "RxSource.receiveData returned $receiveResult")
            waitUntil { handler.records.isNotEmpty() && frames.isNotEmpty() }

            val record = handler.records.singleOrNull() ?: error("expected one handler record from raw frame, got ${handler.records.size}")
            check(record.method == Method.POST, "raw frame method mismatch: ${record.method}")
            check(record.path == "events", "raw frame path mismatch: ${record.path}")
            check(record.payload.contentEquals(RSET_PAYLOAD), "raw frame payload mismatch: ${hex(record.payload)}")
            check(!record.onMainThread, "raw frame callback ran on main thread")
            check(record.threadName != Thread.currentThread().name, "raw frame callback ran on test thread")
            assertRunLoopThread(record)

            val responseFrame = frames.firstOrNull() ?: error("TxSink captured no response frame")
            results.append("  TxSink response=${hex(responseFrame)} thread=${record.threadName}\n")
            check(responseFrame.size >= 2, "response frame too short: ${hex(responseFrame)}")
            check((responseFrame[1].toInt() and 0xFF) == 0x44, "raw response code != 2.04 Changed: ${hex(responseFrame)}")
            check((responseFrame.last().toInt() and 0xFF) == 0x2A, "raw response body missing: ${hex(responseFrame)}")
        }
    }

    private fun testMalformedDatagramsDrop() {
        val handler = IntegrationResourceHandler()
        withRawServer(handler) { _, rx, _, frames ->
            val malformed = listOf(
                "empty" to ByteArray(0),
                "one_byte" to byteArrayOf(0x40),
                "bad_version" to byteArrayOf(0x00, 0x02, 0x00, 0x00),
                "bad_tkl" to byteArrayOf(0x4F, 0x02, 0x00, 0x00),
                "truncated_option" to byteArrayOf(0x40, 0x02, 0x00, 0x00, 0xB6.toByte(), 0x65),
            )
            for ((name, bytes) in malformed) {
                val rc = rx.receiveData(bytes)
                results.append("  malformed[$name] len=${bytes.size} receiveData=$rc\n")
                check(rc == 0, "malformed[$name] returned $rc")
            }
            Thread.sleep(50)
            check(handler.records.isEmpty(), "handler invoked for malformed datagram")
            check(frames.isEmpty(), "response emitted for malformed datagram")

            val rc = rx.receiveData(RAW_CAPTURED_FRAME)
            check(rc == 0, "valid frame after malformed returned $rc")
            waitUntil { handler.records.isNotEmpty() && frames.isNotEmpty() }
            Thread.sleep(50)
            check(handler.records.size == 1, "valid frame after malformed dispatched ${handler.records.size} times")
            check(frames.size == 1, "valid frame after malformed produced ${frames.size} responses")
        }
    }

    private fun withRawServer(
        handler: IntegrationResourceHandler,
        block: (CoapEndpoint, RxSource, TxSink, MutableList<ByteArray>) -> Unit,
    ) {
        val server = CoapEndpoint()
        val rxSource = RxSource(logFrames = false)
        val txSink = TxSink(logFrames = false)
        val frames = Collections.synchronizedList(mutableListOf<ByteArray>())
        txSink.setTxListener { bytes -> frames.add(bytes.copyOf()) }
        var registeredPath: String? = null
        try {
            val registered = server.registerResourceHandler("events", handler)
            registeredPath = registered.path
            check(registered.isRegistered, "raw server registration inactive")
            results.append("  raw server registration=OK path=${registered.path} ref=${registered.nativeReference}\n")
            server.attach(RawInjectLink(rxSource, txSink))
            block(server, rxSource, txSink, frames)
        } finally {
            registeredPath?.let {
                val removed = runCatching { server.unregisterResourceHandler(it) }.getOrNull()
                results.append("  raw server unregistration=$removed\n")
            }
            runCatching { server.detach() }
            runCatching { server.close() }
            runCatching { rxSource.close() }
            runCatching { txSink.close() }
        }
    }

    private fun assertRunLoopThread(record: RecordedRequest) {
        val thread = Thread.getAllStackTraces().keys.firstOrNull { it.id == record.threadId }
            ?: error("callback thread id=${record.threadId} no longer alive")
        val frames = thread.stackTrace
        val isRunLoopThread = frames.any {
            it.className == "com.fitbit.goldengate.bindings.RunLoop" && it.methodName == "run"
        }
        check(
            isRunLoopThread,
            "callback thread '${thread.name}' is not the GG RunLoop thread; stack=${frames.joinToString(" <- ") { "${it.className}.${it.methodName}" }}",
        )
    }

    private fun waitUntil(timeoutMs: Long = 1_000L, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (!condition() && SystemClock.elapsedRealtime() < deadline) {
            Thread.sleep(5)
        }
        check(condition(), "timed out after ${timeoutMs}ms waiting for native callback")
    }

    private fun hex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02X".format(it.toInt() and 0xFF) }

    private fun testShutdownNoCallback() {
        val client = CoapEndpoint()
        val server = CoapEndpoint()
        val handler = IntegrationResourceHandler()
        try {
            attach(client, server)
            server.registerResourceHandler("events", handler)
            checkResponseCode(send(client, request("events", Method.POST, RSET_PAYLOAD)), 2, 4, "pre-shutdown request")
            check(server.unregisterResourceHandler("events"), "unregistration failed")
            val countBeforeClose = handler.records.size
            client.detach()
            server.close()
            client.close()
            Thread.sleep(100)
            check(handler.records.size == countBeforeClose, "callback occurred after endpoint closure")
        } finally {
            runCatching { server.unregisterResourceHandler("events") }
            runCatching { client.detach() }
            runCatching { server.close() }
            runCatching { client.close() }
        }
    }

    private fun testLifecycleUnregisterDetachClose() {
        val server = CoapEndpoint()
        val lifecycle = newLifecycle(server)
        val rxSource = RxSource(logFrames = false)
        val txSink = TxSink(logFrames = false)
        val frames = Collections.synchronizedList(mutableListOf<ByteArray>())
        txSink.setTxListener { bytes -> frames.add(bytes.copyOf()) }
        val handler = IntegrationResourceHandler()
        try {
            check(lifecycle.state == EndpointLifecycleState.CREATED, "initial state=${lifecycle.state}")
            lifecycle.attach(RawInjectLink(rxSource, txSink))
            check(lifecycle.state == EndpointLifecycleState.ATTACHED, "state after attach=${lifecycle.state}")
            val registered = lifecycle.register("events", handler)
            check(lifecycle.state == EndpointLifecycleState.REGISTERED, "state after register=${lifecycle.state}")
            check(registered.isRegistered, "registration failed")

            check(rxSource.receiveData(RAW_CAPTURED_FRAME) == 0, "valid frame receiveData failed")
            waitUntil { handler.records.isNotEmpty() && frames.isNotEmpty() }
            check(handler.records.size == 1, "expected one callback, got ${handler.records.size}")
            check((frames[0][1].toInt() and 0xFF) == 0x44, "first response not 2.04: ${hex(frames[0])}")

            check(lifecycle.unregister("events"), "unregister returned false")
            check(lifecycle.state == EndpointLifecycleState.UNREGISTERED, "state after unregister=${lifecycle.state}")

            check(rxSource.receiveData(RAW_CAPTURED_FRAME) == 0, "post-unregister frame receiveData failed")
            waitUntil { frames.size >= 2 }
            Thread.sleep(50)
            check(handler.records.size == 1, "handler callback occurred after unregistration")
            check((frames[1][1].toInt() and 0xFF) == 0x84, "post-unregister response not 4.04: ${hex(frames[1])}")

            check(lifecycle.detach(), "detach returned false")
            check(lifecycle.state == EndpointLifecycleState.DETACHED, "state after detach=${lifecycle.state}")
            check(lifecycle.close(), "close returned false")
            check(lifecycle.state == EndpointLifecycleState.CLOSED, "state after close=${lifecycle.state}")

            val expected = listOf(
                EndpointLifecycleState.CREATED,
                EndpointLifecycleState.ATTACHED,
                EndpointLifecycleState.REGISTERED,
                EndpointLifecycleState.UNREGISTERED,
                EndpointLifecycleState.DETACHED,
                EndpointLifecycleState.CLOSED,
            )
            check(lifecycle.history == expected, "lifecycle history mismatch: ${lifecycle.history}")
            results.append("  lifecycle=${lifecycle.history.joinToString(" -> ")}\n")
            Thread.sleep(100)
            check(handler.records.size == 1, "callback occurred after endpoint closure")
        } finally {
            runCatching { lifecycle.cleanup() }
            runCatching { rxSource.close() }
            runCatching { txSink.close() }
        }
    }

    private fun testCloseWhileCallbackPending() {
        val client = CoapEndpoint()
        val server = CoapEndpoint()
        val handler = IntegrationResourceHandler()
        val entered = CountDownLatch(1)
        val sendExecutor = Executors.newSingleThreadExecutor()
        val closeExecutor = Executors.newSingleThreadExecutor()
        var registeredPath: String? = null
        try {
            attach(client, server)
            handler.enteredLatch = entered
            handler.handlerDelayMs = 150L
            val registered = server.registerResourceHandler("events", handler)
            registeredPath = registered.path

            val sendFuture = sendExecutor.submit<IncomingResponse> {
                send(client, request("events", Method.POST, RSET_PAYLOAD))
            }
            check(entered.await(1, TimeUnit.SECONDS), "handler callback did not start in time")

            val closeFuture = closeExecutor.submit<Unit> { client.close() }
            closeFuture.get(3, TimeUnit.SECONDS)
            val sendOutcome = runCatching { sendFuture.get(3, TimeUnit.SECONDS) }
            results.append(
                "  closeWhilePending sendOutcome=" +
                    sendOutcome.fold(
                        { "response=${it.getResponseCode().responseClass}.${it.getResponseCode().detail}" },
                        { "error=${it.javaClass.simpleName}" },
                    ) + "\n",
            )

            val removed = server.unregisterResourceHandler("events")
            check(removed, "unregistration after pending close failed")
            registeredPath = null
            server.close()
            Thread.sleep(100)
            check(handler.records.size == 1, "unexpected callback count after pending close: ${handler.records.size}")
            check(client.getThisPointerWrapper() == 0L, "closed client pointer was not cleared")
        } finally {
            registeredPath?.let { runCatching { server.unregisterResourceHandler(it) } }
            runCatching { client.close() }
            runCatching { server.close() }
            sendExecutor.shutdownNow()
            closeExecutor.shutdownNow()
        }
    }

    private fun testCallbackAfterUnregister() {
        withLinkedEndpoints { client, server ->
            val handler = IntegrationResourceHandler()
            server.registerResourceHandler("events", handler)
            checkResponseCode(send(client, request("events", Method.POST, RSET_PAYLOAD)), 2, 4, "pre-unregister request")
            check(server.unregisterResourceHandler("events"), "unregistration failed")
            val response = send(client, request("events", Method.POST, RSET_PAYLOAD))
            checkResponseCode(response, 4, 4, "post-unregister request")
            Thread.sleep(50)
            check(handler.records.size == 1, "handler callback after unregister: ${handler.records.size}")
        }
    }

    private fun testDuplicateUnregister() {
        val client = CoapEndpoint()
        val server = CoapEndpoint()
        val clientLifecycle = newLifecycle(client)
        val serverLifecycle = newLifecycle(server)
        try {
            clientLifecycle.attach(EndpointLink(server))
            val handler = IntegrationResourceHandler()
            serverLifecycle.register("events", handler)
            check(serverLifecycle.unregister("events"), "first unregister returned false")
            check(!serverLifecycle.unregister("events"), "second unregister must be a no-op")
            check(!serverLifecycle.unregister("events"), "third unregister must be a no-op")
            check(serverLifecycle.state == EndpointLifecycleState.UNREGISTERED, "state=${serverLifecycle.state}")

            val response = send(client, request("events", Method.POST, RSET_PAYLOAD))
            checkResponseCode(response, 4, 4, "request after duplicate unregister")
            check(handler.records.isEmpty(), "handler invoked after unregister")

            check(clientLifecycle.detach(), "client detach returned false")
            check(clientLifecycle.close(), "client close returned false")
            check(serverLifecycle.close(), "server close returned false")
            results.append("  duplicateUnregister second=false third=false state=${serverLifecycle.state}\n")
        } finally {
            clientLifecycle.cleanup()
            serverLifecycle.cleanup()
        }
    }

    private fun testDuplicateDetach() {
        val client = CoapEndpoint()
        val server = CoapEndpoint()
        val clientLifecycle = newLifecycle(client)
        try {
            clientLifecycle.attach(EndpointLink(server))
            check(clientLifecycle.detach(), "first detach returned false")
            check(!clientLifecycle.detach(), "second lifecycle detach must be a no-op")
            client.detach() // production detach is also idempotent
            check(clientLifecycle.state == EndpointLifecycleState.DETACHED, "state=${clientLifecycle.state}")
            check(clientLifecycle.close(), "close after duplicate detach returned false")
            server.close()
            results.append("  duplicateDetach lifecycleSecond=false productionSecond=noop state=${clientLifecycle.state}\n")
        } finally {
            clientLifecycle.cleanup()
            runCatching { server.close() }
        }
    }

    private fun testDuplicateClose() {
        val directEndpoint = CoapEndpoint()
        directEndpoint.close()
        directEndpoint.close()
        check(directEndpoint.getThisPointerWrapper() == 0L, "direct endpoint pointer not cleared")

        val lifecycleEndpoint = CoapEndpoint()
        val lifecycle = newLifecycle(lifecycleEndpoint)
        check(lifecycle.close(), "first lifecycle close returned false")
        check(!lifecycle.close(), "second lifecycle close must be a no-op")
        check(lifecycle.state == EndpointLifecycleState.CLOSED, "state=${lifecycle.state}")

        val client = CoapEndpoint()
        val server = CoapEndpoint()
        try {
            client.attach(EndpointLink(server))
            client.close()
            client.close()
            server.close()
            results.append("  duplicateClose directSecond=noop lifecycleSecond=false state=${lifecycle.state}\n")
        } finally {
            runCatching { client.close() }
            runCatching { server.close() }
        }
    }

    private fun testProductionCloseDetaches() {
        val client = CoapEndpoint()
        val server = CoapEndpoint()
        val handler = IntegrationResourceHandler()
        try {
            attach(client, server)
            server.registerResourceHandler("events", handler)
            checkResponseCode(send(client, request("events", Method.POST, RSET_PAYLOAD)), 2, 4, "pre-close request")
            check(server.unregisterResourceHandler("events"), "unregistration failed")

            // Deliberately no client.detach(): production close() must detach before destroy.
            client.close()
            check(client.getThisPointerWrapper() == 0L, "client pointer not cleared after close")
            server.close()
            Thread.sleep(100)
            check(handler.records.size == 1, "unexpected callback after production close")
            results.append("  productionCloseAutoDetach=true pointerCleared=true\n")
        } finally {
            runCatching { server.unregisterResourceHandler("events") }
            runCatching { client.close() }
            runCatching { server.close() }
        }
    }

    private fun testGcRegisteredHandler() {
        withLinkedEndpoints { client, server ->
            var strong: IntegrationResourceHandler? = IntegrationResourceHandler()
            val weak = WeakReference<IntegrationResourceHandler>(strong)
            val registration = server.registerResourceHandler("events", strong!!)
            strong = null
            forceGc(5)

            var alive: IntegrationResourceHandler? = weak.get()
            check(alive != null, "registered handler collected while native/Kotlin registration should retain it")
            val response = send(client, request("events", Method.POST, RSET_PAYLOAD))
            checkResponseCode(response, 2, 4, "GC-retained handler response")
            check(alive!!.records.size == 1, "GC-retained handler was not invoked")
            alive = null

            check(registration.unregister(), "unregistration failed")
            var cleared = false
            for (i in 0 until 30) {
                forceGc(1)
                if (weak.get() == null) {
                    cleared = true
                    break
                }
            }
            results.append("  gcRegisteredRetained=true clearedAfterUnregister=$cleared\n")
            check(cleared, "handler WeakReference did not clear after unregister (possible native global-ref leak)")
        }
    }

    private fun testRepeatedCreateDestroyCycles() {
        val cycles = 10
        repeat(cycles) { index ->
            val client = CoapEndpoint()
            val server = CoapEndpoint()
            val handler = IntegrationResourceHandler()
            try {
                attach(client, server)
                server.registerResourceHandler("events", handler)
                val response = send(client, request("events", Method.POST, RSET_PAYLOAD))
                checkResponseCode(response, 2, 4, "cycle $index POST /events")
                check(handler.records.size == 1, "cycle $index record count")
                check(handler.records[0].payload.contentEquals(RSET_PAYLOAD), "cycle $index payload")
                check(server.unregisterResourceHandler("events"), "cycle $index unregistration failed")
                client.close()
                server.close()
                check(handler.records.size == 1, "cycle $index callback after close")
            } finally {
                runCatching { server.unregisterResourceHandler("events") }
                runCatching { client.close() }
                runCatching { server.close() }
            }
        }
        results.append("  repeatedCreateDestroyCycles=$cycles\n")
    }

    private fun testInvalidUriPathRejected() {
        val server = CoapEndpoint()
        try {
            val invalidPaths = listOf(
                "",
                "   ",
                "/",
                "///",
                "events/",
                "a//b",
                "/a//b",
                "events?x=1",
                "events#fragment",
                "ev\u0000ents",
            )
            for (path in invalidPaths) {
                val thrown = runCatching {
                    server.registerResourceHandler(path, IntegrationResourceHandler())
                }.exceptionOrNull()
                check(thrown is IllegalArgumentException, "invalid path '$path' was not rejected: $thrown")
            }
            check(server.registeredResourceHandlerPaths().isEmpty(), "invalid path changed registration state")
            results.append("  invalidPathsRejected=${invalidPaths.size}\n")
        } finally {
            runCatching { server.close() }
        }
    }

    private fun testDuplicatePathRejected() {
        withLinkedEndpoints { client, server ->
            val handler1 = IntegrationResourceHandler()
            val handler2 = IntegrationResourceHandler()
            val registered = server.registerResourceHandler("/events", handler1)
            check(registered.path == "events", "leading slash not normalized: ${registered.path}")
            val duplicate = runCatching {
                server.registerResourceHandler("events", handler2)
            }.exceptionOrNull()
            check(duplicate is CoapResourceHandlerException, "duplicate path not rejected: $duplicate")
            check(server.registeredResourceHandlerPaths() == setOf("events"), "registration paths changed")
            val response = send(client, request("events", Method.POST, RSET_PAYLOAD))
            checkResponseCode(response, 2, 4, "first handler response")
            check(handler1.records.size == 1 && handler2.records.isEmpty(), "wrong handler invoked after duplicate rejection")
            check(server.unregisterResourceHandler("events"), "unregistration failed")
            results.append("  duplicatePathRejected=true pathNormalized=true\n")
        }
    }

    private fun testRegistrationAfterShutdownRejected() {
        val server = CoapEndpoint()
        server.close()
        server.close()
        val thrown = runCatching {
            server.registerResourceHandler("events", IntegrationResourceHandler())
        }.exceptionOrNull()
        check(thrown is CoapResourceHandlerException, "registration after shutdown not rejected: $thrown")
        check(server.registeredResourceHandlerPaths().isEmpty(), "registration map changed after shutdown")
        results.append("  postShutdownRegistrationRejected=true repeatedClose=true\n")
    }

    private fun testUnregisterUnknownPath() {
        withLinkedEndpoints { _, server ->
            check(!server.unregisterResourceHandler("missing"), "unknown path returned true")
            server.registerResourceHandler("events", IntegrationResourceHandler())
            check(server.unregisterResourceHandler("events"), "first unregister failed")
            check(!server.unregisterResourceHandler("events"), "duplicate unregister returned true")
            check(server.registeredResourceHandlerPaths().isEmpty(), "registration map not empty")
            results.append("  unknownUnregister=false duplicateUnregister=false\n")
        }
    }

    private fun testNativeRegistrationFailureRollback() {
        val server = CoapEndpoint(
            addResourceHandlerDelegate = { _, _, _ ->
                CoapEndpoint.AddResourceHandlerResult(resultCode = -123, handlerNativeReference = 0L)
            },
            removeResourceHandlerDelegate = null,
        )
        try {
            val thrown = runCatching {
                server.registerResourceHandler("events", IntegrationResourceHandler())
            }.exceptionOrNull()
            check(thrown is CoapResourceHandlerException, "native registration failure not surfaced: $thrown")
            val failure = thrown as CoapResourceHandlerException
            check(failure.errorCode == -123, "native registration error code mismatch: ${failure.errorCode}")
            check(server.registeredResourceHandlerPaths().isEmpty(), "Kotlin map corrupted after native failure")
            check(!server.isResourceHandlerRegistered("events"), "handler reported registered after native failure")
            results.append("  nativeRegistrationFailureRollback=true code=${failure.errorCode}\n")
        } finally {
            runCatching { server.close() }
        }
    }

    private fun testNativeUnregistrationFailureRetainsTracking() {
        var removeCalls = 0
        val server = CoapEndpoint(
            addResourceHandlerDelegate = { _, _, _ ->
                CoapEndpoint.AddResourceHandlerResult(resultCode = 0, handlerNativeReference = 0x1234L)
            },
            removeResourceHandlerDelegate = { reference ->
                removeCalls++
                check(reference == 0x1234L) { "unexpected reference $reference" }
                if (removeCalls == 1) -55 else 0
            },
        )
        try {
            val registration = server.registerResourceHandler("events", IntegrationResourceHandler())
            check(server.isResourceHandlerRegistered("events"), "registration not tracked")
            val firstThrown = runCatching { registration.unregister() }.exceptionOrNull()
            check(firstThrown is CoapResourceHandlerException, "unregistration failure not surfaced: $firstThrown")
            val first = firstThrown as CoapResourceHandlerException
            check(first.errorCode == -55, "unregistration error code mismatch: ${first.errorCode}")
            check(server.isResourceHandlerRegistered("events"), "Kotlin tracking removed after native unregister failure")
            check(removeCalls == 1, "expected one native unregister attempt, got $removeCalls")
            check(registration.unregister(), "retry unregister failed")
            check(removeCalls == 2, "expected two native unregister attempts, got $removeCalls")
            check(!server.isResourceHandlerRegistered("events"), "registration still tracked after retry")
            results.append("  unregisterFailureRetained=true retrySucceeded=true\n")
        } finally {
            runCatching { server.unregisterResourceHandler("events") }
            runCatching { server.close() }
        }
    }

    private fun testCloseUnregisterFailureBlocksDestroy() {
        var failRemove = true
        var removeCalls = 0
        val server = CoapEndpoint(
            addResourceHandlerDelegate = { _, _, _ ->
                CoapEndpoint.AddResourceHandlerResult(resultCode = 0, handlerNativeReference = 0x5678L)
            },
            removeResourceHandlerDelegate = { reference ->
                removeCalls++
                check(reference == 0x5678L) { "unexpected reference $reference" }
                if (failRemove) -77 else 0
            },
        )
        try {
            server.registerResourceHandler("events", IntegrationResourceHandler())
            val thrown = runCatching { server.close() }.exceptionOrNull()
            check(thrown is CoapResourceHandlerException, "close did not surface unregister failure: $thrown")
            val failure = thrown as CoapResourceHandlerException
            check(failure.errorCode == -77, "close error code mismatch: ${failure.errorCode}")
            check(server.isResourceHandlerRegistered("events"), "tracking removed despite close failure")
            check(server.getThisPointerWrapper() != 0L, "endpoint destroyed despite unregister failure")
            check(removeCalls == 1, "expected one unregister attempt, got $removeCalls")
            failRemove = false
            server.close()
            check(!server.isResourceHandlerRegistered("events"), "tracking remained after retry close")
            check(server.getThisPointerWrapper() == 0L, "endpoint not destroyed after retry close")
            check(removeCalls == 2, "expected two unregister attempts, got $removeCalls")
            results.append("  closeBlockedOnUnregisterFailure=true retryClose=true\n")
        } finally {
            runCatching { server.unregisterResourceHandler("events") }
            runCatching { server.close() }
        }
    }

    private fun testCloseUnregistersHandlers() {
        val server = CoapEndpoint()
        val handler = IntegrationResourceHandler()
        val registration = server.registerResourceHandler("events", handler)
        check(registration.isRegistered, "registration inactive")
        check(server.isResourceHandlerRegistered("events"), "handler not tracked")
        server.close()
        check(!registration.isRegistered, "registration still active after close")
        check(!server.isResourceHandlerRegistered("events"), "handler still tracked after close")
        check(server.getThisPointerWrapper() == 0L, "pointer not cleared after close")
        server.close()
        results.append("  closeAutoUnregisteredHandlers=true\n")
    }

    private fun testHandlerInvalidCodeSafe() {
        ResourceHandlerDiagnostics.clear()
        withLinkedEndpoints { client, server ->
            val handler = IntegrationResourceHandler().apply { failureMode = TestFailureMode.INVALID_CODE }
            server.registerResourceHandler("events", handler)
            val response = send(client, request("events", Method.POST, RSET_PAYLOAD))
            checkResponseCode(response, 5, 0, "invalid response code safe response")
            checkSanitizedFailure(
                ResourceHandlerFailurePhase.RESPONSE_VALIDATION,
                IllegalStateException::class.java.name,
            )
            handler.failureMode = TestFailureMode.NONE
            val recovery = send(client, request("events", Method.POST, RSET_PAYLOAD))
            checkResponseCode(recovery, 2, 4, "valid request after invalid response code")
            check(server.unregisterResourceHandler("events"), "unregistration failed")
        }
    }

    private fun testHandlerInvalidOptionSafe() {
        ResourceHandlerDiagnostics.clear()
        withLinkedEndpoints { client, server ->
            val handler = IntegrationResourceHandler().apply { failureMode = TestFailureMode.INVALID_OPTION }
            server.registerResourceHandler("events", handler)
            val response = send(client, request("events", Method.POST, RSET_PAYLOAD))
            checkResponseCode(response, 5, 0, "invalid response option safe response")
            checkSanitizedFailure(
                ResourceHandlerFailurePhase.RESPONSE_VALIDATION,
                IllegalStateException::class.java.name,
            )
            handler.failureMode = TestFailureMode.NONE
            val recovery = send(client, request("events", Method.POST, RSET_PAYLOAD))
            checkResponseCode(recovery, 2, 4, "valid request after invalid response option")
            check(server.unregisterResourceHandler("events"), "unregistration failed")
        }
    }

    private fun testHandlerBlockwiseRejectedSafe() {
        ResourceHandlerDiagnostics.clear()
        withLinkedEndpoints { client, server ->
            val handler = IntegrationResourceHandler().apply { failureMode = TestFailureMode.BLOCKWISE }
            server.registerResourceHandler("events", handler)
            val response = send(client, request("events", Method.POST, RSET_PAYLOAD))
            checkResponseCode(response, 5, 0, "blockwise response rejected safely")
            checkSanitizedFailure(
                ResourceHandlerFailurePhase.RESPONSE_VALIDATION,
                IllegalStateException::class.java.name,
            )
            handler.failureMode = TestFailureMode.NONE
            val recovery = send(client, request("events", Method.POST, RSET_PAYLOAD))
            checkResponseCode(recovery, 2, 4, "valid request after blockwise rejection")
            check(server.unregisterResourceHandler("events"), "unregistration failed")
        }
    }

    private fun testHandlerEmptyResponseBodySafe() {
        withLinkedEndpoints { client, server ->
            val handler = IntegrationResourceHandler().apply { failureMode = TestFailureMode.EMPTY_BODY }
            server.registerResourceHandler("events", handler)
            val response = send(client, request("events", Method.POST, RSET_PAYLOAD))
            checkResponseCode(response, 2, 4, "empty response body status")
            check(response.getBody().asData().isEmpty(), "expected empty response body")
            check(handler.records.size == 1, "expected one handler record")
            check(server.unregisterResourceHandler("events"), "unregistration failed")
        }
    }

    private fun testFilterSemantics() {
        withLinkedEndpoints { client, server ->
            val h0 = IntegrationResourceHandler()
            val h1 = IntegrationResourceHandler()
            val h2 = IntegrationResourceHandler()
            server.registerResourceHandler("g0", h0, group = 0)
            server.registerResourceHandler("g1", h1, group = 1)
            server.registerResourceHandler("g2", h2, group = 2)

            // Default BlueBit NONE (native group 0) allows all handlers.
            for (path in listOf("g0", "g1", "g2")) {
                checkResponseCode(send(client, request(path, Method.POST, RSET_PAYLOAD)), 2, 4, "NONE $path")
            }
            check(h0.records.size == 1 && h1.records.size == 1 && h2.records.size == 1, "NONE handler counts wrong")

            // BlueBit GROUP_1 maps to native group 1.
            server.setRequestFilterGroup(CoapGroupRequestFilterMode.GROUP_1)
            checkResponseCode(send(client, request("g0", Method.POST, RSET_PAYLOAD)), 4, 1, "GROUP_1 g0")
            checkResponseCode(send(client, request("g1", Method.POST, RSET_PAYLOAD)), 2, 4, "GROUP_1 g1")
            checkResponseCode(send(client, request("g2", Method.POST, RSET_PAYLOAD)), 4, 1, "GROUP_1 g2")
            check(h0.records.size == 1 && h1.records.size == 2 && h2.records.size == 1, "GROUP_1 handler counts wrong")

            // BlueBit ALL maps to native group 0 (all handlers allowed).
            server.setRequestFilterGroup(CoapGroupRequestFilterMode.ALL)
            for (path in listOf("g0", "g1", "g2")) {
                checkResponseCode(send(client, request(path, Method.POST, RSET_PAYLOAD)), 2, 4, "ALL $path")
            }
            check(h0.records.size == 2 && h1.records.size == 3 && h2.records.size == 2, "ALL handler counts wrong")

            server.setRequestFilterGroup(CoapGroupRequestFilterMode.NONE)
            check(server.unregisterResourceHandler("g0"), "unregister g0 failed")
            check(server.unregisterResourceHandler("g1"), "unregister g1 failed")
            check(server.unregisterResourceHandler("g2"), "unregister g2 failed")
            results.append("  filterMapping NONE->0 GROUP_1->1 ALL->0 verified\n")
        }
    }

    private fun testShutdownWhileCallbackPending() {
        val server = CoapEndpoint()
        val rxSource = RxSource(logFrames = false)
        val txSink = TxSink(logFrames = false)
        val handler = IntegrationResourceHandler()
        val entered = CountDownLatch(1)
        val injectExecutor = Executors.newSingleThreadExecutor()
        val closeExecutor = Executors.newSingleThreadExecutor()
        try {
            server.registerResourceHandler("events", handler)
            server.attach(RawInjectLink(rxSource, txSink))
            handler.enteredLatch = entered
            handler.handlerDelayMs = 150L

            val injectFuture = injectExecutor.submit<Int> { rxSource.receiveData(RAW_CAPTURED_FRAME) }
            check(entered.await(1, TimeUnit.SECONDS), "handler callback did not start in time")
            val closeFuture = closeExecutor.submit<Unit> { server.close() }
            closeFuture.get(3, TimeUnit.SECONDS)
            injectFuture.get(3, TimeUnit.SECONDS)
            Thread.sleep(100)

            check(handler.records.size == 1, "unexpected callback count during shutdown: ${handler.records.size}")
            check(!server.isResourceHandlerRegistered("events"), "handler still tracked after shutdown")
            check(server.getThisPointerWrapper() == 0L, "server pointer not cleared after shutdown")
            results.append("  shutdownWhileCallbackPending=clean callbackCount=${handler.records.size}\n")
        } finally {
            runCatching { server.unregisterResourceHandler("events") }
            runCatching { server.detach() }
            runCatching { server.close() }
            runCatching { rxSource.close() }
            runCatching { txSink.close() }
            injectExecutor.shutdownNow()
            closeExecutor.shutdownNow()
        }
    }

    private fun testLifecycleFromCallbackRejected() {
        withLinkedEndpoints { client, server ->
            val handler = IntegrationResourceHandler()
            var rejected: Throwable? = null
            handler.callbackAction = {
                rejected = runCatching { server.close() }.exceptionOrNull()
            }
            server.registerResourceHandler("events", handler)
            val response = send(client, request("events", Method.POST, RSET_PAYLOAD))
            checkResponseCode(response, 2, 4, "callback lifecycle rejection response")
            check(rejected is CoapResourceHandlerException, "close from callback thread was not rejected: $rejected")
            check(handler.records.size == 1, "expected one handler record")
            check(server.isResourceHandlerRegistered("events"), "handler unregistered by rejected close")
            check(server.unregisterResourceHandler("events"), "unregistration failed")
            results.append("  callbackThreadCloseRejected=true\n")
        }
    }

    private fun newLifecycle(endpoint: CoapEndpoint): EndpointLifecycle =
        EndpointLifecycle(
            endpoint = endpoint,
            attachFn = { e, link -> e.attach(link) },
            registerFn = { e, path, handler, group -> e.registerResourceHandler(path, handler, group) },
            unregisterFn = { e, path -> e.unregisterResourceHandler(path) },
        )

    private fun forceGc(rounds: Int) {
        repeat(rounds) {
            System.gc()
            System.runFinalization()
            Thread.sleep(20)
        }
    }

    private fun runCloseUnsafeTest() {
        val client = CoapEndpoint()
        val server = CoapEndpoint()
        attach(client, server)
        // Deliberately closes the peer endpoint before the attached endpoint. Production
        // CoapEndpoint.close() now detaches the endpoint that owns the attachment, but the
        // peer has no reverse reference; destroying it first leaves the attached client holding
        // freed native interfaces and reproduces the remaining ordering hazard in a separate
        // process. Teardown must close the attached endpoint before its peer.
        server.close()
        client.close()
        Thread.sleep(500)
        results.append("close-unsafe returned without crash (unexpected)\n")
    }

    private fun withLinkedEndpoints(block: (CoapEndpoint, CoapEndpoint) -> Unit) {
        val client = CoapEndpoint()
        val server = CoapEndpoint()
        try {
            attach(client, server)
            block(client, server)
        } finally {
            // Production CoapEndpoint.close() now detaches its own attachment before destroy and
            // unregisters tracked handlers. Still close the attached endpoint before its peer: the
            // peer endpoint has no reverse reference, so peer-first destruction remains unsafe.
            runCatching { client.detach() }
            runCatching { server.close() }
            runCatching { client.close() }
        }
    }

    private fun attach(client: CoapEndpoint, server: CoapEndpoint) {
        client.attach(EndpointLink(server))
    }

    private fun request(path: String, method: Method, body: ByteArray): OutgoingRequest =
        OutgoingRequestBuilder(path, method)
            .forceNonBlockwise(true)
            .body(body)
            .build()

    private fun send(client: CoapEndpoint, request: OutgoingRequest): IncomingResponse =
        runBlocking {
            withTimeout(TIMEOUT_MS) { client.sendRequest(request) }
        }

    private fun check(condition: Boolean, message: String) {
        if (!condition) throw AssertionError(message)
    }

    private fun checkResponseCode(response: IncomingResponse, expectedClass: Int, expectedDetail: Int, label: String) {
        val code = response.getResponseCode()
        check(
            code.responseClass.toInt() == expectedClass && code.detail.toInt() == expectedDetail,
            "$label: expected $expectedClass.${expectedDetail.toString().padStart(2, '0')} but got ${code.responseClass}.${code.detail}",
        )
    }

    private fun endpointLongMethod(endpoint: CoapEndpoint, name: String): Long {
        val method = coapEndpointMethod(name, java.lang.Long.TYPE)
        return method.invoke(endpoint, endpoint.getThisPointerWrapper()) as Long
    }

    private fun coapEndpointMethod(name: String, vararg parameterTypes: Class<*>): ReflectMethod {
        val method = CoapEndpoint::class.java.getDeclaredMethod(name, *parameterTypes)
        method.isAccessible = true
        return method
    }

    private class RawInjectLink(
        private val rxSource: RxSource,
        private val txSink: TxSink,
    ) : DataSinkDataSource {
        override fun getThisPointer(): Long = rxSource.getThisPointer()
        override fun getAsDataSourcePointer(): Long = rxSource.getThisPointer()
        override fun getAsDataSinkPointer(): Long = txSink.getThisPointer()
    }

    private inner class EndpointLink(private val endpoint: CoapEndpoint) : DataSinkDataSource {
        override fun getThisPointer(): Long = endpoint.getThisPointerWrapper()
        override fun getAsDataSourcePointer(): Long = endpointLongMethod(endpoint, "asDataSource")
        override fun getAsDataSinkPointer(): Long = endpointLongMethod(endpoint, "asDataSink")
    }

    companion object {
        private const val TAG = "CoapIntegrationRunner"
        private const val TIMEOUT_MS = 5_000L

        /** Exact 6-byte RSET capture payload (coap frame 10 payload after 0xFF marker). */
        private val RSET_PAYLOAD = byteArrayOf(0x08, 0xF4.toByte(), 0xCA.toByte(), 0xCD.toByte(), 0x93.toByte(), 0x07)

        /** Exact captured CoAP frame 10 from prototype_analysis/offline_poc/test_offline_poc.py. */
        private val RAW_CAPTURED_FRAME = byteArrayOf(
            0x44, 0x02, 0x00, 0x00, 0x00, 0x00, 0x3C, 0x2F,
            0xB6.toByte(), 0x65, 0x76, 0x65, 0x6E, 0x74, 0x73,
            0xFF.toByte(), 0x08, 0xF4.toByte(), 0xCA.toByte(), 0xCD.toByte(), 0x93.toByte(), 0x07,
        )
    }
}
