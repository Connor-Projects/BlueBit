# BlueBit Phase 15 — Production CoAP Resource Handler Integration Report

**Date:** 2026-12-21  
**Scope:** Production Kotlin CoAP resource-handler binding, registration API, exception boundary, and lifecycle management. Emulator-only verification; no physical Fitbit Inspire 3 was connected or modified. No production `/events` registration, event decoding, subscription, device operation, authentication, pairing, DTLS, or GATT-owner change was made. No commit or push was performed.

## 1. Baseline Before Editing

Initial `git status --short` / `git diff --stat`:

- Tracked modifications carried from Phase 12/14:
  - `BlueBitApp/app/build.gradle.kts` — `+1` `testInstrumentationRunner = "bluebit.coaptest.CoapIntegrationRunner"`
  - `BlueBitApp/app/src/androidMain/kotlin/com/fitbit/goldengate/bindings/coap/CoapEndpoint.kt` — `+5` `detach()` before `destroy()` in `close()`
- Untracked prior-phase artifacts:
  - `BlueBitApp/app/src/androidInstrumentedTest/` (Phase 13/14 test-only harness)
  - `PHASE9_*`, `PHASE10_*`, `PHASE11_*`, `PHASE14_*`, `EMULATOR_COAP_*` reports
- No production server-side CoAP binding parity existed: `ResourceHandler` was empty; `ResourceHandlerInvoker`, `RawRequestMessage`, `OutgoingResponse`, and `OutgoingResponseBuilder` were absent from `androidMain`; `CoapEndpoint` only had private native `addResourceHandler`/`removeResourceHandler` externals.

## 2. Production Classes Added or Modified

### 2.1 Modified production files

| File | Change |
|---|---|
| `BlueBitApp/app/src/androidMain/kotlin/com/fitbit/goldengate/bindings/coap/CoapEndpoint.kt` | Added production registration/unregistration/path validation/logging/lifecycle ownership; retained Phase 14 detach-before-destroy close behavior; added callback-thread guard and shutdown state machine |
| `BlueBitApp/app/src/androidMain/kotlin/com/fitbit/goldengate/bindings/coap/handler/ResourceHandler.kt` | Replaced empty marker interface with production synchronous handler contract |
| `BlueBitApp/app/src/androidMain/kotlin/com/fitbit/goldengate/bindings/coap/CoapGroupRequestFilter.kt` | Applied explicit BlueBit-to-native filter-group mapping; enum values and default unchanged |

### 2.2 New production files

| File | Purpose |
|---|---|
| `coap/data/RawRequestMessage.kt` | Exact JNI-constructed inbound request carrier `(Method, LinkedList<Option>, byte[])` |
| `coap/data/IncomingRequest.kt` | Inbound message + method/options/body/progress view delivered to handlers |
| `coap/data/OutgoingResponse.kt` | Exact native-reflected response interface (`getAutogenerateBlockwiseConfig`, `getResponseCode`, `getBody`, `getOptions`) |
| `coap/data/OutgoingResponseBuilder.kt` | Production response builder matching upstream construction semantics |
| `coap/handler/ResourceHandlerInvoker.kt` | Exact JNI server invoker; defensive exception/response validation boundary |
| `coap/handler/ResourceHandlerDiagnostics.kt` | Bounded sanitized failure records and fixed log line |
| `coap/handler/TrackedResourceHandler.kt` | Internal registration wrapper tracking active callbacks and post-unregister rejection |
| `coap/CoapCallbackContext.kt` | Detects lifecycle calls made from the GG RunLoop callback thread |
| `coap/CoapResourceHandlerException.kt` | Typed registration/unregistration/close failure with native error code |
| `coap/ResourceHandlerRegistration.kt` | Ownership record for handler/wrapper/invoker/native reference; releases references after unregister |

## 3. Binding Parity and JVM Descriptors

Verified against the native header `G:/Dev/fitbit-air-notification-bridge/platform/android/goldengate/GoldenGateBindings/src/main/cpp/coap/jni_gg_coap_common.h` and by inspecting the compiled production classes with `javap`.

