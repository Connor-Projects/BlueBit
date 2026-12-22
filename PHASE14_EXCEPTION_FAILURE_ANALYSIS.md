# BlueBit Phase 14 — Handler Exception Failure Analysis

**Date:** 2026-12-21  
**Scope:** Native-to-Kotlin CoAP resource-handler exception path, investigated and hardened in the test-only emulator integration harness. No physical Inspire 3 was connected or modified. No production event endpoint, subscription, authentication, DTLS, GATT-ownership, or native library change was made.

## 1. Verdict

- The shipped `libxp.so` has **no safe null-response recovery**. If a Kotlin handler lets an ordinary exception escape into JNI, the native server callback path receives `null` from `ResourceHandlerInvoker.invoke()` and then dereferences it through JNI, producing a CheckJNI fatal error and `SIGABRT` on the GoldenGate `RunLoop` thread.
- The failure was reproduced in a separate process with `mode=exception-raw`.
- Safe recovery is implemented at the Kotlin `ResourceHandlerInvoker` boundary in the test-only source set: catch `Throwable`, record sanitized diagnostics, validate the response object, and return a fresh deterministic **5.00 Internal Server Error** response. All safe-suite exception and recovery cases pass, and the process survives.
- The native library itself was not patched. `mode=exception-raw` deliberately bypasses the Kotlin safety wrapper and still aborts; this remains the documented native contract limitation.
- Production still lacks `ResourceHandlerInvoker` and the server-side CoAP binding classes. The production implementation, when added, must reproduce the same non-throwing/non-null boundary.

## 2. Reproduction (`mode=exception-raw`)

Command:

```bash
adb logcat -c
adb shell am instrument -w -e mode exception-raw \
  bluebit.app.test/bluebit.coaptest.CoapIntegrationRunner
adb logcat -d -v brief | grep -E "JNI DETECTED|Fatal signal|Abort message|synthetic handler|ResourceHandlerInvoker|getAutogenerate|shortMsg"
```

Observed result:

```text
INSTRUMENTATION_RESULT: shortMsg=Process crashed.
INSTRUMENTATION_CODE: 0
W/System.err(10723): java.lang.IllegalStateException: synthetic handler exception (test-only)
W/System.err(10723): 	at com.fitbit.goldengate.bindings.coap.handler.ResourceHandlerInvoker.invoke(TestResourceHandlerInvoker.kt:128)
F/bluebit.app(10723): java_vm_ext.cc:620] JNI DETECTED ERROR IN APPLICATION: can't call boolean com.fitbit.goldengate.bindings.coap.data.OutgoingResponse.getAutogenerateBlockwiseConfig() on null object
F/bluebit.app(10723): runtime.cc:769] JNI DETECTED ERROR IN APPLICATION: can't call boolean com.fitbit.goldengate.bindings.coap.data.OutgoingResponse.getAutogenerateBlockwiseConfig() on null object
F/libc    (10723): Fatal signal 6 (SIGABRT), code -1 (SI_QUEUE) in tid 10738 (Thread-2), pid 10723 (bluebit.app)
F/DEBUG   (10745): Abort message: 'JNI DETECTED ERROR IN APPLICATION: can't call boolean com.fitbit.goldengate.bindings.coap.data.OutgoingResponse.getAutogenerateBlockwiseConfig() on null object
```

The failing test handler is `IntegrationResourceHandler` with `throwOnHandle = true`; it throws `IllegalStateException` from `TestResourceHandlerInvoker.kt:128` (`onPost`). The raw-mode control disables the catch in `ResourceHandlerInvoker.invoke()` so the exception crosses the JNI call boundary exactly as an unguarded upstream-style implementation would allow.

## 3. Root Cause and Native Failure Location

### 3.1 Native callback sequence

Native inbound dispatch reaches the JNI handler from:

- `G:/Dev/fitbit-air-notification-bridge/platform/android/goldengate/GoldenGateBindings/src/main/cpp/coap/jni_gg_coap_server.cpp:125-234` — `CoapEndpoint_OnRequest`.
- It builds `RawRequestMessage` and invokes `OutgoingResponse_Object_From_Values()` (`jni_gg_coap_server.cpp:71-111`).
- `OutgoingResponse_Object_From_Values()` creates `ResourceHandlerInvoker`, calls `invoke(RawRequestMessage)`, and asserts the returned response is non-null:

```cpp
// jni_gg_coap_server.cpp:99-103
jobject outgoing_response_object = env->CallObjectMethod(
        response_invoker_object,
        response_invoker_invoke_id,
        raw_request_object);
GG_ASSERT(outgoing_response_object);
```

