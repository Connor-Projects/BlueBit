# BlueBit Phase 14 — Emulator CoAP Integration Test Results

**Date:** 2026-12-21  
**Scope:** Emulator-only synthetic inbound CoAP test using the shipped `libxp.so` and actual native request-dispatch path. No physical Fitbit Inspire 3 was connected or modified. The six-byte RSET payload is treated strictly as opaque test data. No production event endpoint or subscription was added.

## 1. Environment and Build

| Item | Value |
|---|---|
| Emulator serial | `emulator-5554` |
| AVD | `Pixel_10_Pro_XL` |
| System image | `system-images;android-37.0;google_apis_playstore_ps16k;x86_64` (from Phase 12 readiness; API 37 observed) |
| Android release | `17` (`ro.build.version.release`) |
| Device ABI | `x86_64` |
| ABI list | `x86_64,arm64-v8a` |
| Native bridge | `ro.dalvik.vm.native.bridge=libndk_translation.so` |
| App package | `bluebit.app` |
| Test package | `bluebit.app.test` |
| Install ABI | `--abi arm64-v8a` |
| Installed primary ABI | `arm64-v8a` (`secondaryCpuAbi=null`) |
| Installed `libxp.so` | `/data/app/.../bluebit.app-.../lib/arm64/libxp.so`, 426,528 bytes |
| `libxp.so` SHA-256 | `e7314a58127c1da8fec7d586f46e0f293d5ff5faff85038149bbf7f780528620` |
| Java VM version reported by runner | `2.1.0` |
| GoldenGate version via JNI | `0.1.0-0-` |
| Instrumentation runner | `bluebit.coaptest.CoapIntegrationRunner` |

Build/install command (after the final source edit):

```bash
cd BlueBitApp
./gradlew.bat :app:assembleDebug :app:assembleDebugAndroidTest --console=plain
adb install -r --abi arm64-v8a app/build/outputs/apk/debug/app-debug.apk
adb install -r --abi arm64-v8a app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
```

Result:

```text
BUILD SUCCESSFUL in 4s
68 actionable tasks: 4 executed, 64 up-to-date
Performing Streamed Install
Success
Performing Streamed Install
Success
```

The native library is loaded on the GG loop through normal Android native loading (`System.loadLibrary("xp")` in the test runner); the ARM64 library executes via the emulator's `libndk_translation.so`. No mock was substituted for `libxp.so`, `CoapEndpoint`, `RxSource`, or `TxSink`.

## 2. Baseline 13-Case Regression

Execution command:

```bash
adb shell am instrument -w -e mode full \
  bluebit.app.test/bluebit.coaptest.CoapIntegrationRunner
```

The original Phase 13 cases remain the first 13 entries of `mode=full`. All 13 are still present and pass:

| # | Original case | Result |
|---|---|---|
| 1 | `synthetic_post_events_rset` | PASS |
| 2 | `empty_payload_post_events` | PASS |
| 3 | `arbitrary_payload_post_events` | PASS |
| 4 | `unknown_uri` | PASS |
| 5 | `get_events_method_not_allowed` | PASS |
| 6 | `immediate_unregistration` | PASS |
| 7 | `duplicate_requests` | PASS |
| 8 | `repeated_registration` | PASS (second native registration accepted; limitation documented) |
| 9 | `handler_exception_safe` | PASS |
| 10 | `empty_uri_request` | PASS |
| 11 | `raw_wire_captured_frame` | PASS |
| 12 | `malformed_datagrams_drop` | PASS |
| 13 | `shutdown_no_callback_after_close` | PASS |

Key baseline invariants from the final run:

```text
registration=OK ref=127888894675696
callbackThread=Thread-2 onMain=false options=1
unregistration=OK
raw request hex=4402000000003C2FB66576656E7473FF08F4CACD9307 len=22
RxSource.receiveData=0
TxSink response=6444000000003C2FFF2A thread=Thread-2
raw server unregistration=0
```

- `POST /events` reaches Kotlin with method `POST`, path `events`, and exact payload `08 F4 CA CD 93 07`.
- Native response is `64 44 00 00 00 00 3C 2F FF 2A` (ACK, TKL 4, 2.04 Changed, token `00003C2F`, body `2A`).
- Callback runs on the GG `RunLoop` thread (`Thread-2`), verified by stack frame `com.fitbit.goldengate.bindings.RunLoop.run`.
- Malformed datagrams are dropped without callback, response, or crash; the following valid frame dispatches exactly once.

## 3. Expanded Safe Suite — 28/28 PASS

Final instrumentation summary:

```text
summary passed=28 failed=0
INSTRUMENTATION_CODE: -1
```

Full condensed runner output from the final run:

