# BlueBit Phase 11 — Safe Inbound Event Observation Design

**Date:** 2026-12-21  
**Status:** Proposed futures design only. No production code modified; no handler registered; no device probe performed.

## 1. Goals and Non-Goals

**Goal:** Define a default-off, observation-only inbound CoAP seam that can be wired into the existing Inspire 3 Golden Gate session later, after the missing binding classes and a passive physical-device validation exist.

**Non-goals:**

- No application-level event semantics (wrist-state, background sync, sync response, etc.).
- No speculative endpoint list; do not register `/eventsSecure`, `/sync/request`, or any path not confirmed by repository/device evidence.
- No device operation triggered from an inbound request (no haptics, sync, pairing, auth, DFU, settings writes, reconnects, or state transitions).
- No second GATT connection, no DTLS/key/pairing change, no GATT-owner change, no existing CoAP endpoint behavior change.
- No automatic registration; default is disabled.

## 2. Architecture Overview

```
Existing single-GATT-owner session (unchanged)
  Inspire3PairingHandler (ABBAFF02 notifications)
    -> Inspire3GoldenGateSessionHost onNotification
    -> AndroidGoldenGateRuntime.onNotification
    -> Bridge.receiveFromBle -> RxSource.receiveData (JNI)
    -> native DSNG Stack (Gattlink -> NIP/UDP -> DTLS)
    -> CoapEndpoint (existing endpoint, same Stack)
          |
          +-- Existing outbound GET /sync/dump path (unchanged)
          |
          +-- Future default-off observation handler (only when explicitly enabled):
                CoapEndpoint.addResourceHandler("events", observerHandler, config)
                  -> native GG_CoapEndpoint_RegisterRequestHandler (path "events")
                  -> inbound request -> native dispatch -> JNI ResourceHandlerInvoker
                  -> Kotlin observer handler (runs on GG Loop thread)
                       -> capture minimal metadata snapshot
                       -> build fixed safe OutgoingResponse (no device operation)
                       -> non-blocking trySend to bounded observation queue
                       -> return Single.just(response) immediately (no blocking)
          |
          v
  Observation consumer (application/diagnostic dispatcher, separate coroutine scope)
    -> immutable InboundCoapObservation
    -> rate-limited safe log / in-memory counters only
    -> NO domain event conversion, NO payload decode, NO device action
```

**Distinction:** the raw observation callback is a diagnostic metadata sink. A fully implemented application event handler is a later, separate layer requiring decoded schema and explicit product/device decision. The observer must not contain `wrs-`/`wrs+`/`bsnc`/`rset` semantics or state machines.

## 3. Required Binding Parity (Prerequisite)

Before any registration is attempted, implement the contract established in `PHASE11_NATIVE_COAP_AUDIT.md` (exact native class/method requirements):

1. **Exact JVM classes expected by native JNI:**
   - `com.fitbit.goldengate.bindings.coap.handler.ResourceHandlerInvoker`
     - constructor descriptor `(Lcom/fitbit/goldengate/bindings/coap/handler/ResourceHandler;)V`
     - method `invoke(Lcom/fitbit/goldengate/bindings/coap/data/RawRequestMessage;)Lcom/fitbit/goldengate/bindings/coap/data/OutgoingResponse;`
   - `com.fitbit.goldengate.bindings.coap.data.RawRequestMessage`
     - constructor descriptor `(Lcom/fitbit/goldengate/bindings/coap/data/Method;Ljava/util/LinkedList;[B)V`
   - `com.fitbit.goldengate.bindings.coap.data.OutgoingResponse` with:
     - `getAutogenerateBlockwiseConfig()Z`, `getBody()OutgoingBody`, `getOptions()LinkedList`, `getResponseCode()ResponseCode`
   - `com.fitbit.goldengate.bindings.coap.data.OutgoingResponseBuilder` / body classes needed by the invoker (`EmptyOutgoingBody`, `BytesArrayOutgoingBody`).