There is no `ExceptionCheck()` or `ExceptionClear()` after `CallObjectMethod`, and no null fallback. When the Kotlin handler throws:

1. The Java exception unwinds through `ResourceHandlerInvoker.invoke()`.
2. JNI `CallObjectMethod` returns `NULL` with the Java exception pending.
3. Native code continues with `outgoing_response_object == NULL`.
4. `CoapEndpoint_OnRequest` calls `CoapEndpoint_AutogenerateBlockwiseConfig_From_Response_Object(outgoing_response_object)` at `jni_gg_coap_server.cpp:160`.
5. That helper calls `CallBooleanMethod(response, get_autogenerate_blockwise_config)` at `jni_gg_coap_common.cpp:900-916`.
6. ART CheckJNI rejects the null receiver and aborts the process on the GG `RunLoop` thread.

The shipped binary did not stop at `GG_ASSERT(outgoing_response_object)`; it proceeded to the null-method call, which is the observed fatal path. In a build where `GG_ASSERT` maps to `assert()` (see `xp/common/gg_port.h:143-145`), the same null response can instead abort at the assertion before the getter call.

### 3.2 Answers to the investigation questions

| Question | Finding |
|---|---|
| Which object is null? | The `OutgoingResponse` returned from the JNI `ResourceHandlerInvoker.invoke()` call. Native then tries `getAutogenerateBlockwiseConfig()` on that null object. |
| Does the exception escape the Kotlin callback? | Yes, in raw/unguarded mode it unwinds out of the Kotlin handler through `invoke()` into the JNI call. The native side observes it as a null return, not as a Kotlin exception. |
| Does native expect a non-null response? | Yes. `GG_ASSERT(outgoing_response_object)` at `jni_gg_coap_server.cpp:103` and immediate getter calls assume non-null. There is no null-response fallback. |
| Before or after callback returns? | The failure occurs after the Kotlin handler throws and before native response construction: `CallObjectMethod` returns null, then native reads the null response object. The exception itself is not caught or cleared by native. |
| Does upstream handle this differently? | No. Upstream `G:/Dev/fitbit-air-notification-bridge/platform/android/goldengate/GoldenGateBindings/src/main/kotlin/com/fitbit/goldengate/bindings/coap/handler/ResourceHandlerInvoker.kt:31-63` calls `responseSingle.blockingGet()` at line 57 and has no `try/catch`. An Rx error or handler exception escapes the same way. |
| Does native expect an exception-clearing/response-building sequence? | The native code has no `ExceptionCheck`/`ExceptionClear` sequence at all. It expects the Kotlin `invoke()` method to return a valid non-null `OutgoingResponse`; the safe sequence is therefore inside Kotlin before JNI returns. Native does not synthesize a response for a null return. |
| Where is the response consumed? | `jni_gg_coap_server.cpp:157-231` reads `autogenerateBlockwiseConfig`, options, response code, and body, then constructs the CoAP response. |

## 4. Verified Response Construction

The failure response is **not guesswork**:

- Production `ResponseCode.internalServerError` is `(5, 0)` in `BlueBitApp/app/src/androidMain/kotlin/com/fitbit/goldengate/bindings/coap/data/ResponseCode.kt`.
- Native encodes a response code as `(responseClass * 100) + detail` in `jni_gg_coap_common.cpp:743-777`, then maps it through `GG_COAP_MESSAGE_CODE`.
- The emulator client observed `5.00` from the safe wrapper in every exception test.
- The response builder in `TestServerMessages.kt` creates a fresh response with:
  - response code `5.00`,
  - empty body (`EmptyOutgoingBody`),
  - empty options list,
  - `autogenerateBlockwiseConfig = false`.
- `jni_gg_coap_common.cpp:79-108` accepts `EmptyOutgoingBody` and `BytesArrayOutgoingBody`; the wrapper now validates this before returning a handler response.

## 5. Safe Exception Boundary Implemented (Test-Only)

File: `BlueBitApp/app/src/androidInstrumentedTest/kotlin/com/fitbit/goldengate/bindings/coap/handler/TestResourceHandlerInvoker.kt`

### 5.1 Invocation boundary

`ResourceHandlerInvoker.invoke()` (`TestResourceHandlerInvoker.kt:120-141`):

1. Dispatches `GET`/`POST`/`PUT`/`DELETE` to the test handler.
2. Catches `Throwable` from handler execution.
3. Records a sanitized failure with the phase:
   - `HANDLER_EXCEPTION` if the handler threw, or
   - `RESPONSE_VALIDATION` if the returned response was null or invalid.
