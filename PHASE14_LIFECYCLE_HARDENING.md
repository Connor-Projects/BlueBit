# BlueBit Phase 14 — CoAP Endpoint Lifecycle Hardening

**Date:** 2026-12-21  
**Scope:** Investigated and hardened the native-to-Kotlin CoAP resource-handler teardown path on the Android emulator. No physical Inspire 3 was connected; pairing, authentication, DTLS, BLE/GATT ownership, and production event subscriptions were not changed.

## 1. Verdict

- The native handler lifecycle requires an **explicitly ordered teardown**:
  1. unregister every registered handler,
  2. detach the attached endpoint,
  3. close the attached endpoint,
  4. close the peer endpoint (if it is still open).
- Production `CoapEndpoint.close()` was missing the detach step. It now calls `detach()` before native `destroy()` (`BlueBitApp/app/src/androidMain/kotlin/com/fitbit/goldengate/bindings/coap/CoapEndpoint.kt:135-149`). This removes the verified attached-endpoint close abort and matches upstream GoldenGate ordering.
- A remaining ordering hazard exists when the **peer** endpoint is destroyed before the attached endpoint. The test-only `mode=close-unsafe` reproduction intentionally triggers it and still aborts in `GG_GenericInterfaceTrapHandler`. The peer has no reverse ownership reference; teardown must close the attached endpoint first.
- Handler global references are owned by native `RequestHandler` records. Native `removeResourceHandler` deletes the JNI global reference; `GG_CoapEndpoint_Destroy` frees registered handler nodes without running JNI wrapper cleanup. **Close without prior unregister leaks the handler global reference.**
- The test-only `EndpointLifecycle` state machine enforces unregister-before-detach and detach-before-close, rejects duplicate native unregister/detach/close calls, and passes the full lifecycle suite.

## 2. Native Ownership and Teardown Trace

### 2.1 Registration

`G:/Dev/fitbit-air-notification-bridge/platform/android/goldengate/GoldenGateBindings/src/main/cpp/coap/jni_gg_coap_server.cpp:276-330`:

- Allocates `RequestHandler`.
- Takes a JNI global reference to the Kotlin handler:
  - `add_resource_args->response_handler = env->NewGlobalRef(_handler);` (`jni_gg_coap_server.cpp:309`).
- Copies the path into a native handler node via `GG_CoapEndpoint_RegisterRequestHandler()` at `xp/coap/gg_coap_endpoint.c:1459-1495` (the stored node owns copied path storage; the temporary `GetStringUTFChars` pointer is released after the synchronous registration call).
- Returns the native `RequestHandler*` as `handlerNativeReference` (`jni_gg_coap_server.cpp:256-263`).
- Native accepts duplicate registrations for the same path; linked-list first match wins (`gg_coap_endpoint.c:636-684`). No duplicate guard exists in production BlueBit.

### 2.2 Inbound callback

`GG_CoapEndpoint_PutData()` (`xp/coap/gg_coap_endpoint.c:914-955`) parses the datagram, classifies request vs response, and calls `GG_CoapEndpoint_OnRequest()` (`gg_coap_endpoint.c:597-805`) for requests. The JNI handler is invoked on the GoldenGate `RunLoop` thread (`Thread-2` in emulator runs); the Kotlin handler must return synchronously and native blocks the loop while it runs.

### 2.3 Unregistration

`removeResourceHandler` path:

- JNI entry: `jni_gg_coap_server.cpp:338-355`.
- `Loop_InvokeSync(CoapEndpoint_RemoveResourceHandler, ...)` calls `GG_CoapEndpoint_UnregisterRequestHandler()` (`xp/coap/gg_coap_endpoint.c:1500-1526`).
- On success, `CoapEndpoint_ResourceHandler_Cleanup()` deletes the JNI global reference (`jni_gg_coap_server.cpp:23-29`).
- If the handler is not found, native returns `GG_ERROR_NO_SUCH_ITEM` and does not free the passed pointer.
- Direct repeated unregister with the same stale native pointer would use a freed `RequestHandler*`; the caller must remove the stored reference after the first successful call.