| Native requirement (`jni_gg_coap_common.h`) | Production JVM descriptor | Verified |
|---|---|---|
| `ResourceHandlerInvoker` constructor `jni_gg_coap_common.h:99` | `(Lcom/fitbit/goldengate/bindings/coap/handler/ResourceHandler;)V` | Yes |
| `ResourceHandlerInvoker.invoke` `jni_gg_coap_common.h:100-101` | `(Lcom/fitbit/goldengate/bindings/coap/data/RawRequestMessage;)Lcom/fitbit/goldengate/bindings/coap/data/OutgoingResponse;` | Yes |
| `RawRequestMessage` constructor `jni_gg_coap_common.h:92-93` | `(Lcom/fitbit/goldengate/bindings/coap/data/Method;Ljava/util/LinkedList;[B)V` | Yes |
| `OutgoingResponse.getAutogenerateBlockwiseConfig` `jni_gg_coap_common.h:58,85` | `()Z` | Yes |
| `BaseResponse.getResponseCode` `jni_gg_coap_common.h:64,96` | `()Lcom/fitbit/goldengate/bindings/coap/data/ResponseCode;` | Yes |
| `ResponseCode.getResponseClass` / `getDetail` `jni_gg_coap_common.h:65-66,97-98` | `()B` / `()B` | Yes |
| `OutgoingMessage.getBody` `jni_gg_coap_common.h:52,80` | `()Lcom/fitbit/goldengate/bindings/coap/data/OutgoingBody;` | Yes |
| `Message.getOptions` `jni_gg_coap_common.h:53,81` | `()Ljava/util/LinkedList;` | Yes |
| `BytesArrayOutgoingBody.getData` `jni_gg_coap_common.h:56,82` | `()[B` | Yes |
| `EmptyOutgoingBody` class `jni_gg_coap_common.h:24` | No-arg constructor; native creates empty body branch | Yes |
| `OptionsBuilder` methods `jni_gg_coap_common.h:105-109` | `build()Ljava/util/LinkedList;`, `option(S)V`, `option(SI)V`, `option(SLjava/lang/String;)V`, `option(S[B)V` | Existing production binding; verified by `javap` and native raw-frame tests |
| `Method.fromValue` `jni_gg_coap_common.h:57,84` | `(B)Lcom/fitbit/goldengate/bindings/coap/data/Method;` | Yes |
| `CoapEndpoint$AddResourceHandlerResult` `jni_gg_coap_common.h:102` | `(IJ)V` | Yes |

Native server callback path confirmed in `jni_gg_coap_server.cpp:71-110,125-234`: native creates `ResourceHandlerInvoker(response_handler)`, calls `invoke(rawRequestMessage)`, then reads response getters. No native code reflects `ResourceHandler` methods.

### 3.1 RxJava compatibility decision

- Native `jni_gg_coap_common.h:17-114` contains no RxJava descriptor or class name. The JNI boundary receives an opaque `ResourceHandler` object and reflects only `ResourceHandlerInvoker`, `RawRequestMessage`, and response/message getters.
- Upstream `ResourceHandler` methods return RxJava2 `io.reactivex.Single<OutgoingResponse>` (`G:/Dev/fitbit-air-notification-bridge/.../coap/handler/ResourceHandler.kt`), but that is upstream Kotlin implementation detail, not a JNI requirement. Upstream `ResourceHandlerInvoker.kt:55-57` calls `blockingGet()` on the GG RunLoop thread.
- BlueBit uses RxJava3 and has an existing synchronous `IncomingBody.asData(): ByteArray`. Phase 15 therefore defines `ResourceHandler` methods as synchronous:
  - `onGet(request, responseBuilder): OutgoingResponse`
  - `onPost(request, responseBuilder): OutgoingResponse`
  - `onPut(request, responseBuilder): OutgoingResponse`
  - `onDelete(request, responseBuilder): OutgoingResponse`
- No RxJava2 dependency, dependency migration, or Rx adapter was added. The native ABI is fully satisfied. If future source-level compatibility with upstream RxJava2 handlers is required, an adapter can live outside `ResourceHandlerInvoker`; it is not required for native dispatch.

### 3.2 Response construction semantics

`OutgoingResponseBuilder` (`coap/data/OutgoingResponseBuilder.kt`) matches upstream/root semantics:

- default code `2.01 Created` (`ResponseCode.created`),
- empty body (`EmptyOutgoingBody`),
- empty options `LinkedList`,
- `autogenerateBlockwiseConfig = false`.

`ResourceHandlerInvoker.validateResponse` rejects anything the native server serialization cannot safely consume:

