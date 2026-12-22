# BlueBit Phase 12 — Emulator CoAP Integration Failures

**Date:** 2026-12-21  
**Scope:** Failures and binding/lifecycle gaps observed during the emulator-only Phase 12 synthetic inbound CoAP integration test. No physical Inspire 3 was used; no production Kotlin/native code was changed; no commit/push was made. This file exists because the integration work uncovered real production-ranked failures and binding gaps, even though the safe emulator suite passed 13/13.

## 1. Failure Summary

| ID | Failure | Severity for production | Status in Phase 12 |
|---|---|---|---|
| F1 | Raw Kotlin handler exception aborts the app process instead of returning a CoAP error | High | Reproduced (`exception-raw`); test-only safe wrapper passes |
| F2 | `CoapEndpoint.close()` on attached endpoints aborts the process because it does not detach first | High | Reproduced (`close-unsafe`); test harness detaches before close |
| F3 | Production server-side binding classes/invoker and public lifecycle API are missing | High blocker | Worked around in test-only source set; production not changed |
| F4 | Duplicate native handler registration is accepted; no production duplicate guard exists | Medium | Observed in `repeated_registration`; production map/API absent |
| F5 | Group-filter enum/init mismatch and Rx/IncomingBody contract mismatch remain in production bindings | Medium | Not exercised as pass criteria; documented for future production work |

## 2. F1 — Raw Handler Exception Aborts the Process

### Reproduction

```bash
adb="$LOCALAPPDATA/Android/Sdk/platform-tools/adb.exe"
"$adb" shell am instrument -w -e mode exception-raw bluebit.app.test/bluebit.coaptest.CoapIntegrationRunner
```

Result:

```text
INSTRUMENTATION_RESULT: shortMsg=Process crashed.
INSTRUMENTATION_CODE: 0
```

Relevant logcat evidence:

```text
W/System.err(...): java.lang.IllegalStateException: synthetic handler exception (test-only)
W/System.err(...):   at com.fitbit.goldengate.bindings.coap.handler.ResourceHandlerInvoker.invoke(TestResourceHandlerInvoker.kt:54)
...
F/bluebit.app(...): java_vm_ext.cc:620] JNI DETECTED ERROR IN APPLICATION: can't call boolean com.fitbit.goldengate.bindings.coap.data.OutgoingResponse.getAutogenerateBlockwiseConfig() on null object
F/bluebit.app(...): java_vm_ext.cc:620]     in call to CallBooleanMethodA
F/bluebit.app(...): java_vm_ext.cc:620]     from int com.fitbit.goldengate.bindings.RunLoop.startLoopJNI(java.lang.Class)
F/libc(...): Fatal signal 6 (SIGABRT), code -1 (SI_QUEUE) in tid ... (Thread-2), pid ... (bluebit.app)
F/DEBUG(...): Abort message: 'JNI DETECTED ERROR IN APPLICATION: can't call boolean com.fitbit.goldengate.bindings.coap.data.OutgoingResponse.getAutogenerateBlockwiseConfig() on null object
```

### Root cause

In `exception-raw` mode, the test handler throws and the test-only `ResourceHandlerInvoker.invoke` deliberately rethrows (mirroring upstream behavior without a safety wrapper). The JNI `CallObjectMethod` for `ResourceHandlerInvoker.invoke` returns null after logging/clearing the Java exception. Native dispatch then calls `OutgoingResponse.getAutogenerateBlockwiseConfig()` on the null response object. ART's CheckJNI rejects that call and aborts with `SIGABRT` on the GG Loop thread (`Thread-2`).

This matches the Phase 11 warning that the handler-exception path was unknown and that source has `GG_ASSERT(outgoing_response_object)` after the JNI invoke.

### Impact

Any production handler that throws (or whose Rx chain throws in `blockingGet()`) can crash the entire app process on an inbound CoAP request. It does not produce a 5.00 CoAP error response safely.

### Phase 12 workaround (test-only)

`TestResourceHandlerInvoker.kt` has `EmulatorInvokerConfig.catchHandlerExceptions` enabled by default for the safe suite. It catches `Throwable` from handler dispatch and returns a deterministic `ResponseCode.internalServerError` (5.00) `OutgoingResponse`. The safe case `handler_exception_safe` confirms the client receives 5.00 and the process survives. This proves the workaround pattern; it is **not** a production fix.

### Required production fix (not made in Phase 12)

- Production `ResourceHandlerInvoker.invoke` must catch all handler/observer exceptions and always return a non-null `OutgoingResponse` (5.00 or appropriate deterministic error), or JNI must null-check the returned `OutgoingResponse` before reading getters and synthesize a safe error response.
- Production handler implementation must also never block or throw on the GG Loop thread; keep the existing Phase 11 design constraint.

