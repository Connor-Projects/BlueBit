# BlueBit Phase 15 — Native CoAP Safety Report

**Date:** 2026-12-21  
**Scope:** JNI reference ownership, callback threading, exception propagation, endpoint teardown, global-reference cleanup, and remaining native risks for the production CoAP resource-handler integration. Emulator-only evidence; no physical Inspire 3 was used.

## 1. JNI Reference Ownership

### 1.1 Inbound handler registration

Native path: `G:/Dev/fitbit-air-notification-bridge/platform/android/goldengate/GoldenGateBindings/src/main/cpp/coap/jni_gg_coap_server.cpp`.

- `Java_..._CoapEndpoint_addResourceHandler` (`jni_gg_coap_server.cpp:276-330`) allocates a native `RequestHandler`.
- It creates a JNI global reference to the Kotlin handler passed through the production API (`TrackedResourceHandler`):
  - `add_resource_args->response_handler = env->NewGlobalRef(_handler);` (`jni_gg_coap_server.cpp:309`).
- It returns the native `RequestHandler*` as `handlerNativeReference` (`jni_gg_coap_server.cpp:256-263`).
- Native stores a copied path in the handler node (`xp/coap/gg_coap_endpoint.c:1459-1495`) and appends it to the endpoint handler list.
- Native duplicates are not rejected internally; production `CoapEndpoint.registerResourceHandler` rejects duplicate canonical paths before calling native.

### 1.2 Callback-local invoker references

- On each request, `OutgoingResponse_Object_From_Values` (`jni_gg_coap_server.cpp:71-110`) creates a fresh `ResourceHandlerInvoker` from the globally referenced handler (`env->NewObject`, line 94-98), calls `invoke(RawRequestMessage)` (line 99-102), and deletes the local invoker/class refs (line 105-108).
- `CoapEndpoint_OnRequest` (`jni_gg_coap_server.cpp:125-234`) creates local `RawRequestMessage` and `OutgoingResponse` references, reads response getters, builds the native response, and deletes those local refs (lines 230-231).
- Production `ResourceHandlerInvoker` is stateless apart from the handler reference; it retains no JNI objects or native pointers.

### 1.3 Unregistration cleanup

- `Java_..._CoapEndpoint_removeResourceHandler` (`jni_gg_coap_server.cpp:338-355`) calls native `GG_CoapEndpoint_UnregisterRequestHandler` (`xp/coap/gg_coap_endpoint.c:1500-1526`) via `Loop_InvokeSync`.
- On success, `CoapEndpoint_ResourceHandler_Cleanup` (`jni_gg_coap_server.cpp:23-29`) deletes the JNI global reference and frees the `RequestHandler`.
- On failure, native returns an error and does not run cleanup. Production `CoapEndpoint.unregisterResourceHandler` throws `CoapResourceHandlerException` and keeps Kotlin tracking for retry.

### 1.4 Kotlin ownership and GC

- `CoapEndpoint.resourceHandlers` (`CoapEndpoint.kt:40-42`) is a synchronized registry keyed by canonical path.
- `ResourceHandlerRegistration` (`ResourceHandlerRegistration.kt:15-51`) strongly retains:
  - the application `ResourceHandler`,
  - the `TrackedResourceHandler` wrapper passed to native,
  - a production `ResourceHandlerInvoker` instance,
  - the native `RequestHandler*` reference.
- Native global ref and Kotlin map both retain the wrapper while registered. `lifecycle_gc_registered_handler` verified `gcRegisteredRetained=true`; after `unregister()` both native cleanup and `releaseOwnership()` ran and the handler's `WeakReference` cleared (`clearedAfterUnregister=true`) even while the test kept the registration handle variable in scope.

## 2. `block_source` Global-Reference Concern

Native blockwise GET response path (`jni_gg_coap_server_block.cpp`):

- `CoapEndpoint_GetDataSize_Blockwise` / `CoapEndpoint_GetData_Blockwise` require `RequestHandler.block_source` (`jni_gg_coap_server_block.cpp:118-221`).
- `CoapEndpoint_CreateBlockwiseResponseFromBlockSource` (`jni_gg_coap_server_block.cpp:291-320`) calls `CoapEndpoint_BlockSource_From_Response_Object` (`jni_gg_coap_server_block.cpp:229-272`).
- That helper assigns `self->block_source = env->NewGlobalRef(block_source_object);` (`jni_gg_coap_server_block.cpp:263`) and does not delete any previous `block_source` global reference.
- `CoapEndpoint_ResourceHandler_Cleanup` (`jni_gg_coap_server.cpp:23-29`) deletes only `self->response_handler`; it never deletes `self->block_source`.
- `GG_CoapEndpoint_Destroy` frees handler nodes (`xp/coap/gg_coap_endpoint.c:1204-1210`) without invoking JNI cleanup.
- In addition, BlueBit production does not implement the native-referenced `com/fitbit/goldengate/bindings/coap/block/CoapResponseBlockDataSourceCreator` class (`jni_gg_coap_server_block.cpp:14`), so autogenerate GET blockwise cannot be considered supported.