- `null` response or fields,
- response code outside CoAP encoding bounds (`class 0..7`, `detail 0..31`),
- bodies other than `EmptyOutgoingBody`/`BytesArrayOutgoingBody`,
- unsupported option value types (native accepts only `IntOptionValue`, `StringOptionValue`, `OpaqueOptionValue`, `EmptyOptionValue`; `jni_gg_coap_common.cpp:347-376`),
- `autogenerateBlockwiseConfig = true` (see `PHASE15_NATIVE_SAFETY_REPORT.md` for the native `block_source` global-reference defect).

## 4. Registration and Unregistration Behaviour

Production API on `CoapEndpoint`:

```kotlin
fun registerResourceHandler(
    path: String,
    handler: ResourceHandler,
    group: Byte = 0,
): ResourceHandlerRegistration

fun unregisterResourceHandler(path: String): Boolean
fun isResourceHandlerRegistered(path: String): Boolean
fun registeredResourceHandlerPaths(): Set<String>
fun setRequestFilterGroup(mode: CoapGroupRequestFilterMode)
fun close()
```

### 4.1 Validation and ownership

- **Path validation** (`normalizeCoapResourcePath`, `CoapEndpoint.kt:364-380`):
  - leading `/` characters normalized away,
  - blank/empty path rejected,
  - trailing `/` rejected,
  - empty segments (`//`) rejected,
  - NUL, ISO control characters, `?`, and `#` rejected.
- **Group validation**: `group in 0..4` (native `GG_COAP_GROUP_REQUEST_FILTER_MAX_GROUP` = 4).
- **Duplicate path**: rejected before any native registration call; canonicalization ensures `/events` and `events` collide.
- **Strong ownership**:
  - `CoapEndpoint.resourceHandlers` map holds `ResourceHandlerRegistration` keyed by canonical path.
  - Registration strongly retains the application `handler`, the `TrackedResourceHandler` wrapper passed to native, the production `ResourceHandlerInvoker`, and the native handler reference while registered.
  - Native holds a JNI global reference to the tracked wrapper (`jni_gg_coap_server.cpp:309`), so GC cannot collect the handler while registered.
- **Shutdown guard**: `shutdownStarted` is set at close entry; registration and attach reject after shutdown begins.
- **Native registration failure**: native is called while Kotlin state is not yet committed. A non-zero result or zero reference throws `CoapResourceHandlerException(resultCode)` without inserting into the map. If the map insertion itself throws after native success, the code attempts best-effort native unregistration and propagates the failure with suppression (no silent inconsistency).
- **Native unregistration failure**: throws `CoapResourceHandlerException(resultCode)` and retains Kotlin tracking; no removal happens until native returns success. Repeated unregister of an already-removed path returns `false` without touching native.
- **Close**: unregisters every tracked handler first. If any unregistration fails, close throws and **does not detach/destroy** the endpoint; tracking remains available for retry. On success, `releaseOwnership()` clears Kotlin handler/wrapper/invoker/reference fields so retaining the registration handle cannot pin the handler.

### 4.2 Filter compatibility mapping

BlueBit enum values remain `NONE(0)`, `GROUP_1(1)`, `ALL(2)` and the filter still initializes to `NONE` (`CoapGroupRequestFilter.kt:24`). Native `gg_coap_filters.c:56-61` treats group `0` as no filtering/all handlers allowed, and group `1..4` as a group membership filter.

| BlueBit mode | Stored enum value | Native group applied | Meaning |
|---|---:|---:|---|
| `NONE` | 0 | 0 | No group filter; all registered handlers pass |
| `GROUP_1` | 1 | 1 | Only handlers registered with group flag 1 pass |
| `ALL` | 2 | 0 | No filter; all registered handlers pass |

This preserves BlueBit’s default and names while correcting `ALL` so it selects the native unfiltered mode rather than native group 2. Proven by `phase15_filter_semantics` (`NONE->0 GROUP_1->1 ALL->0 verified`).

## 5. Exception Handling

`ResourceHandlerInvoker.invoke()` (`ResourceHandlerInvoker.kt:39-58`):

- builds an `IncomingRequest` view over `RawRequestMessage`,
- dispatches GET/POST/PUT/DELETE synchronously,
- catches `Throwable` from handler execution and response validation,
- records a sanitized `ResourceHandlerFailure` and returns a fresh 5.00 `OutgoingResponse`.

Validation failures are recorded with phase `RESPONSE_VALIDATION`; handler throws with phase `HANDLER_EXCEPTION`. `ResourceHandlerDiagnostics` retains at most 64 entries and only sequence, phase, handler class name, exception type, and timestamp. It does not retain `Throwable`, exception messages, stack traces, request payload, response body, or native pointers. The log line is fixed (`ResourceHandlerDiagnostics.kt:55-59`).

