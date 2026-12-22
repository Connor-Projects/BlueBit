# BlueBit Phase 11 — Decision Report

**Date:** 2026-12-21  
**Status:** Research and design phase complete. No production Kotlin/native code or tests modified; no device probes; no commits/pushes.

## 1. Bottom-Line Decisions

| Question | Decision | Basis |
|---|---|---|
| Is native resource registration supported? | **YES — conclusively supported.** | `libxp.so` exports `CoapEndpoint.addResourceHandler`/`removeResourceHandler`; adjacent GoldenGate source implements them; `GG_CoapEndpoint` dispatches requests separately from responses with path matching, method flags, filters, handler invocation, and response generation. |
| Can BlueBit integrate a Kotlin `ResourceHandler`? | **YES technically, but NOT as a drop-in call to current stubs.** | Native requires exact `ResourceHandlerInvoker` class/constructor/invoke descriptors plus `RawRequestMessage`/`OutgoingResponse`/builder body classes; BlueBit has only an empty `ResourceHandler`, an unused private JNI declaration, no server data classes/invoker, RxJava3 vs upstream RxJava2 mismatch, filter enum/init mismatch, and missing handler lifecycle map/cleanup. |
| Should Phase 11 implement anything? | **NO-GO for production code now. Research/design only.** | Missing evidence: no passive physical-device confirmation that inbound `/events` reaches BlueBit's own handler; handler exception/response behavior and thread timing unverified; upstream `CoapEndpoint.close()`/native destroy does not clean up JNI handler refs unless explicit unregister is done. |
| Is a future implementation feasible? | **Conditional GO after binding parity and passive device validation.** | Native supports it; official app demonstrates registration (`GoldenGateCommandHandler.java:283-407`, including `events` with GROUP_1); minimal observation-only design defined in `PHASE11_INBOUND_EVENT_DESIGN.md`. |
| Are the 4 P6ConnectorTest failures related? | **NO relation to native CoAP or Phase 9; no production change needed.** | They are deterministic stale test expectations assuming probe+submit (SN 3) after login, while current connector uses submit-first (next send SN 2). See `PHASE11_TEST_FAILURE_ANALYSIS.md`. |

## 2. Native Support Findings (Summary)

- **`addResourceHandler` is implemented natively** at `G:/Dev/fitbit-air-notification-bridge/platform/android/goldengate/GoldenGateBindings/src/main/cpp/coap/jni_gg_coap_server.cpp:274-331` and exported in `BlueBitApp/app/src/androidMain/jniLibs/arm64-v8a/libxp.so` as `Java_com_fitbit_goldengate_bindings_coap_CoapEndpoint_addResourceHandler` (`nm -D`, 540-byte function at `0x263c4`).
- **Current BlueBit call sites: none.** `CoapEndpoint.kt:33,54,61` only declares private externals; `ResourceHandler.kt:3` is empty; grep finds no `addResourceHandler` call in `BlueBitApp/app/src`. The official app does call it for `md/3d02`, `md/1802`, `sb/reply`, `sb/delete-records`, `events`, `sync/request`, and `eventsSecure` (`Decoded/Fitbit-base/sources/com/fitbit/goldengate/commands/GoldenGateCommandHandler.java:283-407`).
- **Inbound requests are dispatched separately from responses:** `GG_CoapEndpoint_PutData` classifies by CoAP code class (`xp/coap/gg_coap_endpoint.c:913-951`): request → `GG_CoapEndpoint_OnRequest`; else → `GG_CoapEndpoint_OnResponse` (pending request token match). Missing path → native 4.04 (`gg_coap_endpoint.c:781-794`); JNI registers `ALLOW_ALL | GROUP(group)` (`jni_gg_coap_server.cpp:45-50`), so native method filter passes standard methods and Kotlin handler decides response.
- **Exact JNI contract:** native finds/instantiates `com.fitbit.goldengate.bindings.coap.handler.ResourceHandlerInvoker` with constructor `(Lcom/fitbit/goldengate/bindings/coap/handler/ResourceHandler;)V` and calls `invoke(Lcom/fitbit/goldengate/bindings/coap/data/RawRequestMessage;)Lcom/fitbit/goldengate/bindings/coap/data/OutgoingResponse;` (`jni_gg_coap_common.h:99-101`; `jni_gg_coap_server.cpp:71-110`). Handler methods are upstream `onGet/onPost/onPut/onDelete(IncomingRequest, OutgoingResponseBuilder): Single<OutgoingResponse>` (`ResourceHandler.kt:51-98`).
- **Handler data:** method, options, payload via `RawRequestMessage`/`IncomingRequest`; URI path only via `URI_PATH` options; **no source/peer context** (`transport_metadata` unused, `jni_gg_coap_server.cpp:133-134`).
- **Execution model:** callback runs on the GG Loop thread (`jni_gg_loop.cpp:13-38,77-80`); `ResourceHandlerInvoker.invoke` calls `blockingGet()` (`ResourceHandlerInvoker.kt:55-62`); native async responder flag is not set (`jni_gg_coap_server.cpp:45-50`). Handler must return promptly without blocking.
- **Response codes:** `ResponseCode(responseClass: Byte, detail: Byte)` mapped to wire code by JNI (`jni_gg_coap_common.cpp:733-777`); ACK response reuses request message ID/token (`jni_gg_coap_server.cpp:193-223`). Default builder 2.01 (`OutgoingResponseBuilder.kt:11`); `BaseResourceHandler` default 4.05 (`BaseResourceHandler.kt:16-36`).
- **Lifecycle/JNI refs:** native stores `NewGlobalRef(handler)` (`jni_gg_coap_server.cpp:309`); removes it on cleanup after unregister (`23-30,338-355`); upstream Kotlin map guards duplicates (`CoapEndpoint.kt:51,107-150`). **Caveats:** upstream `CoapEndpoint.close()` clears map without per-path native remove (`CoapEndpoint.kt:188-197`, clear at `191`); `GG_CoapEndpoint_Destroy` frees handler nodes only (`gg_coap_endpoint.c:1204-1210`); `block_source` global ref is not deleted in wrapper cleanup (`jni_gg_coap_server_block.cpp:262-266`). Future BlueBit integration must explicitly unregister every handler before endpoint close and avoid autogenerate blockwise in observation mode.
- **Exception behavior:** source `GG_ASSERT(outgoing_response_object)` (`jni_gg_coap_server.cpp:103,155`; `gg_port.h:143-145`); compiled binary dispatch routine includes `ExceptionCheck/ExceptionDescribe/ExceptionClear` (`libxp.so` around `0x267f0-0x26820`), but exact returned response after a handler exception is **UNKNOWN**. Design wraps handler so it never throws and returns a safe response.