**Mitigation in production:** `ResourceHandlerInvoker.validateResponse` rejects `autogenerateBlockwiseConfig == true` for every response and returns 5.00 (`ResourceHandlerInvoker.kt:68-72`). Blockwise auto-response generation is therefore not reachable through the production handler API. If future blockwise support is needed, native cleanup for `block_source` must be fixed first.

## 3. Callback Threading

- Native request callback executes on the single GoldenGate `RunLoop` thread (`Thread-2` in emulator runs); verified by stack frame `com.fitbit.goldengate.bindings.RunLoop.run` in `synthetic_post_events_rset` and `raw_wire_captured_frame`.
- Native uses normal request handler flags `ALLOW_ALL | GROUP(...)`; it does **not** set `ENABLE_ASYNC` (`jni_gg_coap_server.cpp:45-50`), so the handler must return an `OutgoingResponse` synchronously. Async response processing is not supported by this path.
- Upstream `ResourceHandlerInvoker` blocks on Rx `Single.blockingGet()` (`G:/.../handler/ResourceHandlerInvoker.kt:55-57`); BlueBit production handler methods return synchronously, avoiding hidden Rx blocking. Handlers still run on the GG loop and must return promptly.
- `TrackedResourceHandler` (`TrackedResourceHandler.kt:33-45`) enters `CoapCallbackContext` and invokes endpoint callback counters around the delegate handler.
- `CoapCallbackContext` (`CoapCallbackContext.kt:12-41`) detects lifecycle calls made from inside a handler callback on the RunLoop thread and throws `CoapResourceHandlerException` instead of allowing `Loop_InvokeSync` self-deadlock. Verified by `phase15_lifecycle_from_callback_rejected` (`callbackThreadCloseRejected=true`).
- Teardown from another thread while a callback is active is serialized by native `Loop_InvokeSync` (`jni_gg_coap_setup.cpp:151-173`, `jni_gg_coap_server.cpp:349`). Verified by `phase15_shutdown_while_callback_pending` (`shutdownWhileCallbackPending=clean callbackCount=1`).
- `CoapEndpoint.activeCallbacks` is checked after handler unregistration before detach/destroy (`CoapEndpoint.kt:328-332`). A callback for a different endpoint does not block closing the unattached caller endpoint (`lifecycle_close_while_callback_pending` passes).
- Limit: the guard detects handler callbacks specifically. Other non-handler code running on the GG loop that calls `Loop_InvokeSync` APIs could still deadlock by design.

## 4. Exception Propagation

### 4.1 Native contract

- `OutgoingResponse_Object_From_Values` (`jni_gg_coap_server.cpp:99-103`) calls `CallObjectMethod` and asserts a non-null `OutgoingResponse`; there is no `ExceptionCheck()`/`ExceptionClear()` and no null fallback.
- `CoapEndpoint_OnRequest` then calls response getters (`jni_gg_coap_server.cpp:157-231`). If Kotlin returns null, native/CheckJNI dereferences null and aborts (reproduced in Phase 14 `exception-raw`; no longer reachable through production invoker).
- `GG_ASSERT` maps to platform assert (`xp/common/gg_port.h:143-145`); the shipped release binary proceeded to the null getter call and hit the CheckJNI fatal path.

### 4.2 Production boundary

`ResourceHandlerInvoker.invoke()` (`ResourceHandlerInvoker.kt:39-58`):

- catches `Throwable` from handler dispatch and validation;
- records sanitized diagnostics (`ResourceHandlerDiagnostics.kt:35-61`);
- returns a fresh non-null 5.00 response (`ResourceHandlerInvoker.kt:118-121`).

`validateResponse` (`ResourceHandlerInvoker.kt:64-116`) rejects:

- null response, null response code, null options,
- response code outside CoAP encoding bounds (`responseClass 0..7`, `detail 0..31`),
- body types other than `EmptyOutgoingBody` or `BytesArrayOutgoingBody`,
- null body data,
- null option number/value, null string/opaque payloads,
- unsupported option value types,
- blockwise autogeneration (`true`).

Native response-code encoding is `(responseClass * 100) + detail` (`jni_gg_coap_common.cpp:743-777`). Native server body serialization accepts only `EmptyOutgoingBody` and `BytesArrayOutgoingBody` (`jni_gg_coap_common.cpp:79-108`), matching validation.

### 4.3 Limits

- Catching `Throwable` contains ordinary handler exceptions and validation errors; it does **not** guarantee recovery from process-level failures such as OOM, VM/internal errors, StackOverflow, or fatal native crashes. Those remain process-fatal risks.
- Native still has no null-response recovery. Any code path that bypasses production `ResourceHandlerInvoker` (for example a different class with the same FQCN or future native patch) can reintroduce the null crash.
- `ResourceHandlerDiagnostics` logs one fixed line synchronously on the GG RunLoop thread (`Log.w`, `ResourceHandlerDiagnostics.kt:55-59`); it retains no throwable/payload/native object and caps entries at 64. Heavy logging/write contention is still a theoretical loop-latency risk.