### 2.4 Detach

`CoapEndpoint.detach()` (`CoapEndpoint.kt:92-102`) calls the JNI detach path (`jni_gg_coap_setup.cpp:63-74,151-173`). Native detach clears both sides:

```cpp
// jni_gg_coap_setup.cpp:67,70
GG_DataSource_SetDataSink(GG_CoapEndpoint_AsDataSource(args->endpoint), nullptr);
GG_DataSource_SetDataSink(args->source, nullptr);
```

`Loop_InvokeSync` (`jni_gg_coap_setup.cpp:168`) makes detach synchronous with the GG loop. The peer native interface must be alive during detach because both sides are dereferenced.

### 2.5 Close and destroy

`CoapEndpoint.close()` now performs:

```kotlin
// CoapEndpoint.kt:135-149
isInitialized.set(false)
detach()
if (thisPointerWrapper != 0L) {
    destroy(thisPointerWrapper)
    thisPointerWrapper = 0
}
requestFilter.close()
schedulerExecutor.shutdown()
```

- JNI `destroy()` schedules native destruction asynchronously: `Loop_InvokeAsync(CoapEndpoint_Destroy, endpoint_wrapper)` (`jni_gg_coap_setup.cpp:231-243`). It is not a synchronous completion barrier.
- Native `CoapEndpoint_Destroy()` (`jni_gg_coap_setup.cpp:88-101`) calls Kotlin `onFree()` (`CoapEndpoint.kt:69-72`, which clears the Java pointer) and then `GG_CoapEndpoint_Destroy()` (`xp/coap/gg_coap_endpoint.c:1179-1220`).
- `GG_CoapEndpoint_Destroy()` clears its own connection source/sink listeners and frees pending request contexts, handler nodes, and filter nodes. Registered handler nodes are freed at `gg_coap_endpoint.c:1204-1210` **without** calling `CoapEndpoint_ResourceHandler_Cleanup`; no `DeleteGlobalRef` occurs for handlers that were not explicitly unregistered.
- `GG_CoapEndpoint_Destroy()` does not notify a peer that still holds raw `GG_DataSource`/`GG_DataSink` interface pointers. Destroying the peer first leaves the attached endpoint's connection pointers dangling.

## 3. Required Safe Teardown Sequence

For an attached, handler-owning endpoint:

```text
CREATED
  -> attach(...)
ATTACHED
  -> addResourceHandler(...)
REGISTERED
  -> removeResourceHandler(reference)   // deletes native global ref
UNREGISTERED
  -> detach()                           // both endpoints must still be alive
DETACHED
  -> close()                            // production close also detaches defensively
CLOSED
```

For an endpoint that was never attached, the supported path is:

```text
CREATED -> REGISTERED -> UNREGISTERED -> CLOSED
```

For two attached endpoints, close the **attached endpoint** before its peer. The production `close()` change makes the first close self-detach; it does not make peer-first destruction safe.

## 4. Test-Only Lifecycle Guard

File: `BlueBitApp/app/src/androidInstrumentedTest/kotlin/bluebit/coaptest/EndpointLifecycle.kt`.

States (`EndpointLifecycle.kt:11-18`):

```text
CREATED, ATTACHED, REGISTERED, UNREGISTERED, DETACHED, CLOSED
```

Guards:

