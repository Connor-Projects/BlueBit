# BlueBit Phase 14 — Implementation Report

**Date:** 2026-12-21  
**Scope:** Native CoAP handler exception and lifecycle hardening, implemented and verified in the isolated Android instrumentation test source set, plus one production lifecycle defect fix in `CoapEndpoint.close()`. No physical Inspire 3 was connected; no pairing, authentication, DTLS, BLE/GATT-ownership, event-subscription, or native library change was made; no commit or push was performed.

## 1. Summary

Phase 14 resolves the two hazards reproduced in Phase 13 at the boundary available in this repository:

1. **Raw handler exception crash** — fixed at the Kotlin JNI boundary (`ResourceHandlerInvoker`) by catching `Throwable`, validating the returned response, recording sanitized diagnostics, and returning a fresh deterministic 5.00 response. The shipped native library itself still has no null-response recovery; bypassing the wrapper reproduces the crash in an isolated mode.
2. **Attached endpoint close crash** — production `CoapEndpoint.close()` now detaches before native `destroy()`, matching upstream GoldenGate ordering. The test-only lifecycle state machine additionally enforces unregister -> detach -> close and guards duplicate native calls.

The remaining limitations are documented: peer-first endpoint destruction is still unsafe, native destroy does not unregister handlers automatically, and production server-side binding classes/public registration API remain unimplemented.

## 2. Changes Made

### 2.1 Production code (one verified lifecycle defect fix)

File: `BlueBitApp/app/src/androidMain/kotlin/com/fitbit/goldengate/bindings/coap/CoapEndpoint.kt:135-149`

```kotlin
fun close() {
    isInitialized.set(false)
    detach()
    if (thisPointerWrapper != 0L) {
        destroy(thisPointerWrapper)
        thisPointerWrapper = 0
        Log.i(TAG, "CoapEndpoint destroyed")
    }
    requestFilter.close()
    schedulerExecutor.shutdown()
}
```

Why this production change was necessary and cannot be test-only:

- Phase 12/13 reproduced a native abort when an attached endpoint was closed without `detach()` (`GG_GenericInterfaceTrapHandler` fatal). The crash is in the production `CoapEndpoint.close()` path, not in test code.
- Upstream GoldenGate `CoapEndpoint.close()` (`G:/Dev/fitbit-air-notification-bridge/platform/android/goldengate/GoldenGateBindings/src/main/kotlin/com/fitbit/goldengate/bindings/coap/CoapEndpoint.kt:188-197`) calls `detach()` before `destroy()`.
- A test-only workaround cannot protect any production caller. The change is the minimal ordering fix verified by `lifecycle_production_close_detaches`, `lifecycle_duplicate_close`, and the safe suite.
- No other production Kotlin or native code was changed. No production event endpoint was added.

### 2.2 Build configuration (test isolation)

File: `BlueBitApp/app/build.gradle.kts:92`

- Added `testInstrumentationRunner = "bluebit.coaptest.CoapIntegrationRunner"` from Phase 12/13; unchanged in Phase 14.
- Test-only classes and wiring remain under `BlueBitApp/app/src/androidInstrumentedTest/kotlin/`.

### 2.3 Test-only source set

| File | Purpose |
|---|---|
| `BlueBitApp/app/src/androidInstrumentedTest/kotlin/com/fitbit/goldengate/bindings/coap/handler/TestResourceHandlerInvoker.kt` | Exact JNI-required `ResourceHandlerInvoker`; catches handler exceptions and invalid responses; validates response code/body/options; emits sanitized diagnostics; returns deterministic 5.00 response; raw reproduction toggle |
| `BlueBitApp/app/src/androidInstrumentedTest/kotlin/com/fitbit/goldengate/bindings/coap/data/TestServerMessages.kt` | Test-only `RawRequestMessage`, `OutgoingResponse`, `OutgoingResponseBuilder` matching native JNI descriptors |
| `BlueBitApp/app/src/androidInstrumentedTest/kotlin/bluebit/coaptest/IntegrationResourceHandler.kt` | Records method/path/payload/thread; deterministic 2.04, 4.05, exception, invalid-response, and unsupported-body test modes |
| `BlueBitApp/app/src/androidInstrumentedTest/kotlin/bluebit/coaptest/EndpointLifecycle.kt` | Test-only six-state lifecycle guard; duplicate-call protection; mandatory unregister/detach/close ordering |
| `BlueBitApp/app/src/androidInstrumentedTest/kotlin/bluebit/coaptest/CoapIntegrationRunner.kt` | Custom instrumentation runner; 28-case safe suite; isolated `exception-raw` and `close-unsafe` reproduction modes |

No production `ResourceHandler`, `RawRequestMessage`, `OutgoingResponse`, or public registration API was added.

## 3. Exception Boundary Implementation

- `ResourceHandlerInvoker.invoke()` (`TestResourceHandlerInvoker.kt:120-141`) catches `Throwable` around handler dispatch.
- `validateResponse()` (`TestResourceHandlerInvoker.kt:147-165`) verifies:
  - non-null response,
  - non-null `getResponseCode()`,
  - body is `EmptyOutgoingBody` or `BytesArrayOutgoingBody` (the only body types native server serialization supports; `jni_gg_coap_common.cpp:79-108`),
  - non-null `getOptions()`.
- Invalid response construction is rejected inside Kotlin before native JNI getter calls can receive a null or unsupported object.
- The wrapper returns `OutgoingResponseBuilder().responseCode(ResponseCode.internalServerError).build()` (`TestResourceHandlerInvoker.kt:172-175`), a fresh non-null 5.00 response per failure. 5.00 support was verified through production `ResponseCode`, native response-code mapping (`jni_gg_coap_common.cpp:733-777`), and emulator client assertions.
- Diagnostics contain only phase, class name, exception type, sequence, and timestamp. They omit exception messages, stack traces, payload bytes, and native references; logcat checks confirmed the sensitive test marker did not appear.
- The test-only `EmulatorInvokerConfig.lastOriginalThrowable` keeps the original throwable in memory for assertions only, never passed to native.

