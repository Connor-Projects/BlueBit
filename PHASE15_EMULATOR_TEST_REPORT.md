# BlueBit Phase 15 — Emulator Integration Test Report

**Date:** 2026-12-21  
**Scope:** Android emulator-only integration of production CoAP resource-handler bindings and lifecycle. No physical Fitbit Inspire 3 was connected or modified. No `/events` registration exists in the production session. The six-byte RSET payload is treated strictly as opaque test data.

## 1. Emulator and Native Environment

| Item | Value |
|---|---|
| Emulator serial | `emulator-5554` |
| AVD | `Pixel_10_Pro_XL` |
| System image | `system-images;android-37.0;google_apis_playstore_ps16k;x86_64` |
| Android API / release | API 37 / Android 17 |
| Device ABI | `x86_64` |
| ABI list | `x86_64,arm64-v8a` |
| Native bridge | `ro.dalvik.vm.native.bridge=libndk_translation.so` |
| Install selection | `adb -s emulator-5554 install -r --abi arm64-v8a ...` |
| Installed `primaryCpuAbi` | `arm64-v8a` (`secondaryCpuAbi=null`) |
| App package / test package | `bluebit.app` / `bluebit.app.test` |
| Installed `libxp.so` | `/data/app/.../bluebit.app-.../lib/arm64/libxp.so`, 426,528 bytes |
| `libxp.so` SHA-256 | `e7314a58127c1da8fec7d586f46e0f293d5ff5faff85038149bbf7f780528620` |
| Java VM version reported by runner | `2.1.0` |
| GoldenGate JNI version | `0.1.0-0-` |
| Native loading path | `System.loadLibrary("xp")` in runner → Android native loader → `libndk_translation.so` for ARM64 |

All final `adb` verification commands used the explicit `-s emulator-5554` selector. The production APK and test APK were installed with the ARM64 ABI selection; `dumpsys package bluebit.app` confirmed `primaryCpuAbi=arm64-v8a`.

Build/install/run commands:

```bash
cd BlueBitApp
./gradlew.bat :app:assembleDebug :app:assembleDebugAndroidTest --console=plain
adb -s emulator-5554 install -r --abi arm64-v8a app/build/outputs/apk/debug/app-debug.apk
adb -s emulator-5554 install -r --abi arm64-v8a app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb -s emulator-5554 shell am instrument -w -e mode full \
  bluebit.app.test/bluebit.coaptest.CoapIntegrationRunner
```

Gradle: `BUILD SUCCESSFUL` (68 tasks). Installs: both `Success`.

## 2. Test Harness Uses Production Bindings

The test APK no longer defines a test-only `ResourceHandlerInvoker`, `RawRequestMessage`, `OutgoingResponse`, or `OutgoingResponseBuilder`. The obsolete Phase 13/14 shim files were removed. The only test-side files are:

- `bluebit/coaptest/CoapIntegrationRunner.kt` — custom instrumentation runner and 43-case suite
- `bluebit/coaptest/IntegrationResourceHandler.kt` — implements production `ResourceHandler`
- `bluebit/coaptest/EndpointLifecycle.kt` — lifecycle guard over production registration API

Dispatch path exercised in every positive case:

```text
Native CoAP request
  -> GG_CoapEndpoint_PutData / GG_CoapEndpoint_OnRequest
  -> production ResourceHandlerInvoker.invoke(RawRequestMessage)
  -> production TrackedResourceHandler -> production ResourceHandler
  -> production OutgoingResponse
  -> native response -> client IncomingResponse
```

Runner output begins with `productionInvoker=true`. No mock replaced `libxp.so`, `CoapEndpoint`, `RxSource`, or `TxSink`.

## 3. Full Safe Suite Results

```text
summary passed=43 failed=0
INSTRUMENTATION_CODE: -1
```

- Total cases: **43**
- Passed: **43**
- Failed: **0**
- Skipped: **0**
- Process crashes in full suite: **0**
- Native library loaded: **OK**
- `GoldenGate.init()`: **OK** (`0.1.0-0-`)

### 3.1 Preserved Phase 14 28-case regression suite

The original 28 safe-suite case names are unchanged and all pass:

```text
PASS synthetic_post_events_rset
PASS empty_payload_post_events
PASS arbitrary_payload_post_events
PASS unknown_uri
PASS get_events_method_not_allowed
PASS immediate_unregistration
PASS duplicate_requests
PASS repeated_registration
PASS handler_exception_safe
PASS empty_uri_request
PASS raw_wire_captured_frame
PASS malformed_datagrams_drop
PASS shutdown_no_callback_after_close
PASS handler_runtime_exception_safe
PASS handler_illegal_state_exception_safe
PASS handler_invalid_response_safe
PASS handler_unsupported_body_safe
PASS handler_empty_payload_exception_safe
PASS handler_repeated_failures_recovery
PASS lifecycle_unregister_detach_close
PASS lifecycle_close_while_callback_pending
PASS lifecycle_callback_after_unregister
PASS lifecycle_duplicate_unregister
PASS lifecycle_duplicate_detach
PASS lifecycle_duplicate_close
PASS lifecycle_production_close_detaches
PASS lifecycle_gc_registered_handler
PASS lifecycle_repeated_create_destroy_cycles
```