2. **`ResourceHandler` interface:** implement `onGet`, `onPost`, `onPut`, `onDelete` each accepting `(IncomingRequest, OutgoingResponseBuilder)` and returning a single response (matching the exact upstream RxJava2 contract if porting upstream classes, or a deliberate adapter that preserves the JNI descriptors above and does not change native-visible class names/signatures). BlueBit currently has only the empty `ResourceHandler` interface and RxJava3 dependencies; the RxJava2 vs adapter decision must be explicit and tested, not assumed.
3. **Do not guess the invoker:** the native binary performs `FindClass` on `ResourceHandlerInvoker`; if the class is absent or descriptors mismatch, handler registration succeeds at native register time but inbound dispatch fails at runtime. Verify with an instrumented/JNI test against `libxp.so` before enabling any device path.
4. **Filter group alignment:** before registration, reconcile BlueBit's `CoapGroupRequestFilterMode.NONE(0)/GROUP_1(1)/ALL(2)` and filter initialization (`NONE`) with the native/official contract `GROUP_0(0)..GROUP_4(4)`, filter default `GROUP_1`, handler config default `GROUP_0`, and official registrations (`events`/`sync/request` group 1; `eventsSecure` group 0). Because BlueBit's current filter group is 0 (native "pass all" mode), do not rely on group numbers for security; preserve current behavior explicitly and document the chosen group. Do not alter authentication semantics.
5. **Lifecycle parity:** port `resourceHandlerMap` duplicate guard and public `addResourceHandler`/`removeResourceHandler` methods; do not expose a raw private external call. Ensure every registered handler is unregistered with native `removeResourceHandler(handlerNativeReference)` before `CoapEndpoint.close()` / runtime teardown.

## 4. Observation-Only Registration Policy

When `enableInboundCoapObservation` is **false (default)**:

- Register **no** handlers. Do not call `addResourceHandler`; do not alter native 4.04 behavior for `/events`; do not create listener objects or background jobs.
- Existing outbound GET path and session readiness behavior remain byte-for-byte unchanged.

When explicitly enabled (future opt-in, non-default):

- Register **only** the exact path confirmed by the repository Inspire 3 capture: `"events"` (no leading slash; native strips leading `/`, path is matched segment-by-segment with prefix matching — keep path narrow and note prefix behavior).
- Do **not** register `eventsSecure`, `sync/request`, `md/*`, `sb/*`, or any other path until separate Inspire 3 capture evidence and explicit approval exist.
- Use `CoapEndpointHandlerConfiguration` with the documented filter group (official uses `GROUP_1` for `events`; if BlueBit keeps filter group 0 = pass-all, state that group filtering is not providing security in that mode).
- Registration occurs only after the existing `CoapEndpoint` is created and attached to the existing `Stack` inside `AndroidGoldenGateRuntime.start()` (same runtime/session; no new GATT connection). Failure to register disables observation, logs a payload-free error, and leaves the session/transport behavior unchanged.
- Never register before endpoint creation, never create a second endpoint, and never open a GATT connection.

## 5. Observation Handler Contract

### 5.1 Handler behavior

The observation `ResourceHandler` implementation must be deliberately minimal:

- `onPost` (and any method routed by native) builds an immutable raw observation, attempts a **non-blocking** enqueue, and immediately returns a response.
- **Do not** read full payload into logs, parse protobuf, decode event IDs, touch `Pairing`/DTLS, or perform device operations in any handler method.
- **Response policy:** return a safe, deterministic, non-state-changing response synchronously from `OutgoingResponseBuilder`. Default safe policy: `ResponseCode.notFound` (4.04, matching native no-handler semantics) for observation-only mode; `MethodNotAllowed` (4.05) for methods other than POST; never use 2.04 (official-app acceptance) unless a separate explicit decision says to imitate official behavior. `autogenerateBlockwiseConfig = false`; empty body; no response options.
  - Rationale: registering an observer must not turn an unanswered path into an accepted operation. A 4.04/4.05 response avoids pretending BlueBit accepted an event and does not trigger BlueBit-side operations. Exact device reaction to response code must be verified on hardware before enabling.
- Terminal behavior must be synchronous: build response and return a `Single` that emits immediately (e.g., `Single.just(response)` in the upstream Rx model) or an equivalent adapter; **never** wait for network, scheduler, queue consumer, or another coroutine in the handler.
- No throwing across JNI: wrap handler body in `try/catch`; on any internal mapping error return a fixed 5.00 Internal Server Error (or configured safe code) synchronously, queue an internal drop counter, never propagate an exception. This is a safety wrapper around the native `blockingGet()`/exception uncertainty documented in the audit.

### 5.2 Raw observation data model

Allowed metadata fields (no secrets/sensitive payloads):