## 3. Kotlin Integration Feasibility and Gaps

| Gap in current BlueBit | Evidence | Required future work |
|---|---|---|
| `ResourceHandler` is an empty interface | `BlueBitApp/app/src/androidMain/kotlin/com/fitbit/goldengate/bindings/coap/handler/ResourceHandler.kt:3` | Implement 4 methods matching upstream contract (or adapter chosen with exact JNI descriptors) |
| Missing `ResourceHandlerInvoker` | glob finds only `ResourceHandler.kt`; native expects exact class name at `jni_gg_coap_common.h:32` | Port/implement `ResourceHandlerInvoker` with constructor `(ResourceHandler)` and `invoke(RawRequestMessage): OutgoingResponse`; native will `FindClass` it |
| Missing server data classes | BlueBit `coap/data/` lacks `IncomingRequest`, `RawRequestMessage`, `OutgoingResponse`, `OutgoingResponseBuilder`; BlueBit `IncomingBody.kt:3-5` returns `ByteArray`, upstream `IncomingBody.kt:19` returns `Single<Data>` | Add/adapt exact native-required classes/descriptors; do not guess missing signatures |
| No public registration API/map/lifecycle | `CoapEndpoint.kt:33,54,61,135-144`; no `resourceHandlerMap`; `Endpoint.kt:6-8` only `responseFor` | Add synchronized `resourceHandlerMap`, public add/remove methods, duplicate guard, unregister-before-close |
| Filter enum/init mismatch | BlueBit `CoapGroupRequestFilterMode.kt:3-7` = `NONE(0)/GROUP_1(1)/ALL(2)`; `CoapGroupRequestFilter.kt:18-25` initializes `NONE`; upstream = `GROUP_0..GROUP_4`, initializes `GROUP_1` (`CoapGroupRequestFilter.kt:27-30,Mode.kt:10-16`); handler default group `GROUP_0` (`CoapEndpointHandlerConfiguration.kt:9`); official `events` uses `GROUP_1`, `eventsSecure` uses `GROUP_0` (`GoldenGateCommandHandler.java:357,394`) | Reconcile enum names/values and filter initialization semantics before registering handlers; note native filter group 0 = pass-all (`gg_coap_filters.c:56-62`) |
| RxJava2 vs RxJava3 | Upstream uses `io.reactivex.Single`; BlueBit androidMain has `io.reactivex.rxjava3` (`app/build.gradle.kts:45-49`) | Explicitly choose port upstream with RxJava2 dependency or adapt invoker/interface to available types while preserving native-visible descriptors; with approval only |
| Threading/exception safety | Handler runs on GG Loop thread and `blockingGet` blocks it; exception response UNKNOWN | Observation handler must return synchronously, never block/throw; bounded non-blocking queue; default off |