## 3. F2 — Closing Attached Endpoints Without Detach Aborts the Process

### Reproduction

```bash
adb="$LOCALAPPDATA/Android/Sdk/platform-tools/adb.exe"
"$adb" shell am instrument -w -e mode close-unsafe bluebit.app.test/bluebit.coaptest.CoapIntegrationRunner
```

Result:

```text
INSTRUMENTATION_RESULT: shortMsg=Process crashed.
INSTRUMENTATION_CODE: 0
```

Relevant logcat evidence:

```text
I/BlueBitGG_CoapEndpoint(...): CoapEndpoint destroyed
D/GoldenGate(...): [gg.xp.types][GG_GenericInterfaceTrapHandler] FATAL: interface trap called for object at 0x...
F/libc(...): Fatal signal 6 (SIGABRT), code -1 (SI_QUEUE) in tid ... (Thread-2), pid ... (bluebit.app)
W/ActivityManager(...): Crash of app bluebit.app running instrumentation ...
```

(During the initial harness run, the same abort occurred when the test closed the server endpoint first and then the still-attached client endpoint; the crash log showed both `onFree` callbacks followed by the interface trap.)

### Root cause

Production `CoapEndpoint.close()` (`BlueBitApp/app/src/androidMain/kotlin/com/fitbit/goldengate/bindings/coap/CoapEndpoint.kt:135-144`) calls native `destroy(thisPointerWrapper)` without calling the existing `detach()` method (`CoapEndpoint.kt:92-102`).

When endpoint A is attached to endpoint B, the native attach operation wires both directions via `GG_DataSource_SetDataSink`. Destroying one endpoint frees its native `GG_DataSource`/`GG_DataSink` interfaces while the peer's `connection_source`/`connection_sink` still references the freed object. When the peer is later destroyed, native `GG_CoapEndpoint_Destroy` calls `GG_DataSource_SetDataSink(self->connection_source, NULL)` (or listener cleanup) on the freed interface, whose trap vtable invokes `GG_GenericInterfaceTrapHandler` and `abort()`.

### Impact

Any production code path that attaches an endpoint to a transport/peer and later closes it without explicitly detaching first can abort the process on the GG Loop thread. This is a lifecycle readiness blocker for production use.

### Phase 12 workaround (test-only)

`CoapIntegrationRunner.withLinkedEndpoints` and `testShutdownNoCallback` call `client.detach()` while both endpoints are still alive, then close the endpoints. The safe case `shutdown_no_callback_after_close` passes with no callback-after-close and no crash. The test-only `close-unsafe` mode deliberately omits detach to reproduce the failure.

### Required production fix (not made in Phase 12)

- Production `CoapEndpoint.close()` must detach before destroying when `dataSinkDataSource != null` (or native destroy must safely clear peer references). Ensure close is idempotent and does not call `detach()` with a destroyed peer pointer.

## 4. F3 — Production Server Binding Classes and Registration API Are Missing

### Observed gap

Native `libxp.so` inbound dispatch requires exact JNI-visible classes and descriptors:

```text
com.fitbit.goldengate.bindings.coap.handler.ResourceHandlerInvoker
  <init>(Lcom/fitbit/goldengate/bindings/coap/handler/ResourceHandler;)V
  invoke(Lcom/fitbit/goldengate/bindings/coap/data/RawRequestMessage;)
      Lcom/fitbit/goldengate/bindings/coap/data/OutgoingResponse;

com.fitbit.goldengate.bindings.coap.data.RawRequestMessage
com.fitbit.goldengate.bindings.coap.data.OutgoingResponse
```

Current production state:

- `BlueBitApp/app/src/androidMain/kotlin/com/fitbit/goldengate/bindings/coap/handler/ResourceHandler.kt:3` is only `interface ResourceHandler` (no methods).
- Production does not contain `ResourceHandlerInvoker`, `RawRequestMessage`, `OutgoingResponse`, `OutgoingResponseBuilder`, or `IncomingRequest`.
- `CoapEndpoint.kt:54,61` declares `addResourceHandler` / `removeResourceHandler` as `private external`; there is no public registration API, no `resourceHandlerMap`, no duplicate guard, and no cleanup of registered handlers in `close()`.

Without test-only classes, native `FindClass`/`GetMethodID` for the inbound server path cannot invoke a Kotlin handler. The safe suite proves the exact test-only shims work (native class loader found them from the test APK), but production cannot use this path until the binding parity work from Phase 11 is implemented.

### Phase 12 workaround (test-only)