4. If the safety switch is enabled (safe suite), returns `errorResponse()`; it never returns null and never rethrows into JNI.
5. The `catchHandlerExceptions = false` switch exists only for the isolated `mode=exception-raw` reproduction.

### 5.2 Response validation

`validateResponse()` (`TestResourceHandlerInvoker.kt:147-165`) forces every native getter and rejects:

- null response object,
- null `getResponseCode()`,
- null/unsupported body (`EmptyOutgoingBody` and `BytesArrayOutgoingBody` only),
- null `getOptions()`.

This ensures a null or invalid response is converted inside Kotlin before it reaches native `CallBooleanMethod`/`CallObjectMethod`/`CallByteMethod` calls.

### 5.3 Sanitized diagnostics

`SanitizedHandlerFailure` (`TestResourceHandlerInvoker.kt:32-38`) retains only:

- sequence number,
- failure phase,
- handler class name,
- exception type name,
- timestamp.

The log line is fixed:

```text
CoAP handler failure phase=<PHASE> handler=<class> exception=<type>; returning 5.00
```

It does not log exception messages, stack traces, request payload bytes, native pointers, or handler state. The test-only `EmulatorInvokerConfig.lastOriginalThrowable` retains the original throwable in memory solely for test assertions; it is never passed to native code and is not logged. Logcat inspection after the safe suite found no `SENSITIVE_TEST_PAYLOAD_9F3A2B` marker and only the fixed sanitized warning lines.

### 5.4 Threading behavior

- Callback executes on the GoldenGate `RunLoop` thread (`Thread-2` in emulator runs), not on Android main or instrumentation threads.
- The safe boundary performs only classification, validation, bounded diagnostic recording, and construction of an in-memory response; it does not block, sleep, or perform I/O.
- `Log.w` is synchronous on the RunLoop thread. For the test boundary this is bounded and safe, but a future production implementation should rate-limit or buffer repeated diagnostics so handler-failure logging cannot prolong transport-thread occupancy.
- Existing test `testCloseWhileCallbackPending` also confirms the GG loop serializes callbacks and teardown; see `PHASE14_LIFECYCLE_HARDENING.md`.

## 6. Tests Exercising the Exception Boundary

All pass in the 28-case safe suite:

| Case | Failure mode | Result |
|---|---|---|
| `handler_exception_safe` | `IllegalStateException` via legacy `throwOnHandle` | 5.00 response; process alive; unregister succeeds |
| `handler_runtime_exception_safe` | `RuntimeException` | 5.00; sanitized diagnostic; subsequent valid POST returns 2.04 |
| `handler_illegal_state_exception_safe` | `IllegalStateException` | 5.00; sanitized diagnostic; recovery works |
| `handler_invalid_response_safe` | Response getters throw | Caught at response validation; 5.00; recovery works |
| `handler_unsupported_body_safe` | `InputStreamOutgoingBody` (unsupported by native serializer) | Caught at response validation; 5.00; recovery works |
| `handler_empty_payload_exception_safe` | RuntimeException with empty payload | 5.00; empty payload preserved in record; recovery works |
| `handler_repeated_failures_recovery` | 5 consecutive failures with mixed payload lengths | 5 x 5.00; sanitized count 5; subsequent valid POST 2.04; endpoint not corrupted |

The client received a valid CoAP response in every case; no process abort, deadlock, or callback-count corruption was observed.

## 7. Limitations and Required Production Work

- **Native still has the unsafe null contract.** If any future Kotlin `ResourceHandlerInvoker` throws or returns null without its own guard, the native library can still abort. `mode=exception-raw` is intentionally kept as a separate instrumentation invocation to document this.
- **Production server bindings are still absent.** BlueBit `androidMain` has no `ResourceHandlerInvoker`, `RawRequestMessage`, `OutgoingResponse`, or `OutgoingResponseBuilder`. The test APK supplies these classes for the integration test only.
- **Production exception boundary is not yet implemented.** A production `ResourceHandlerInvoker` must catch `Throwable`, avoid returning null, validate response fields/body types, and emit only sanitized diagnostics. It must not retain arbitrary exception objects indefinitely.
- **Native exception checking was not patched.** Changing `libxp.so` is outside Phase 14 scope and would require a separate native-source/build approval.
- **No physical device behavior is claimed.** The exception path was verified on the Android emulator using the shipped ARM64 `libxp.so`; physical Inspire 3 validation remains out of scope.