- `attach()` only from `CREATED`, and only once (`EndpointLifecycle.kt:49-55`).
- `register()` permitted in `CREATED`, `ATTACHED`, `REGISTERED`, or `UNREGISTERED`; rejects duplicate path while still registered (`EndpointLifecycle.kt:57-75`).
- `unregister()` returns `false` for unknown/already-removed paths and for states where no handler can exist; it never calls native with a stale reference (`EndpointLifecycle.kt:81-95`).
- `detach()` returns `false` on repeated calls and refuses to detach while handlers remain registered (`EndpointLifecycle.kt:98-107`).
- `close()` returns `false` on repeated calls, refuses to close with registered handlers, and requires an attached endpoint to be in `DETACHED` first (`EndpointLifecycle.kt:110-123`).
- `cleanup()` performs best-effort unregister -> detach -> close for test `finally` blocks (`EndpointLifecycle.kt:126-134`).

The state machine is test-only and does not replace native calls or production behavior.

## 5. Reproduction of Remaining Teardown Hazards

### 5.1 Original attached-close defect (now fixed in production close)

Before Phase 14, `CoapEndpoint.close()` called native `destroy()` without `detach()`. Destroying an attached endpoint freed its native interfaces while the peer still referenced them, and the subsequent peer destruction hit the interface trap handler.

Phase 14 production change (`CoapEndpoint.kt:135-149`) calls `detach()` first. Test `lifecycle_production_close_detaches` deliberately closes the attached client **without** an explicit `detach()` call and verifies:

```text
productionCloseAutoDetach=true pointerCleared=true
PASS lifecycle_production_close_detaches
```

The change matches upstream `G:/Dev/fitbit-air-notification-bridge/platform/android/goldengate/GoldenGateBindings/src/main/kotlin/com/fitbit/goldengate/bindings/coap/CoapEndpoint.kt:188-197`, which calls `detach()` before `destroy()`.

### 5.2 Remaining peer-first close hazard (`mode=close-unsafe`)

Command:

```bash
adb logcat -c
adb shell am instrument -w -e mode close-unsafe \
  bluebit.app.test/bluebit.coaptest.CoapIntegrationRunner
adb logcat -d -v brief | grep -E "GG_GenericInterfaceTrapHandler|Fatal signal|Abort message|CoapEndpoint destroyed|shortMsg"
```

Observed:

```text
INSTRUMENTATION_RESULT: shortMsg=Process crashed.
INSTRUMENTATION_CODE: 0
I/BlueBitGG_CoapEndpoint(10775): CoapEndpoint destroyed
D/GoldenGate(10775): 2106.076 [gg.xp.types][GG_GenericInterfaceTrapHandler] FATAL: interface trap called for object at 0x7451e4233540
F/libc    (10775): Fatal signal 6 (SIGABRT), code -1 (SI_QUEUE) in tid 10790 (Thread-2), pid 10775 (bluebit.app)
```

Cause: `mode=close-unsafe` closes the peer server endpoint first while the client endpoint is still attached. The server's native interfaces are destroyed; the client still holds their pointers. When the client later cleans up, native dereferences the freed peer interface and `GG_GenericInterfaceTrapHandler` aborts.

This cannot be fixed by test-only code because it is an ownership/order contract in native and production endpoint APIs. A production fix would require explicit reverse-ownership tracking, reference-counted interfaces, or a documented mandatory ordering contract enforced by callers. Phase 14 documents and enforces the ordering contract; it does not add a speculative production ownership redesign.

## 6. Lifecycle Test Results

All lifecycle cases pass in the safe suite (`summary passed=28 failed=0`):

