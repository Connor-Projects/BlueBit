# BlueBit Phase 12 — Emulator CoAP Integration Results

**Date:** 2026-12-21  
**Scope:** Emulator-only synthetic inbound CoAP integration using the shipped `libxp.so` and the actual native request-dispatch path. No physical Inspire 3 was connected or modified. `/events` is a synthetic test URI only; the 6-byte payload `08 f4 ca cd 93 07` is used strictly as test data. No production Kotlin/native code was changed; no commit/push was made.

## 1. Verdict

**PASS — emulator-only native dispatch integration: 13/13 safe-suite cases passed.**

- Native `libxp.so` loaded and ran on `emulator-5554` through the emulator's ARM64 native bridge.
- Two real production `CoapEndpoint` objects exchanged a synthetic POST `/events`; the native parser, endpoint dispatcher, JNI `ResourceHandlerInvoker`, Kotlin test handler, response builder, and client response all worked end-to-end.
- An exact captured 22-byte CoAP frame was injected through production `RxSource` and dispatched to the Kotlin handler; the native response frame was captured through production `TxSink`.
- Malformed datagrams returned safely (dropped by native parser, no handler callback, no response/RST, no crash); a valid frame afterward still dispatched exactly once.
- **Failures found and documented separately in `EMULATOR_COAP_FAILURES.md`:** raw handler exception aborts the process; production `CoapEndpoint.close()` after `attach()` without `detach()` aborts the process; production server binding classes and lifecycle API are missing; duplicate native registration is accepted; filter enum and Rx/IncomingBody contracts are mismatched.

## 2. Environment and Final Verification Command

| Item | Value |
|---|---|
| Device | `emulator-5554` (AVD `Pixel_10_Pro_XL`, x86_64 API 37 image, ARM native bridge) |
| App package | `bluebit.app` |
| Installed ABI | `primaryCpuAbi=arm64-v8a` via `adb install -r --abi arm64-v8a` |
| Installed native lib | `lib/arm64/libxp.so` (426,528 bytes; SHA-256 `e7314a58127c1da8fec7d586f46e0f293d5ff5faff85038149bbf7f780528620`) |
| Test package | `bluebit.app.test` |
| Runner | `bluebit.coaptest.CoapIntegrationRunner` |
| Java VM version reported by test | `2.1.0` |
| GoldenGate version reported via JNI | `0.1.0-0-` |

Final build/install/test command sequence:

```bash
cd BlueBitApp
./gradlew.bat :app:assembleDebug :app:assembleDebugAndroidTest --console=plain

adb="$LOCALAPPDATA/Android/Sdk/platform-tools/adb.exe"
"$adb" install -r --abi arm64-v8a app/build/outputs/apk/debug/app-debug.apk
"$adb" install -r --abi arm64-v8a app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
"$adb" shell am instrument -w -e mode full bluebit.app.test/bluebit.coaptest.CoapIntegrationRunner
```

Gradle result: `BUILD SUCCESSFUL in 2s` (68 tasks, 67 up-to-date).  
Install result: both installs `Success`; package dump showed `primaryCpuAbi=arm64-v8a`, `secondaryCpuAbi=null`.  
Instrumentation result: `summary passed=13 failed=0`; `INSTRUMENTATION_CODE: -1` (`Activity.RESULT_OK` from the test-only runner).

## 3. Safe Suite Results (13/13 PASS)

Exact condensed instrumentation output from the final run (pointer values vary by process):

```text
mode=full
nativeLibrary=2.1.0
loadLibrary(xp)=OK
GoldenGate.init=OK version=0.1.0-0-
  registration=OK ref=127888894684048
  callbackThread=Thread-2 onMain=false options=1
  unregistration=OK
PASS synthetic_post_events_rset (151ms)
PASS empty_payload_post_events (9ms)
PASS arbitrary_payload_post_events (8ms)
PASS unknown_uri (10ms)
PASS get_events_method_not_allowed (9ms)
PASS immediate_unregistration (8ms)
PASS duplicate_requests (10ms)
  native second registration resultCode=0 ref=127888894666912
PASS repeated_registration (8ms)
PASS handler_exception_safe (8ms)
PASS empty_uri_request (7ms)
  raw server registration=OK ref=127888894679872
  raw request hex=4402000000003C2FB66576656E7473FF08F4CACD9307 len=22
  RxSource.receiveData=0
  TxSink response=6444000000003C2FFF2A thread=Thread-2
  raw server unregistration=0
PASS raw_wire_captured_frame (13ms)
  raw server registration=OK ref=127888894679872
  malformed[empty] len=0 receiveData=0
  malformed[one_byte] len=1 receiveData=0
  malformed[bad_version] len=4 receiveData=0
  malformed[bad_tkl] len=4 receiveData=0
  malformed[truncated_option] len=6 receiveData=0
  raw server unregistration=0
PASS malformed_datagrams_drop (115ms)
PASS shutdown_no_callback_after_close (111ms)
summary passed=13 failed=0
```