## 5. Endpoint Teardown

### 5.1 Required order and implementation

Verified safe order for attached/handler-owning endpoint:

```text
UNREGISTER all handlers  (Loop_InvokeSync -> native cleanup/DeleteGlobalRef)
  -> verify no active callbacks
  -> DETACH              (Loop_InvokeSync)
  -> CLOSE/DESTROY       (native destroy queued via Loop_InvokeAsync)
```

`CoapEndpoint.close()` (`CoapEndpoint.kt:292-345`):

- sets `shutdownStarted` and `isInitialized=false`,
- calls `unregisterResourceHandler` for every tracked path,
- if any unregistration fails, throws and leaves the endpoint alive with Kotlin tracking retained; it does not detach/destroy,
- checks active callback count,
- calls `detach()` before `destroy()` (Phase 14 fix retained at `CoapEndpoint.kt:334-339`),
- closes filter and scheduler, marks shutdown completed.

Repeated close after success is a no-op. Registration/attach after shutdown begins throws. `ResourceHandlerRegistration.releaseOwnership()` clears Kotlin refs after successful native unregistration.

### 5.2 Async native destroy

- JNI `CoapEndpoint_destroy` uses `Loop_InvokeAsync(CoapEndpoint_Destroy, endpoint_wrapper)` (`jni_gg_coap_setup.cpp:231-243`).
- Java `close()` clears `thisPointerWrapper` immediately after scheduling destroy; it is not a native completion barrier.
- Native `CoapEndpoint_Destroy` later calls Kotlin `onFree()` and `GG_CoapEndpoint_Destroy` (`jni_gg_coap_setup.cpp:88-101`, `CoapEndpoint.kt:82-85`).
- Callers must not reuse native handles after close; tests wait for post-close observations before asserting.

### 5.3 Peer-first destruction remains unsafe

- Native attach wires peer pointers in both directions (`jni_gg_coap_setup.cpp:50-61`).
- Destroying the peer endpoint first frees native interfaces that the still-attached endpoint references; the later cleanup dereferences a freed interface and `GG_GenericInterfaceTrapHandler` aborts (`xp/common/gg_types.c:41-58`).
- Production `close()` detaches the endpoint that owns the attachment, so closing the attached endpoint first is safe; the peer has no reverse ownership reference.
- `mode=close-unsafe` intentionally closes server/peer first then client and still reproduces `Fatal signal 6 (SIGABRT)` in `GG_GenericInterfaceTrapHandler` on `Thread-2`.
- Mandatory contract: close the attached endpoint before its peer. This is test-guarded but not universally enforceable by native types without a native ownership redesign.

## 6. Global Reference Cleanup Summary

| Reference | Created | Released | Evidence / status |
|---|---|---|---|
| Handler global ref | `NewGlobalRef(_handler)` `jni_gg_coap_server.cpp:309` | `DeleteGlobalRef` in `CoapEndpoint_ResourceHandler_Cleanup` on successful remove `jni_gg_coap_server.cpp:23-29,350-351` | GC test: retained while registered, cleared after unregister |
| Callback-local invoker / raw request / outgoing response | `NewObject`/local refs `jni_gg_coap_server.cpp:94-108,150-155` | `DeleteLocalRef` `jni_gg_coap_server.cpp:105-108,230-231` | Verified by repeated requests/cycles; no leak observed |
| Native endpoint wrapper | `jni_gg_coap_setup.cpp:103-119` | `CoapEndpoint_Destroy` / `freeNativeReferenceWrapper` `jni_gg_coap_setup.cpp:88-101` | Pointer cleared; `lifecycle_repeated_create_destroy_cycles` 10/10 |
| `block_source` global ref (GET blockwise) | `NewGlobalRef` `jni_gg_coap_server_block.cpp:263` | **Not deleted** by handler cleanup or endpoint destroy | Production rejects `autogenerateBlockwiseConfig=true`; native defect remains for any bypass/blockwise future work |

## 7. Remaining Native Risks

1. **Peer-first endpoint destruction is fatal.** Only attached-endpoint-first ordering is safe; no reverse reference exists.
2. **`block_source` global-reference leak** in native blockwise GET path; production rejects the feature, so blockwise inbound responses are unsupported.
3. **Native null-response crash** if `ResourceHandlerInvoker.invoke` returns null/throws; production class prevents this, but native has no defense-in-depth.
4. **Async native destroy**: `close()` returns before `GG_CoapEndpoint_Destroy` executes; no completion API.
5. **GG RunLoop occupancy**: handler runs synchronously on the transport loop; slow handlers delay all CoAP/Gattlink work. No native timeout/cancellation.
6. **Global callback-thread guard only covers handler callbacks**; lifecycle calls from other GG loop contexts could still self-deadlock in `Loop_InvokeSync`.
7. **Native direct duplicate registration** remains accepted if `addResourceHandler` JNI is called outside production `CoapEndpoint.registerResourceHandler`; production API guard covers normal callers.
8. **Physical Inspire 3 behavior** is unverified; all evidence is emulator-only.