**Conclusion:** Kotlin integration is technically feasible and the native contract is established, but current BlueBit stubs cannot be used directly. A binding-parity implementation is required first, followed by tests. No production implementation was made in Phase 11 per restriction.

## 4. Inspire 3 Evidence Status

- **Confirmed capture evidence:** Inspire 3 BOOTSTRAP capture has `POST /events` tracker→phone (frame 10, 6-byte payload) answered `2.04 Changed` by official phone (frame 11); `POST /md/3d02` tracker→phone (frames 15/17, 32 bytes) answered `4.01` by official phone (frames 16/18) — `prototype_analysis/phase17/E1_E2_RESULTS.md:48-53,74-79`; `phase17/out/e1_message_table.csv:3-4,8-11`; `DECRYPTION_REPORT.md:177-183`.
- **Payload decode:** raw `/events` payload `08 f4 ca cd 93 07` decodes under official `EventSet.Set` schema (`EventSet.java:67-70,183,205-212`; field 1 repeated int32) to varint `1920165236 = 0x72736574 = "rset"`, matching official `Event.RSET(1920165236)` (`Event.java:13-21,53-66`). This is a capture-plus-official-schema inference; repository report `DECRYPTION_REPORT.md:215` says payload formats were not parsed, and no live BlueBit decode/hardware confirmation exists.
- **Not confirmed on Inspire 3:** `/eventsSecure`, `WRS_ON`/`WRS_OFF`, `BSNC`, `rset` beyond this single capture exchange, background sync, secure event authentication, or that BlueBit's stack receives/handles them. Fitbit Air findings remain comparison-only.
- **Not reproduced on physical device with BlueBit:** no repo evidence/test records BlueBit receiving `/events` or executing a handler callback.

## 5. Evidence Still Missing Before Implementation

1. **Physical-device passive observation under BlueBit's own stack:** confirm tracker-initiated `/events` arrives at BlueBit's `CoapEndpoint`/handler after established BOOTSTRAP/DTLS single-GATT session, without changing device state.
2. **Runtime behavior of BlueBit's shipped `libxp.so`:** exact source commit/build equivalence; handler registration success, callback timing, exception path/response code, teardown/global-ref cleanup on the actual binary.
3. **Response-code impact:** whether returning observation-only 4.04/4.05 vs official 2.04 changes device behavior; test/observe before choosing.
4. **Payload/schema confirmation:** decode of `/events` RSET is schema-inferred; confirm full event payload semantics and whether other events exist on Inspire 3 before any application-level event handling.
5. **Rx dependency/port decision:** exact upstream binding source port vs minimal adapter; keep JNI class/method descriptors exact.

## 6. Recommended Next Engineering Step

**No implementation in Phase 11. Recommended next step (separate approved phase):**

1. **Binding-parity spike in an isolated diagnostic/test surface (no production endpoint, no device writes):**
   - port/inspect the required server-side Kotlin classes (`ResourceHandlerInvoker`, `ResourceHandler` methods, `RawRequestMessage`, `IncomingRequest`/`IncomingBody`, `OutgoingResponse`/builder/body classes) with exact JNI descriptors;
   - decide RxJava2 port vs adapter using existing RxJava3; compile and test constructors/method descriptors against a fake/JNI test harness;
   - add `CoapEndpoint` resource map + public add/remove + explicit unregister-before-close;
   - reconcile `CoapGroupRequestFilterMode`/default group with native semantics;
   - add unit tests for handler response mapping, non-blocking behavior, duplicate registration, lifecycle cleanup, exception wrapper (never throw across JNI).
2. **After binding-parity tests pass, request explicit approval for a passive physical-device observation** using `PHASE11_INBOUND_EVENT_DESIGN.md` (default-off, only `"events"`, existing single-GATT/BOOTSTRAP session, no device operations, metadata-only logging).
3. **Only after device confirmation**, decide whether a future application event handler (RSET/other events) is warranted; do not add `/eventsSecure` or other speculative paths.

**Phase 11 verdict: Native resource registration supported; Kotlin integration feasible but not safe with current stubs; implementation deferred — research/design complete.**