### Per-case verification

| Case | Result | Evidence / assertions |
|---|---|---|
| `synthetic_post_events_rset` | PASS | Client `CoapEndpoint` attached to server `CoapEndpoint`; handler registered for `events` with `resultCode=0`, nonzero native reference. POST `/events` with `08 F4 CA CD 93 07` returned 2.04 Changed with response body `2A`. Handler recorded `Method.POST`, path `events`, payload length 6, exact payload bytes, one option. Callback ran on `Thread-2`, not the Android main thread, not the instrumentation test thread; `Thread.getAllStackTraces()` confirmed the callback thread's stack contains `com.fitbit.goldengate.bindings.RunLoop.run`. Unregistration returned `0`; a subsequent POST returned native 4.04 NotFound and handler record count remained 1. |
| `empty_payload_post_events` | PASS | POST `/events` with empty `ByteArray(0)` returned 2.04; handler recorded payload length 0 and empty payload; unregister returned 0. |
| `arbitrary_payload_post_events` | PASS | POST `/events` with arbitrary bytes `00 01 7F 80 FF` returned 2.04; handler recorded the same 5 bytes unchanged; unregister returned 0. |
| `unknown_uri` | PASS | Registered handler for `events`; POST `/unknown/path` returned 4.04 NotFound; handler not invoked; unregister returned 0. |
| `get_events_method_not_allowed` | PASS | GET `/events` invoked the handler with `Method.GET` preserved; deterministic handler response 4.05 Method Not Allowed returned; unregister returned 0. |
| `immediate_unregistration` | PASS | Register handler for `events`, immediately remove it (`0`), then POST `/events` → 4.04 NotFound, zero handler callbacks. |
| `duplicate_requests` | PASS | Two identical POST `/events` requests each returned 2.04 and produced two handler records with preserved payload bytes. |
| `repeated_registration` | PASS (with gap) | Second native registration for the same path returned `resultCode=0` with a nonzero reference. Native first-match dispatch invoked the first handler only; both native references unregistered with `0`. This exposes the missing production duplicate-path guard; see `EMULATOR_COAP_FAILURES.md` F4. |
| `handler_exception_safe` | PASS | Handler throws `IllegalStateException`; test-only invoker catches it (`caughtExceptions` incremented) and returns 5.00 Internal Server Error; client received 5.00; unregister returned 0; process stayed alive. Distinct from raw exception failure F1 below. |
| `empty_uri_request` | PASS | POST with empty path (zero options) returned 4.04 NotFound; handler not invoked; unregister returned 0. |
| `raw_wire_captured_frame` | PASS | Exact 22-byte captured CoAP frame `4402000000003C2FB66576656E7473FF08F4CACD9307` injected through production `RxSource.receiveData` (returned 0); handler received POST /events with exact payload `08F4CACD9307`; native response captured by production `TxSink` was `6444000000003C2FFF2A` (ACK, TKL 4, 2.04 Changed, MID `0000`, token `00003C2F`, payload marker `FF`, body `2A`). Callback thread was the GG `RunLoop` thread (`Thread-2`); unregister returned 0. |
| `malformed_datagrams_drop` | PASS | Injected empty, 1-byte `40`, bad-version `00 02 00 00`, bad-TKL `4F 02 00 00`, and truncated-option `40 02 00 00 B6 65` datagrams; every `RxSource.receiveData` returned 0. Native logged `invalid datagram received` warnings and dropped them; no handler callback, no response frame, no crash. A valid captured frame afterward dispatched exactly once and produced exactly one response. |
| `shutdown_no_callback_after_close` | PASS | Successful pre-shutdown request, unregister returned 0, explicit `client.detach()`, `server.close()`, `client.close()`, 100 ms wait; no additional handler callback, no crash/deadlock. The explicit detach is required because production `close()` alone is unsafe; see F2. |

## 4. Raw-Wire and Malformed Evidence Details

### Exact captured request frame

`RAW_CAPTURED_FRAME` (22 bytes, frame 10 from `prototype_analysis/offline_poc/test_offline_poc.py`):

```text
44 02 00 00 00 00 3C 2F B6 65 76 65 6E 74 73 FF 08 F4 CA CD 93 07
```