## 4. Lifecycle Implementation

- Test-only `EndpointLifecycle` defines `CREATED -> ATTACHED -> REGISTERED -> UNREGISTERED -> DETACHED -> CLOSED` (and the unattached subset `CREATED -> REGISTERED -> UNREGISTERED -> CLOSED`).
- `unregister()` removes the stored native reference before calling native and never repeats a native call with a stale pointer.
- `detach()` refuses while handlers are registered and is idempotent.
- `close()` refuses while handlers are registered, requires attached endpoints to be detached first, and is idempotent.
- `cleanup()` performs ordered best-effort teardown in test finally blocks.
- Production `close()` now auto-detaches; the test suite verifies both explicit detach-first and auto-detach paths.
- Global ref behavior verified: registered handler stays alive through GC; `WeakReference` clears after unregister; native endpoint destroy frees handler nodes without JNI cleanup, so close-without-unregister remains unsupported.

## 5. Verification Run After Final Edit

Commands:

```bash
cd BlueBitApp
./gradlew.bat :app:assembleDebug :app:assembleDebugAndroidTest --console=plain
adb install -r --abi arm64-v8a app/build/outputs/apk/debug/app-debug.apk
adb install -r --abi arm64-v8a app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk

adb logcat -c
adb shell am instrument -w -e mode full \
  bluebit.app.test/bluebit.coaptest.CoapIntegrationRunner

adb logcat -c
adb shell am instrument -w -e mode exception-raw \
  bluebit.app.test/bluebit.coaptest.CoapIntegrationRunner

adb logcat -c
adb shell am instrument -w -e mode close-unsafe \
  bluebit.app.test/bluebit.coaptest.CoapIntegrationRunner
```

Results:

| Check | Result |
|---|---|
| Gradle build | `BUILD SUCCESSFUL in 4s` |
| App/test install | Both `Success`; `primaryCpuAbi=arm64-v8a` |
| Safe suite | `summary passed=28 failed=0`; `INSTRUMENTATION_CODE: -1` |
| Original 13 regression cases | All PASS within the 28-case suite |
| RSET raw frame | Request `4402000000003C2FB66576656E7473FF08F4CACD9307` -> response `6444000000003C2FFF2A`, handler Thread-2 |
| Exception-raw isolated mode | `Process crashed`; JNI null-object fatal at `getAutogenerateBlockwiseConfig()`, SIGABRT Thread-2 |
| Close-unsafe isolated mode | `Process crashed`; `GG_GenericInterfaceTrapHandler` fatal, SIGABRT Thread-2 |

Detailed outputs are in `PHASE14_EMULATOR_TEST_RESULTS.md`.

## 6. Production Integration Boundary

Still intentionally absent from production:

- No production `ResourceHandler` method contract implementation.
- No production `ResourceHandlerInvoker`, `RawRequestMessage`, `OutgoingResponse`, or `OutgoingResponseBuilder`.
- No public `CoapEndpoint` handler registration/removal API, duplicate-path guard, or handler map.
- No `/events` registration, event subscription, event decoding, or device operation.
- No change to the single-GATT-owner architecture, pairing, authentication, or DTLS.

Test-only classes satisfy the native JNI contract only because the instrumentation APK class loader is visible to the GG loop thread. They must not be treated as production bindings.

## 7. Outstanding Risks and Next Step

1. **Native null-response contract remains fatal** if a future Kotlin invoker bypasses the safe wrapper. Any production invoker must catch `Throwable` and always return a validated non-null response.
2. **Production server bindings are missing.** Implementing production support requires explicit approval and binding-parity work from Phase 11/12.
3. **Duplicate registration accepted natively**; production needs a synchronized path map and duplicate guard before exposing registration.
4. **Peer-first teardown remains unsafe.** Mandatory order is unregister -> detach attached endpoint -> close attached endpoint -> close peer. Production API should enforce this order rather than relying on callers.
5. **Close-without-unregister leaks handler global references** because `GG_CoapEndpoint_Destroy` does not invoke JNI handler cleanup. Production close must unregister all tracked handlers first.
6. **`close()` is not a native completion barrier**: `destroy()` is queued via `Loop_InvokeAsync`; callers must not reuse native pointers after close, and teardown must not be initiated from the GG RunLoop callback thread.
7. **Unreconciled binding mismatches remain**: group filter enum/init semantics (`NONE/GROUP_1/ALL` vs upstream `GROUP_0..GROUP_4`, initial group `NONE` vs upstream `GROUP_1`) and RxJava3 vs upstream RxJava2 `IncomingBody`/`IncomingRequest` contract.
8. **Blockwise inbound responses not exercised.**

Recommended next engineering step: obtain explicit approval for production server-binding parity and implement a production `ResourceHandlerInvoker` with the same exception/validation boundary, plus a synchronized handler map/public lifecycle API that enforces unregister-before-detach/close and duplicate-path rejection. Only after that should passive physical-device observation be considered; no physical Inspire 3 behavior is claimed by this phase.

## 8. Deliverables

- `PHASE14_EXCEPTION_FAILURE_ANALYSIS.md`
- `PHASE14_LIFECYCLE_HARDENING.md`
- `PHASE14_EMULATOR_TEST_RESULTS.md`
- `PHASE14_IMPLEMENTATION_REPORT.md`

No commit or push was performed.