`repeated_registration` now asserts the Phase 15 production duplicate-path rejection rather than the earlier native-accepted duplicate; dispatch still reaches the first handler only.

### 3.2 New Phase 15 production cases (15)

```text
PASS phase15_invalid_uri_path_rejected
PASS phase15_duplicate_path_rejected
PASS phase15_registration_after_shutdown_rejected
PASS phase15_unregister_unknown_path
PASS phase15_native_registration_failure_rollback
PASS phase15_native_unregistration_failure_retains_tracking
PASS phase15_close_unregister_failure_blocks_destroy
PASS phase15_close_unregisters_handlers
PASS phase15_handler_invalid_code_safe
PASS phase15_handler_invalid_option_safe
PASS phase15_handler_blockwise_rejected_safe
PASS phase15_handler_empty_response_body_safe
PASS phase15_filter_semantics
PASS phase15_shutdown_while_callback_pending
PASS phase15_lifecycle_from_callback_rejected
```

### 3.3 Key evidence from final run

```text
productionInvoker=true
  registration=OK path=events group=0 ref=136555834445584
  callbackThread=Thread-2 onMain=false options=1
  unregistration=OK
  raw request hex=4402000000003C2FB66576656E7473FF08F4CACD9307 len=22
  RxSource.receiveData=0
  TxSink response=6444000000003C2FFF2A thread=Thread-2
  duplicateRegistrationRejected=true
  sanitizedFailures=1 phase=HANDLER_EXCEPTION exception=java.lang.RuntimeException
  sanitizedFailures=1 phase=RESPONSE_VALIDATION exception=java.lang.IllegalStateException
  lifecycle=CREATED -> ATTACHED -> REGISTERED -> UNREGISTERED -> DETACHED -> CLOSED
  closeWhilePending sendOutcome=response=2.4
  productionCloseAutoDetach=true pointerCleared=true
  gcRegisteredRetained=true clearedAfterUnregister=true
  repeatedCreateDestroyCycles=10
  invalidPathsRejected=10
  nativeRegistrationFailureRollback=true code=-123
  unregisterFailureRetained=true retrySucceeded=true
  closeBlockedOnUnregisterFailure=true retryClose=true
  closeAutoUnregisteredHandlers=true
  filterMapping NONE->0 GROUP_1->1 ALL->0 verified
  shutdownWhileCallbackPending=clean callbackCount=1
  callbackThreadCloseRejected=true
```

### 3.4 Coverage mapping to requirements

| Requirement | Exercised by |
|---|---|
| Production registration API | `synthetic_post_events_rset`, `phase15_duplicate_path_rejected`, `lifecycle_unregister_detach_close` |
| Native POST dispatch to production Kotlin handler | All POST cases; native invokes production `ResourceHandlerInvoker` |
| Exact method/URI/payload preservation | `synthetic_post_events_rset`, `arbitrary_payload_post_events`, `raw_wire_captured_frame`, `get_events_method_not_allowed` |
| Deterministic response and code | `synthetic_post_events_rset` (2.04 + body `2A`), GET 4.05, unknown URI 4.04 |
| Unregistration / detach / close | `immediate_unregistration`, `lifecycle_unregister_detach_close`, `lifecycle_production_close_detaches`, `phase15_close_unregisters_handlers` |
| Repeated create/register/unregister/destroy | `lifecycle_repeated_create_destroy_cycles` (10 cycles) |
| GC protection while registered | `lifecycle_gc_registered_handler`; WeakReference alive while registered, clears after unregister even with handle retained |
| Recovery after handler exception | `handler_runtime_exception_safe`, `handler_illegal_state_exception_safe`, invalid response/body/code/option/blockwise tests |
| Duplicate path | `repeated_registration`, `phase15_duplicate_path_rejected` |
| Invalid URI path | `phase15_invalid_uri_path_rejected` (10 invalid forms) |
| Registration after shutdown | `phase15_registration_after_shutdown_rejected` |
| Unknown/duplicate unregister | `phase15_unregister_unknown_path`, `lifecycle_duplicate_unregister` |
| Native registration failure | `phase15_native_registration_failure_rollback` via internal endpoint seam (returns code -123) |
| Native unregistration failure | `phase15_native_unregistration_failure_retains_tracking` and `phase15_close_unregister_failure_blocks_destroy` via internal seam |
| Handler exception | `handler_exception_safe`, runtime/illegal-state/empty-payload/repeated-failure cases |
| Invalid response object | `handler_invalid_response_safe`, `handler_unsupported_body_safe`, `phase15_handler_invalid_code_safe`, `phase15_handler_invalid_option_safe`, `phase15_handler_blockwise_rejected_safe` |
| Empty body | `empty_payload_post_events`, `phase15_handler_empty_response_body_safe` |
| Malformed request | `malformed_datagrams_drop` (5 malformed datagram forms dropped, valid request still dispatches once) |
| Endpoint shutdown during active callback | `lifecycle_close_while_callback_pending`, `phase15_shutdown_while_callback_pending` |
| Callback after unregister | `lifecycle_callback_after_unregister` |
| Repeated close | `lifecycle_duplicate_close`, `shutdown_no_callback_after_close` |
| Native response generation after handler failure | Recovery assertions after every exception case (5.00 then 2.04) |