- Added `TestResourceHandlerInvoker.kt` and `TestServerMessages.kt` under `androidInstrumentedTest`.
- Added test-only `IntegrationResourceHandler` implementing `EmulatorResourceHandler` with upstream-shaped `onGet/onPost/onPut/onDelete` methods.
- Invoked production private `addResourceHandler` / `removeResourceHandler` / `asDataSource` / `asDataSink` by reflection.
- Test-only `RawInjectLink` connects production `RxSource`/`TxSink` for raw frame injection.

### Required production work (not made in Phase 12)

- Port/implement production server bindings with exact JNI descriptors.
- Add public `CoapEndpoint` handler registration/removal API with synchronized map, duplicate guard, and explicit unregister-before-destroy.
- Reconcile `ResourceHandler` contract, `IncomingRequest`, `IncomingBody`, and RxJava version choices before production use.

## 5. F4 — Duplicate Registration Accepted by Native/Reflection Path

### Observation

`repeated_registration` case output from the final safe run:

```text
native second registration resultCode=0 ref=127888894666912
```

Two `addResourceHandler` calls for the same `events` path both returned success with nonzero native references. Native first-match dispatch invoked only the first handler; both references unregistered with result `0`.

### Root cause / impact

The production BlueBit `CoapEndpoint` lacks upstream's `resourceHandlerMap` and public duplicate-path guard (Phase 11 audit). The test harness calls the private native method by reflection, so it bypasses any Kotlin guard that upstream would have applied. Native `GG_CoapEndpoint_RegisterRequestHandler` accepts a second handler node for the same path; first match wins.

This is not a crash, but it is a binding/lifecycle mismatch: a future production API must reject duplicate paths (or define replacement semantics) and maintain a map so unregistration removes the correct native reference. The test-only harness cleans up both references explicitly.

## 6. F5 — Binding Parity Mismatches Remaining in Production

These were not used as pass criteria for native dispatch, but remain production readiness gaps from Phase 11:

1. **Group filter enum/init mismatch**
   - Production `CoapGroupRequestFilterMode.kt:3-7`: `NONE(0)`, `GROUP_1(1)`, `ALL(2)`.
   - Production `CoapGroupRequestFilter.kt:24` initializes group to `NONE` (0).
   - Upstream/official contract: `GROUP_0(0)` through `GROUP_4(4)`, filter initialized to `GROUP_1(1)`, handler default group 0; official `events` uses group 1 (`eventsSecure` group 0).
   - Phase 12 test registers handlers with group `1` and passes because native filter group 0 passes all handlers. This does not validate production group semantics.

2. **RxJava/IncomingBody contract mismatch**
   - Production `IncomingBody.asData(): ByteArray` (`IncomingBody.kt:3-5`).
   - Upstream binding uses RxJava2 `Single<Data>`; BlueBit androidMain has RxJava3 (`io.reactivex.rxjava3`).
   - The test-only invoker bypasses `IncomingRequest`/`IncomingBody`/`Single`; production integration needs an explicit compatibility choice and matching JNI-visible interfaces.

3. **Blockwise handler path not exercised**
   - Test requests use `forceNonBlockwise(true)` and test response builder `autogenerateBlockwiseConfig=false`.
   - Phase 11 noted blockwise GET `block_source` global-ref cleanup caveat in `jni_gg_coap_server_block.cpp`; leave disabled for observation-only first integration unless separately audited.

4. **Production handler cleanup**
   - Native `removeResourceHandler` deletes the global handler reference; `GG_CoapEndpoint_Destroy` frees handler nodes without JNI wrapper cleanup. Production `close()` must explicitly unregister every registered handler before destroy to avoid global-ref/leak issues. Test harness unregisters explicitly before detach/close.

## 7. Non-Failures Confirmed in the Safe Suite

The following were explicitly tested and passed in the safe suite (see `EMULATOR_COAP_INTEGRATION_RESULTS.md`):

- Malformed datagrams (empty, short, bad version, bad TKL, truncated option) are dropped with no callback, no response/RST, and no crash.
- A valid captured frame after malformed datagrams still dispatches exactly once.
- Empty payload, arbitrary binary payload (`00 01 7F 80 FF`), and RSET test payload (`08 F4 CA CD 93 07`) are preserved byte-for-byte through native JNI dispatch.
- Native 4.04 for unknown URI / unregistered path, handler 4.05 for GET, deterministic 2.04 for POST, and 5.00 through the safe exception wrapper all behave as expected.
- Explicit unregister → detach → close causes no callback-after-close and no crash.
- Native callback thread is the GG `RunLoop` thread, not the Android main thread or instrumentation test thread.

**Actions taken:** none of F1–F5 were fixed in production code during Phase 12, per the constraint that testing must not modify production Kotlin/native behavior. All observations above are from the shipped `libxp.so` on the emulator, not a physical Inspire 3.