- CoAP header: `44` → version 1, CON, TKL 4; `02` → POST; MID `0000`; token `00003C2F`.
- URI-Path option: `B6` → delta 11, length 6; value `events`.
- Payload marker `FF`; payload `08 F4 CA CD 93 07`.

The frame was delivered through production `RxSource.receiveData` and handled by the real native server endpoint/JNI path, not a mock or direct handler call.

### Native response frame

`TxSink` captured:

```text
64 44 00 00 00 00 3C 2F FF 2A
```

- `64` → version 1, ACK, TKL 4; `44` → 2.04 Changed; MID `0000`; token `00003C2F`; payload marker `FF`; body `2A`.

### Malformed datagrams

Native logs observed during the malformed case included:

```text
[gg.xp.coap.message][GG_CoapMessage_CreateFromDatagram] WARNING: datagram too short
[gg.xp.coap.endpoint][GG_CoapEndpoint_PutData] WARNING: invalid datagram received (-10010)
[gg.xp.coap.message][GG_CoapMessage_CreateFromDatagram] WARNING: unsupported CoAP version 0
[gg.xp.coap.endpoint][GG_CoapEndpoint_PutData] WARNING: invalid datagram received (-10300)
[gg.xp.coap.message][GG_CoapMessage_CreateFromDatagram] WARNING: token length too large
[gg.xp.coap.message][GG_CoapMessage_CreateFromDatagram] WARNING: not enough data (value) data_size=1 option_length=6
```

No RST/response was generated and the subsequent valid frame still dispatched once.

## 5. Failure-Mode Results (Separate Runs)

These modes intentionally reproduce failures; details and root-cause analysis are in `EMULATOR_COAP_FAILURES.md`.

| Mode | Command | Observed result |
|---|---|---|
| Raw handler exception | `am instrument -w -e mode exception-raw bluebit.app.test/bluebit.coaptest.CoapIntegrationRunner` | `INSTRUMENTATION_RESULT: shortMsg=Process crashed.`, `INSTRUMENTATION_CODE: 0`. Log: `W/System.err java.lang.IllegalStateException: synthetic handler exception`, stack through `ResourceHandlerInvoker.invoke`; then `JNI DETECTED ERROR IN APPLICATION: can't call boolean com.fitbit.goldengate.bindings.coap.data.OutgoingResponse.getAutogenerateBlockwiseConfig() on null object`; `Fatal signal 6 (SIGABRT) ... Thread-2`. |
| Close attached endpoints without detach | `am instrument -w -e mode close-unsafe bluebit.app.test/bluebit.coaptest.CoapIntegrationRunner` | `INSTRUMENTATION_RESULT: shortMsg=Process crashed.`, `INSTRUMENTATION_CODE: 0`. Log: `CoapEndpoint destroyed`; `[gg.xp.types][GG_GenericInterfaceTrapHandler] FATAL: interface trap called for object at ...`; `Fatal signal 6 (SIGABRT) ... Thread-2`. |

## 6. Verified vs Not Verified

**Verified on the emulator:**

- Actual shipped ARM64 `libxp.so` load via `libndk_translation.so` and `GoldenGate.init()`/RunLoop startup.
- Actual native `CoapEndpoint` creation, connection, request parsing, path matching, request dispatch, filter chain, JNI handler invocation, response encoding, client response delivery, handler registration/unregistration, malformed-datagram drop, and exact raw frame round-trip.
- Exact JNI server binding class names/descriptors (`ResourceHandlerInvoker`, `RawRequestMessage`, `OutgoingResponse`).
- Handler callback thread is the GG `RunLoop` thread (verified by stack frame `com.fitbit.goldengate.bindings.RunLoop.run`, not main/test thread).
- Explicit-unregister plus explicit-detach plus close lifecycle is crash-free in the safe suite.

**Not verified / not claimed:**

- Physical Inspire 3 hardware compatibility or firmware behavior.
- BLE/GATT transport, pairing, authentication, DTLS, or production connection ownership.
- A production `ResourceHandler` contract (production `ResourceHandler` is empty; test-only adapter is used).
- Payload semantic decoding; the RSET capture payload is treated strictly as opaque test bytes.
- Production-safe handler exception handling or production-safe attached-endpoint `close()` without `detach()`.
- Blockwise inbound handler behavior (`forceNonBlockwise(true)` and `autogenerateBlockwiseConfig=false` were used).
- Production duplicate-registration guard, filter enum reconciliation, or Rx/IncomingBody contract choice.