Verified 5.00 support: production `ResponseCode.internalServerError = (5, 0)`, native encoding `(responseClass * 100) + detail` (`jni_gg_coap_common.cpp:743-777`), and emulator client assertions returned 5.00 for every failure case.

Process-level failures (for example OOM or VM/internal errors) are not guaranteed recoverable by catching `Throwable`; the catch exists to prevent ordinary application exceptions and invalid responses from escaping as a null JNI return. The native library itself still has no null-response recovery if a callback bypasses production `ResourceHandlerInvoker`.

## 6. Lifecycle Management

`CoapEndpoint.close()` (`CoapEndpoint.kt:292-345`) order:

```text
UNREGISTER all tracked handlers
  -> verify no active callbacks
  -> DETACH
  -> DESTROY native endpoint (async in JNI)
  -> close request filter
  -> shutdown scheduler
  -> shutdownCompleted = true
```

- Repeated close after success is a no-op.
- Repeated close after an unregister failure retries remaining unregistrations; endpoint is not destroyed until tracking is clean.
- Handler callbacks execute on the single GG RunLoop thread (`Thread-2`); `CoapCallbackContext` rejects register/unregister/close/detach/filter/query calls made from inside a callback to avoid `Loop_InvokeSync` self-deadlock.
- A close requested from another thread during an active callback is serialized by native `Loop_InvokeSync`; the callback completes, then unregistration/detach/close proceed. Verified by `phase15_shutdown_while_callback_pending`.
- Closing an attached endpoint still detaches that endpoint before destroy; peer-first destruction remains unsafe and is documented in the native safety report.
- `ResourceHandlerRegistration.releaseOwnership()` clears references after native unregister success; GC test verifies handler collection even while the registration handle remains in scope.

## 7. Final Git Diff

Tracked file diff after Phase 15:

```text
 M BlueBitApp/app/build.gradle.kts
 M BlueBitApp/app/src/androidMain/kotlin/com/fitbit/goldengate/bindings/coap/CoapEndpoint.kt
 M BlueBitApp/app/src/androidMain/kotlin/com/fitbit/goldengate/bindings/coap/CoapGroupRequestFilter.kt
 M BlueBitApp/app/src/androidMain/kotlin/com/fitbit/goldengate/bindings/coap/handler/ResourceHandler.kt
```

Tracked diffstat (`git diff --stat`):

```text
 BlueBitApp/app/build.gradle.kts                    |   1 +
 .../goldengate/bindings/coap/CoapEndpoint.kt       | 277 +++++++++++++++++++--
 .../bindings/coap/CoapGroupRequestFilter.kt        |  16 +-
 .../bindings/coap/handler/ResourceHandler.kt       |  27 +-
 4 files changed, 298 insertions(+), 23 deletions(-)
```

- `build.gradle.kts` remains the Phase 12/14 test runner line only; no production Gradle dependency changes.
- Production untracked files added:
  - `BlueBitApp/app/src/androidMain/kotlin/com/fitbit/goldengate/bindings/coap/CoapCallbackContext.kt`
  - `.../coap/CoapResourceHandlerException.kt`
  - `.../coap/ResourceHandlerRegistration.kt`
  - `.../coap/data/IncomingRequest.kt`
  - `.../coap/data/OutgoingResponse.kt`
  - `.../coap/data/OutgoingResponseBuilder.kt`
  - `.../coap/data/RawRequestMessage.kt`
  - `.../coap/handler/ResourceHandlerDiagnostics.kt`
  - `.../coap/handler/ResourceHandlerInvoker.kt`
  - `.../coap/handler/TrackedResourceHandler.kt`
- Test-only files under `BlueBitApp/app/src/androidInstrumentedTest/kotlin/bluebit/coaptest/`:
  - `CoapIntegrationRunner.kt` (expanded production integration runner, 43 cases)
  - `IntegrationResourceHandler.kt` (production `ResourceHandler` test handler)
  - `EndpointLifecycle.kt` (production API lifecycle guard)
  - Removed obsolete Phase 13/14 test shims `TestServerMessages.kt` and `TestResourceHandlerInvoker.kt`; duplicate FQCNs were replaced by production bindings.
- Prior-phase reports and all Phase 14 deliverables remain untouched.

No unrelated files were modified; no commit or push was performed.