| Field | Source | Logging policy |
|---|---|---|
| `method` | `IncomingRequest.method` (`GET/POST/PUT/DELETE`) | log as short string |
| `path` | Reconstruct from `OptionNumber.URI_PATH` `StringOptionValue`s joined by `/`; truncate to bounded length | log normalized/truncated path |
| `coapRequestCode` | request code class/detail or equivalent method code | log numeric/label only |
| `payloadLength` | byte length of request payload (`IncomingBody.asData()` block or raw data length without logging bytes) | log integer only |
| `optionCount` | `IncomingRequest.options.size` | log integer only |
| `receivedAtMs` | monotonic time captured in handler | log timestamp |
| `sessionId` | existing runtime/session token, non-secret | log opaque id |
| `observerPolicyVersion` / `droppedCount` | internal diagnostic metadata | log counters only |

**Never log:** payload bytes/hex/full body, PSK/DTLS keys/identities, pairing secrets, user identifiers, raw headers/option values that could contain secrets, or full CoAP option dumps. Do not decode protobuf inside the observer. Avoid `toString()` on request objects/options; only extract the explicit fields above.

**Raw vs application distinction:** `InboundCoapObservation` is raw, transport-level metadata. It must not be named or treated as a domain `WristOff`/`SyncRequest` event. A future application handler may map decoded `EventSet` values to domain events only after:
- physical Inspire 3 capture confirms payload format for that event;
- a separate design explicitly approves semantics and response behavior;
- no device operation is implied without explicit approval.

## 6. Threading and Non-Blocking Requirements

1. **Native callback thread:** JNI `CoapEndpoint_OnRequest` runs on the GG Loop thread (JNIEnv saved by `RunLoop.startLoopJNI`; `jni_gg_loop.cpp:13-38,77-80`). It is not the Android main thread.
2. **Blocking semantics:** `ResourceHandlerInvoker.invoke` calls `responseSingle.blockingGet()` (`ResourceHandlerInvoker.kt:55-62`); native registration does not create an async responder (`jni_gg_coap_server.cpp:45-50`; `gg_coap_endpoint.c:729-772`). The handler must complete immediately; heavy work or waiting stalls Gattlink/DTLS/CoAP stack.
3. **Dispatch off-thread safely:** inside the handler, create a bounded queue/channel (`Channel(capacity = N)` or atomic ring buffer). Use `trySend`/`offer`; never `send`/`await`/blocking lock; drop newest and increment `droppedCount` if full. A separate consumer coroutine on a dedicated dispatcher drains and logs. Handler never dispatches on main thread.
4. **No native/Java lock inversion:** do not call `CoapEndpoint.sendRequest`, `Stack`, `Bridge`, `LiveData`, or session methods from the handler. Do not schedule completion on the GG Loop thread (risk of deadlock with `blockingGet()`). The handler should only construct the response and enqueue metadata.
5. **Queue/consumer lifecycle:** observation consumer scope is owned by session/diagnostic layer, not the runtime; cancel and join on shutdown; bounded queue is cleared/dropped; `droppedCount` logged. Handler registration is synchronized with lifecycle state so callbacks cannot arrive after unregister/close; native callback can still race teardown — handler must check an atomic `observerActive` flag and return safe response without enqueueing after disabled.

## 7. Lifecycle and Cancellation

Proposed state machine (future):

```
DISABLED (default)
  -- explicit enable + session endpoint attached --> REGISTERING
  -- addResourceHandler success --> ACTIVE
  -- addResourceHandler failure --> DISABLED (log result code; no transport change)
ACTIVE
  -- disable requested / shutdown / rollback --> UNREGISTERING
  -- removeResourceHandler success --> DISABLED
  -- removeResourceHandler fails / timeout --> DRAINING (no new callbacks;
       attempt cleanup before endpoint destroy; log error)
```

Requirements:

- Registration is idempotent; duplicate enable returns existing state; one handler per path.
- `removeResourceHandler` is called before `CoapEndpoint.close()` (and before `AndroidGoldenGateRuntime.closeResources` destroys endpoint/stack/bridge) during both normal shutdown and rollback. Do not leave handlers for `GG_CoapEndpoint_Destroy` to silently drop, because source destroy does not run JNI wrapper cleanup.
- If registration succeeded but teardown removal fails, record the stale `handlerNativeReference`/path and do not consider teardown clean; close endpoint only after best-effort removal. Do not reuse stale references.
- All observation consumer jobs are cancelled on session disconnect/rollback; any pending metadata is dropped; no cross-session delivery.
- Runtime restart/reconnect creates new endpoint/handler only if observation remains explicitly enabled; old handler/observer must be disposed first.
- Single GATT owner unchanged: registration is on existing runtime endpoint; no new `connectGatt`, no second owner token, no `detachSession`/`attachSession` changes.