```text
mode=full
nativeLibrary=2.1.0
loadLibrary(xp)=OK
GoldenGate.init=OK version=0.1.0-0-
  registration=OK ref=127888894675696
  callbackThread=Thread-2 onMain=false options=1
  unregistration=OK
PASS synthetic_post_events_rset (156ms)
PASS empty_payload_post_events (8ms)
PASS arbitrary_payload_post_events (8ms)
PASS unknown_uri (8ms)
PASS get_events_method_not_allowed (8ms)
PASS immediate_unregistration (9ms)
PASS duplicate_requests (9ms)
  native second registration resultCode=0 ref=127888894675120
PASS repeated_registration (8ms)
PASS handler_exception_safe (8ms)
PASS empty_uri_request (7ms)
  raw server registration=OK ref=127888894675696
  raw request hex=4402000000003C2FB66576656E7473FF08F4CACD9307 len=22
  RxSource.receiveData=0
  TxSink response=6444000000003C2FFF2A thread=Thread-2
  raw server unregistration=0
PASS raw_wire_captured_frame (24ms)
  raw server registration=OK ref=127888894675696
  malformed[empty] len=0 receiveData=0
  malformed[one_byte] len=1 receiveData=0
  malformed[bad_version] len=4 receiveData=0
  malformed[bad_tkl] len=4 receiveData=0
  malformed[truncated_option] len=6 receiveData=0
  raw server unregistration=0
PASS malformed_datagrams_drop (141ms)
PASS shutdown_no_callback_after_close (122ms)
  sanitizedFailures=1 phase=HANDLER_EXCEPTION exception=java.lang.RuntimeException originalRetained=true
PASS handler_runtime_exception_safe (11ms)
  sanitizedFailures=1 phase=HANDLER_EXCEPTION exception=java.lang.IllegalStateException originalRetained=true
PASS handler_illegal_state_exception_safe (9ms)
  sanitizedFailures=1 phase=RESPONSE_VALIDATION exception=java.lang.IllegalStateException originalRetained=true
PASS handler_invalid_response_safe (10ms)
  sanitizedFailures=1 phase=RESPONSE_VALIDATION exception=java.lang.IllegalStateException originalRetained=true
PASS handler_unsupported_body_safe (10ms)
  sanitizedFailures=1 phase=HANDLER_EXCEPTION exception=java.lang.RuntimeException originalRetained=true
PASS handler_empty_payload_exception_safe (11ms)
  sanitizedFailures=5 phase=HANDLER_EXCEPTION exception=java.lang.RuntimeException originalRetained=true
PASS handler_repeated_failures_recovery (19ms)
  lifecycle=CREATED -> ATTACHED -> REGISTERED -> UNREGISTERED -> DETACHED -> CLOSED
PASS lifecycle_unregister_detach_close (194ms)
  closeWhilePending sendOutcome=response=2.4
PASS lifecycle_close_while_callback_pending (278ms)
PASS lifecycle_callback_after_unregister (64ms)
  duplicateUnregister second=false third=false state=CLOSED
PASS lifecycle_duplicate_unregister (8ms)
  duplicateDetach lifecycleSecond=false productionSecond=noop state=CLOSED
PASS lifecycle_duplicate_detach (4ms)
  duplicateClose directSecond=noop lifecycleSecond=false state=CLOSED
PASS lifecycle_duplicate_close (10ms)
  productionCloseAutoDetach=true pointerCleared=true
PASS lifecycle_production_close_detaches (116ms)
  gcRegisteredRetained=true clearedAfterUnregister=true
PASS lifecycle_gc_registered_handler (205ms)
  repeatedCreateDestroyCycles=10
PASS lifecycle_repeated_create_destroy_cycles (40ms)
summary passed=28 failed=0
```

### 3.1 Phase 14 exception-boundary cases (15 total including original handler_exception_safe)

| Case | Result |
|---|---|
| `handler_exception_safe` | PASS — 5.00; process survives |
| `handler_runtime_exception_safe` | PASS — 5.00; sanitized diagnostic; recovery request 2.04 |
| `handler_illegal_state_exception_safe` | PASS — 5.00; sanitized diagnostic; recovery request 2.04 |
| `handler_invalid_response_safe` | PASS — throwing response getters caught; 5.00; recovery request 2.04 |
| `handler_unsupported_body_safe` | PASS — unsupported `InputStreamOutgoingBody` caught; 5.00; recovery request 2.04 |
| `handler_empty_payload_exception_safe` | PASS — empty payload preserved, 5.00, recovery payload exact |
| `handler_repeated_failures_recovery` | PASS — 5 failures all 5.00; endpoint remains healthy |

### 3.2 Phase 14 lifecycle cases