| Case | Verification |
|---|---|
| `shutdown_no_callback_after_close` | Pre-shutdown request succeeds; unregister -> detach -> close; 100 ms wait; no callback after close |
| `lifecycle_unregister_detach_close` | Exact state history `CREATED -> ATTACHED -> REGISTERED -> UNREGISTERED -> DETACHED -> CLOSED`; after unregister, raw request gets native 4.04 and handler count stays 1 |
| `lifecycle_close_while_callback_pending` | Client closes while server handler sleeps 150 ms; pending request completed with 2.04; no deadlock/crash; callback count remains 1; closed client pointer is 0 |
| `lifecycle_callback_after_unregister` | Request after unregister returns 4.04; handler count unchanged |
| `lifecycle_duplicate_unregister` | Second and third unregister are no-ops; state stays `UNREGISTERED`; no stale native call |
| `lifecycle_duplicate_detach` | Lifecycle second detach is false; production `detach()` second call is a no-op; close succeeds |
| `lifecycle_duplicate_close` | Direct production `close()` twice and lifecycle close twice are safe; pointer cleared; no crash |
| `lifecycle_production_close_detaches` | Close without explicit `detach()` auto-detaches; pointer cleared; no post-close callback |
| `lifecycle_gc_registered_handler` | Registered handler remains strongly reachable through native global ref; after unregister, `WeakReference` clears (`clearedAfterUnregister=true`) |
| `lifecycle_repeated_create_destroy_cycles` | 10 create/attach/register/request/unregister/close cycles complete with exact RSET payload and no callback-after-close |

## 7. In-Flight Callback, Blocking, and Threading

- Handler callbacks execute on the single GoldenGate `RunLoop` thread (`Thread-2`), so native dispatch, response serialization, and teardown tasks are serialized on that loop.
- `detach()` uses `Loop_InvokeSync` (`jni_gg_coap_setup.cpp:168`), and `unregister` uses `Loop_InvokeSync` (`jni_gg_coap_server.cpp:349`). Calling either from the RunLoop callback thread itself would block the loop against itself; teardown must be initiated from a non-GG-loop thread.
- `destroy()` is queued with `Loop_InvokeAsync` (`jni_gg_coap_setup.cpp:242`), so `close()` clears the Java pointer and returns before native destruction necessarily completes. Tests wait for native destruction effects before asserting post-close state.
- `lifecycle_close_while_callback_pending` closes an attached client while the server-side handler is in progress; because the loop is busy in the handler, the synchronous detach is serialized behind it. The observed pending request completed with 2.04 and no deadlock occurred because close was invoked from an instrumentation executor thread.
- Callback after unregister cannot occur once the synchronous native unregister returns: dispatch lookup no longer finds the handler and returns native 4.04.
- Callback after endpoint close cannot occur in the tested ordered lifecycle: input is detached before destroy and the handler is unregistered before close.

## 8. Ownership and GC Findings

- While registered, the Kotlin handler is held by a JNI global reference created at `jni_gg_coap_server.cpp:309`. `System.gc()` does not collect it; the handler remains invokable (`gcRegisteredRetained=true`).
- After `removeResourceHandler` succeeds, `CoapEndpoint_ResourceHandler_Cleanup` deletes the global ref (`jni_gg_coap_server.cpp:23-29,350-351`); the handler becomes collectible (`clearedAfterUnregister=true`).
- `GG_CoapEndpoint_Destroy` frees registered handler nodes without calling the JNI cleanup (`xp/coap/gg_coap_endpoint.c:1204-1210`). Therefore **closing an endpoint with still-registered handlers is not a supported cleanup path**: it leaks the handler global reference and does not provide a native unregister callback. The lifecycle guard prevents this in tests, and a production API must unregister before close.
- Test-only classes (`RawRequestMessage`, `OutgoingResponse`, `ResourceHandlerInvoker`) are isolated under `androidInstrumentedTest`; no production native ownership was changed except the detach-before-destroy ordering in `CoapEndpoint.close()`.

## 9. Remaining Limitations

- Peer-first endpoint destruction remains fatal (`mode=close-unsafe`); mandatory teardown order is documented and enforced only by the test lifecycle guard, not yet by a production public API.
- Production still has no public handler registration/removal map or duplicate-path guard. The private native refs are invoked by reflection in tests.
- Production `close()` does not synchronously wait for the async native destroy and does not unregister handlers on its own; a future production handler API must own unregister-on-close and an explicit teardown state machine.
- Native destroy frees handler nodes without JNI cleanup, so close-without-unregister leaks global refs.
- No physical Inspire 3 lifecycle behavior is claimed.