## 8. Malformed / Hostile Request Handling

- Native CoAP parser drops invalid datagrams before dispatch (`gg_coap_endpoint.c:913-925`); observer never sees them.
- If native dispatches a syntactically valid request with unknown/unexpected method, options, or path:
  - path/payload extraction must be bounded and exception-safe;
  - unknown method → fixed 4.05 Method Not Allowed response (or configured safe code);
  - unknown/malformed option conversion → never read raw option values into logging; return 5.00/4.05 safely through handler wrapper; increment counter;
  - never throw across JNI (exception behavior is UNKNOWN/assert risk);
  - never log payload/option contents.
- Handler/queue failures must not affect outgoing GET path or session state; observations are drop-only diagnostics.
- Rate limit/aggregate logs: first N events logged, then summary counters periodically; prevents logcat flooding from unexpected traffic.
- Note native path matching is prefix-based; register exact observed path and treat any unexpected extra URI segments as observation-only, not as accepted application command.

## 9. Test and Verification Plan (Future, Not Executed in Phase 11)

### 9.1 Unit / JVM tests

- Contract tests verifying class names/method descriptors/registration result behavior with a mock/fake endpoint (no native required).
- Observer handler returns immediate fixed response; never throws; preserves response code policy; never blocks (virtual-time/coroutine test).
- Bounded queue overflow increments drop count without blocking; sensitive payload bytes never enter observation/logging model.
- Lifecycle tests: default disabled registers nothing; enable registers exactly `"events"`; disable/unregister called once; duplicate enable is idempotent; teardown order unregister → endpoint close; stale callback after disable returns safe response without enqueue.
- Filter group configuration test documents chosen group and does not change existing filter behavior.
- Existing regression tests: `Inspire3GoldenGateSessionHostTest`, `Inspire3CoapSessionTest`, `CoapRequestLifecycleTest`, `CoapResponseClassificationTest`, `CoapObservationStoreTest`, `CoapReadOnlyProbeTest`; no existing test modified in Phase 11.

### 9.2 Instrumented/native verification (future, against shipped `libxp.so`)

- Verify `FindClass("...ResourceHandlerInvoker")`, constructor/invoke signatures resolve; `addResourceHandler` returns success; duplicate register rejected in Kotlin map; `removeResourceHandler` returns success and releases refs.
- Inject/trigger a synthetic or recorded inbound `/events` request only in an approved test harness, verify callback thread is GG Loop thread, verify handler does not stall loop (measure iteration time), verify handler exception wrapper returns safe response without crash, verify no handler leaked after teardown.

### 9.3 Physical-device passive observation (requires explicit approval; not Phase 11)

- Use existing BOOTSTRAP/DTLS single-GATT-owner session only; observation feature default off then explicitly enabled for the test; register only `"events"`.
- Do not send experimental writes, OTA/DFU, pairing/auth/DTLS changes, or second GATT connection.
- Observe tracker-initiated `/events` after session setup; record method, path, request code, payload length, response code returned by observer; no payload content logging; verify normal sync/GET behavior and session cleanup.
- Confirm whether response code choice (4.04 vs official 2.04) affects device; if it does, do not silently mimic 2.04 — document and decide separately.
- Compare with repository capture (`phase17/E1_E2_RESULTS.md:52,74-79`; frame 10 `POST /events` 6 bytes, decoded `EventSet` `RSET` per §5.2 of audit) and Fitbit Air findings only as comparison, not as Inspire 3 truth.

## 10. Completion Criteria for This Design

- [x] Preserves existing single-GATT-owner architecture and existing Golden Gate session.
- [x] No second GATT connection; no DTLS key/auth/pairing changes; no endpoint behavior changes for default-off path.
- [x] Default disabled; no speculative endpoints; only observed `"events"` path allowed when explicitly enabled.
- [x] Safe metadata logging; no payload/secrets logging; malformed-safe; non-blocking GG loop handler.
- [x] Callback registration/unregistration/cancellation lifecycle defined.
- [x] Raw observation callback explicitly separated from future application event handler.
- [x] Future test matrix defined; no active probing or production edits in Phase 11.
