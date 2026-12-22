# BlueBit Phase 15 — Decision Report

**Date:** 2026-12-21

## 1. Decision

**CONDITIONAL GO** for a future observational `/events` integration.

The Phase 15 production resource-handler component is **ready and reusable** at the native binding, dispatch, exception-containment, and endpoint-lifecycle layers:

- The production JNI classes match the verified native descriptors.
- Native dispatch reaches the production `ResourceHandlerInvoker` and a production `ResourceHandler` (no test-only shim).
- Responses, exception recovery, diagnostics, duplicate/path validation, ownership/GC, unregister, detach, and close are verified.
- All 43 emulator cases pass (28 preserved Phase 14 cases + 15 new Phase 15 cases).
- No production `/events` registration or event processing exists; the capability is opt-in only.

It is **not yet ready to enable observational `/events` in the production session** without the next integration step and remaining constraints below.

## 2. Evidence Supporting Readiness

| Area | Evidence |
|---|---|
| Native binding parity | `javap` verified exact descriptors for `ResourceHandlerInvoker.<init>(ResourceHandler)V`, `invoke(RawRequestMessage)OutgoingResponse`, `RawRequestMessage(Method, LinkedList, byte[])`, `OutgoingResponse`/`BaseResponse`/`OutgoingMessage`/`Message` getters, `ResponseCode`, body classes |
| Production dispatch | Native `GG_CoapEndpoint_OnRequest` → production `ResourceHandlerInvoker` → production `IntegrationResourceHandler`; emulator `synthetic_post_events_rset` returned 2.04 and exact payload bytes |
| Raw wire path | Captured 22-byte frame `4402000000003C2FB66576656E7473FF08F4CACD9307` → handler → native response `6444000000003C2FFF2A` |
| Exception containment | Runtime/IllegalState/invalid response/body/code/option/blockwise failures return 5.00; subsequent valid request returns 2.04; sanitized diagnostics only |
| Lifecycle | Unregister → detach → close; duplicate close/unregister safe; close during active callback safe; close from callback rejected; 10 create/destroy cycles |
| Ownership | Handler retained while registered; WeakReference clears after unregister even with handle retained; native `DeleteGlobalRef` verified by GC test |
| Filter mapping | `NONE→0`, `GROUP_1→1`, `ALL→0` verified against native filter behavior (2.04 vs 4.01) |
| Regression | Original 28 Phase 14 cases all pass; desktop baseline unchanged (303 tests, same 4 P6ConnectorTest failures) |

## 3. Remaining Blockers Before Enabling Production Observational `/events`

1. **Session wiring does not exist yet.** `CoapEndpoint` is owned privately by `AndroidGoldenGateRuntime` in `BlueBitApp/app/src/androidMain/kotlin/bluebit/fitbit/session/AndroidInspire3CoapSessionHost.kt:117-316`; the production session has no API to register a handler on its endpoint after startup/DTLS readiness. Phase 15 deliberately did not add one.
2. **No physical Inspire 3 validation.** Emulator-only tests prove binding and native dispatch behavior, not physical firmware/BLE/DTLS behavior or tracker-initiated request timing.
3. **Observation handler contract not yet implemented.** A future `/events` observer must be synchronous, short-running, sanitized (method/URI/CoAP code/payload length only), must not decode payload or trigger device operations, and must return deterministic 2.04/4.05 responses.
4. **Native lifecycle constraints remain mandatory.**
   - Teardown must unregister handlers → detach → close the attached endpoint before its peer.
   - Close/unregister failure retains tracking and blocks destroy; callers must handle `CoapResourceHandlerException`.
   - Blockwise autogeneration remains rejected because native `block_source` global-reference cleanup is missing; observational responses must stay non-blockwise.
   - Native null-response recovery does not exist if production invoker is bypassed.
5. **Event semantics remain intentionally out of scope.** No RSET decoding, WRS/BSNC handling, `/eventsSecure`, or device operations were implemented or validated on Inspire 3.

## 4. Recommended Next Engineering Step

Implement a disabled-by-default observational hook in the existing Golden Gate session/runtime:

1. Add a narrowly scoped registration seam on `AndroidGoldenGateRuntime` (or its shared session interface) that can register a handler on the **existing** `CoapEndpoint` only after readiness, without creating a second GATT connection, Golden Gate session, or DTLS configuration.
2. Default the feature off; no `/events` path should be registered unless an explicit diagnostic/observation flag is enabled.
3. Implement an observation-only `ResourceHandler` that:
   - logs only sanitized method, URI path, CoAP response code, and payload length (no payload content/secrets),
   - returns deterministic 2.04 Changed (or 4.05 for GET/PUT/DELETE as appropriate),
   - performs no device operation, no payload decode, and no blocking work on the GG RunLoop thread.
4. Ensure session shutdown follows unregister → detach → close of the attached endpoint before `Stack`/`Bridge` close, with failure handling surfaced safely.
5. Re-run the full Phase 15 emulator suite and add a disabled-by-default session-level test; then perform a passive physical Inspire 3 capture with explicit user authorization, no active probes, and no re-pairing/reset.

## 5. Go / No-Go Summary

- **GO:** Continue to a controlled observational `/events` integration phase using the production registration API and existing session architecture.
- **NO-GO:** Enabling `/events` in the production session today, decoding event payloads, implementing WRS/BSNC, triggering device operations, claiming physical Inspire 3 compatibility, or claiming blockwise handler safety.

No commits or pushes were performed in Phase 15.