The fault-injection cases use the internal `CoapEndpoint` constructor delegates only to simulate native return codes deterministically; the default production constructor always invokes the real JNI externals, and all dispatch/lifecycle integration cases use the real native endpoint.

## 4. Isolated Negative Modes

### 4.1 Peer-first close still crashes (expected native limitation)

Command:

```bash
adb -s emulator-5554 shell am instrument -w -e mode close-unsafe \
  bluebit.app.test/bluebit.coaptest.CoapIntegrationRunner
```

Observed:

```text
INSTRUMENTATION_RESULT: shortMsg=Process crashed.
INSTRUMENTATION_CODE: 0
I/BlueBitGG_CoapEndpoint( 5431): CoapEndpoint destroyed
D/GoldenGate( 5431): [gg.xp.types][GG_GenericInterfaceTrapHandler] FATAL: interface trap called for object at 0x7c3232031c80
F/libc    ( 5431): Fatal signal 6 (SIGABRT) ... in tid 5446 (Thread-2), pid 5431 (bluebit.app)
```

This is the known peer-first endpoint destruction hazard; production `close()` detaches only the endpoint that owns the attachment. Correct ordering is attached endpoint before its peer.

### 4.2 `exception-raw` retired

```text
mode=exception-raw
loadLibrary(xp)=OK
GoldenGate.init=OK version=0.1.0-0-
exception-raw retired: production ResourceHandlerInvoker always returns non-null
summary passed=0 failed=0
INSTRUMENTATION_CODE: -1
```

The Phase 13/14 raw null-return reproduction depended on a test-only unsafe invoker. Production `ResourceHandlerInvoker` now always catches exceptions and returns 5.00; no test-only invoker remains to bypass it.

## 5. Desktop Regression Result

Command:

```bash
cd BlueBitApp
./gradlew.bat :app:desktopTest --console=plain
```

Result:

```text
303 tests completed, 4 failed
```

All four failures are the unchanged deterministic `P6ConnectorTest` issues; no connector production code was modified:

| Test | Failure |
|---|---|
| `send without device ack retries three attempts with the same sn and fails()` (`P6ConnectorTest.kt:219`) | `AssertionFailedError: expected: <true> but was: <false>` |
| `nacks retransmit with the same sn until an accepted ack arrives()` (`P6ConnectorTest.kt:243`) | `AssertionFailedError: expected: <null> but was: <bluebit.fitcloud.native.P6ProtocolException: SN 2 failed after 3 attempts (ack wait timed out for SN 2 (attempt 3))>` |
| `sequence ids start at one per session and reset on disconnect()` (`P6ConnectorTest.kt:275`) | `AssertionFailedError: expected: <2> but was: <1>` |
| `encrypted inbound frames mirror the flag into outgoing sends()` (`P6ConnectorTest.kt:348`) | `bluebit.fitcloud.native.P6ProtocolException: SN 2 failed after 3 attempts (ack wait timed out for SN 2 (attempt 3))` |

Classification: pre-existing stale sequence-number test expectations, unrelated to Phase 15 CoAP binding work. Tests and connector production behavior were not changed.

## 6. Verified vs Not Verified

**Verified on emulator:**

- Production classes satisfy native JNI descriptors; production `ResourceHandlerInvoker` is invoked by native dispatch.
- Production registration, duplicate/path/shutdown validation, exception containment, response validation, diagnostics, filter mapping, GC ownership, ordered lifecycle, and repeated cycles.
- Callback thread is the GG `RunLoop` thread (`Thread-2`), not main/test thread.
- Malformed datagrams remain safely dropped; raw captured RSET frame remains exact.

**Not verified / not claimed:**

- Physical Fitbit Inspire 3 behavior, BLE/GATT transport, pairing, authentication, DTLS, or firmware compatibility.
- Production session wiring/registration of `/events` (intentionally absent in Phase 15).
- Event payload decoding or RSET semantic processing in production.
- Blockwise inbound handler support (intentionally rejected by production invoker).
- Peer-first endpoint destruction safety (remains unsafe; documented).