| Case | Result |
|---|---|
| `lifecycle_unregister_detach_close` | PASS — state history and post-unregister 4.04 verified |
| `lifecycle_close_while_callback_pending` | PASS — pending request returned 2.04; no callback after close |
| `lifecycle_callback_after_unregister` | PASS — post-unregister 4.04; no callback |
| `lifecycle_duplicate_unregister` | PASS — duplicate calls are no-ops |
| `lifecycle_duplicate_detach` | PASS — duplicate lifecycle/production detach safe |
| `lifecycle_duplicate_close` | PASS — duplicate production/lifecycle close safe |
| `lifecycle_production_close_detaches` | PASS — production close auto-detaches; pointer cleared |
| `lifecycle_gc_registered_handler` | PASS — retained while registered; WeakReference cleared after unregister |
| `lifecycle_repeated_create_destroy_cycles` | PASS — 10 cycles, exact payload, no callback after close |

### 3.3 Sanitized logging check

After the safe suite, logcat contained only the fixed diagnostic lines, for example:

```text
W/BlueBitCoapTest: CoAP handler failure phase=HANDLER_EXCEPTION handler=bluebit.coaptest.IntegrationResourceHandler exception=java.lang.RuntimeException; returning 5.00
W/BlueBitCoapTest: CoAP handler failure phase=RESPONSE_VALIDATION handler=bluebit.coaptest.IntegrationResourceHandler exception=java.lang.IllegalStateException; returning 5.00
```

`grep -E "SENSITIVE_TEST_PAYLOAD|synthetic runtime failure|synthetic handler exception"` on logcat returned no matches during the safe suite. No stack traces or payload bytes were emitted by the safe boundary.

## 4. Isolated Negative Reproductions

These intentionally crash the process and were run as separate instrumentation invocations after the final source edit.

### 4.1 Raw handler exception (`mode=exception-raw`)

```text
INSTRUMENTATION_RESULT: shortMsg=Process crashed.
INSTRUMENTATION_CODE: 0
W/System.err(10723): java.lang.IllegalStateException: synthetic handler exception (test-only)
W/System.err(10723): 	at com.fitbit.goldengate.bindings.coap.handler.ResourceHandlerInvoker.invoke(TestResourceHandlerInvoker.kt:128)
F/bluebit.app(10723): java_vm_ext.cc:620] JNI DETECTED ERROR IN APPLICATION: can't call boolean com.fitbit.goldengate.bindings.coap.data.OutgoingResponse.getAutogenerateBlockwiseConfig() on null object
F/libc    (10723): Fatal signal 6 (SIGABRT), code -1 (SI_QUEUE) in tid 10738 (Thread-2), pid 10723 (bluebit.app)
```

This is the known native null-response contract failure, designed to be bypassed by the safe Kotlin boundary.

### 4.2 Peer-first close (`mode=close-unsafe`)

```text
INSTRUMENTATION_RESULT: shortMsg=Process crashed.
INSTRUMENTATION_CODE: 0
I/BlueBitGG_CoapEndpoint(10775): CoapEndpoint destroyed
D/GoldenGate(10775): 2106.076 [gg.xp.types][GG_GenericInterfaceTrapHandler] FATAL: interface trap called for object at 0x7451e4233540
F/libc    (10775): Fatal signal 6 (SIGABRT), code -1 (SI_QUEUE) in tid 10790 (Thread-2), pid 10775 (bluebit.app)
```

This is the remaining peer-first teardown hazard; production close now detaches its own attachment, but ordering must still close the attached endpoint before its peer.

## 5. Verified vs Not Verified

**Verified on emulator:**

- Shipped ARM64 `libxp.so` loads via `libndk_translation.so`; `GoldenGate.init()` succeeds.
- Actual native CoAP parsing, request dispatch, JNI `ResourceHandlerInvoker` invocation, Kotlin handler receipt, response encoding, client response delivery, raw RX/TX frame path, malformed datagram dropping, registration/unregistration, exception containment, and ordered lifecycle teardown.
- Callback thread is the GG `RunLoop` thread, not Android main or instrumentation thread.
- All 13 Phase 13 regression cases and all 15 Phase 14 additional cases pass (`28/28`).

**Not verified / not claimed:**

- Physical Fitbit Inspire 3 compatibility, BLE/GATT transport, DTLS, pairing, authentication, or firmware behavior.
- Production resource-handler API, production `ResourceHandlerInvoker`, duplicate-path guard, group-filter semantics, or RxJava/IncomingBody binding parity.
- Blockwise inbound handler behavior (`forceNonBlockwise(true)` and `autogenerateBlockwiseConfig=false` were used).
- Any unsolicited `/events` event handling in the production Android session.
