# BlueBit Phase 10 — Implementation Plan

**Date:** 2026-12-21  
**Status:** Research-only. **No production code was modified.**  
**Decision:** No implementation change is approved for Phase 10; the current architecture does not support unsolicited device-initiated CoAP messages, and the only native hook is unverified and unimplemented.

## 1. Executive Decision

The audit and event-flow analysis establish:

1. BlueBit's production Kotlin code supports only client-initiated CoAP requests and responses (`AndroidGoldenGateRuntime.get`, `CoapEndpoint.sendRequest`, `SingleCoapResponseListener`).
2. There is no application-level inbound CoAP event pipeline. `Inspire3GoldenGateRuntime`, `Inspire3CoapSessionHost`, and `Inspire3BootstrapTransport` expose no event callback (`Inspire3GoldenGateSessionHost.kt:17-36`; `Inspire3CoapSession.kt:41-45,77-85`).
3. `CoapEndpoint.addResourceHandler` is declared as a JNI method (`CoapEndpoint.kt:54`) but never called; `ResourceHandler` is an empty interface (`ResourceHandler.kt:3`); no `ResourceHandler` implementation or inbound request dispatcher exists.
4. `CoapGroupRequestFilter` is attached in mode `NONE` and never reconfigured (`CoapEndpoint.kt:30,44-48`; `CoapGroupRequestFilter.kt:21-25`); its native semantics for inbound requests are unverified.
5. An actual Inspire 3 BOOTSTRAP capture in the repository records tracker→phone POST `/events` (phone `2.04 Changed`) and `/md/3d02` (phone `4.01 Unauthorized` ×2) (`phase17/E1_E2_RESULTS.md:48-53`; `phase17/out/e1_message_table.csv:3,8,10`; `DECRYPTION_REPORT.md:183`). This proves device-initiated CoAP exists on Inspire 3, but only on the official-phone session.
6. No Inspire 3 capture or test in the repository establishes `/eventsSecure`, `wrs-`/`wrs+`, `bsnc`, `rset`, wrist-state notifications, background sync notifications, or secure event authentication; those are prior Fitbit Air findings only.
7. Current tests: `./gradlew.bat :app:desktopTest --console=plain` ran 303 tests with 4 failures in `P6ConnectorTest` (`P6ConnectorTest.kt:219,243,275,348`); relevant CoAP/session test suites passed. Historical `research/p6/TEST_RESULTS.md` (186 tests, 0 failed) is not current verification.

**Why no implementation change now:** adding `/events` or `/eventsSecure` handlers, calling `addResourceHandler` with a guessed contract, or changing CoAP filter/session behavior would be speculative and would violate the Phase 10 restrictions (no speculative endpoints or event handlers, no pairing/auth/GATT-owner/DTLS/CoAP-endpoint behavior changes).

## 2. Smallest Safe Change — Only If Evidence Later Requires It

The smallest safe future change is **not a handler addition**. It is a two-gate, observation-only sequence:

### Gate 0 — Establish native contract (offline, read-only)

**Objective:** determine whether the native CoAP binding actually exposes inbound requests to Kotlin and what `ResourceHandler` must implement.

Activities:
- Inspect `libxp.so` / upstream GoldenGate native symbols for `Java_com_fitbit_goldengate_bindings_coap_CoapEndpoint_addResourceHandler` and `removeResourceHandler` (`Reports/inspire3-gattlink-native-analysis.md:100-120` confirms symbols exist).
- Determine expected `ResourceHandler` callback methods, argument meanings (`str`, `ResourceHandler`, `Byte`), and `CoapGroupRequestFilterMode.NONE` behavior.
- Record findings in a research note; no Kotlin code change.

**Exit criterion:** documented native contract. If no non-speculative contract can be established, stop; remain research-only.

### Gate 1 — Passive physical-device observation (explicit device-test approval required)

**Objective:** determine whether the existing BlueBit stack receives a tracker-initiated `/events` POST after the session is established.

Activities:
- Use the existing single-GATT-owner session (`Inspire3GoldenGateSessionHost` / `AndroidGoldenGateRuntime`) without adding handlers.
- Observe whether the native `CoapEndpoint`/`Stack` logs or callback surfaces an inbound request; do not send state-changing writes, open a new GATT connection, modify pairing/auth, or alter DTLS keys.
- Confirm against the known Inspire 3 capture flow (`/events` tracker→phone POST, phone `2.04`).
- Compare with prior Fitbit Air findings but do not assume they apply.

**Exit criterion:** evidence that BlueBit's stack does or does not receive an unsolicited `/events` request. If not, stop; remain research-only.

### Gate 2 — If and only if Gates 0 and 1 pass

**Smallest proposed code change (not applied in Phase 10):**

- Add a default-off, observation-only inbound CoAP callback seam at the native `CoapEndpoint` boundary with an explicit `ResourceHandler` implementation matching the verified native contract.
- Add one optional listener on `Inspire3GoldenGateRuntime` / `Inspire3CoapSessionHost` for decoded inbound requests **without** endpoint-specific logic beyond the path actually observed.
- Register the handler only when explicitly enabled; default behavior must remain unchanged.
- Preserve the single-GATT-owner model: no new GATT connections; route lifecycle cleanup through `Inspire3GoldenGateSessionHost.rollback()` / `rollbackTransport()` and `Inspire3CoapSession.disconnect()`.
- Add tests for dispatch, ordering, concurrent client requests + inbound message, lifecycle teardown, malformed input, and single-owner preservation.

**If the native contract cannot support callback delivery, or physical observation does not show inbound requests reaching BlueBit, do not implement Gate 2.** In that case Phase 10 remains documentation/research only.

## 3. What Must Not Be Done

| Prohibited action | Reason |
|---|---|
| Add `/events` or `/eventsSecure` endpoint handlers now | No Inspire 3 evidence that BlueBit receives them; violates no-speculative-handlers rule |
| Call `CoapEndpoint.addResourceHandler` with a guessed/empty `ResourceHandler` | `ResourceHandler` has no methods; native contract unverified; would be speculative |
| Change `CoapGroupRequestFilterMode` or filter attachment behavior | Native semantics unverified; modifying could alter request delivery |
| Modify pairing, authentication, DTLS config/keys, GATT ownership, or Golden Gate session establishment | Explicit Phase 10 restrictions |
| Add a second GATT connection or bypass `Inspire3PairingTransportOwner` | Violates single-GATT-owner architecture (`Inspire3CoapSession.kt:159-195,390-455`; `AndroidInspire3CoapSessionHost.kt:66-90`) |
| Change existing CoAP endpoint behavior or OTA/DFU paths | Explicit Phase 10 restrictions |
| Claim emulator/synthetic results as physical-device functionality | Phase 6/10 evidence separation requirement |
| Commit or push changes | Explicit task restriction |

## 4. Affected Components (If Gate 2 Ever Approved)

| Component | File | Proposed minimal touch | Contract / risk |
|---|---|---|---|
| Native CoAP endpoint binding | `BlueBitApp/app/src/androidMain/kotlin/com/fitbit/goldengate/bindings/coap/CoapEndpoint.kt` | Add explicit inbound-listener registration using verified JNI contract | Must not change `sendRequest`/existing response behavior for default-off state |
| Resource handler contract | `BlueBitApp/app/src/androidMain/kotlin/com/fitbit/goldengate/bindings/coap/handler/ResourceHandler.kt` | Implement only methods confirmed by native contract | Interface currently empty (`ResourceHandler.kt:3`); unknown native expectations |
| Runtime interface | `BlueBitApp/app/src/commonMain/kotlin/bluebit/fitbit/session/Inspire3GoldenGateSessionHost.kt` | Optional inbound-request callback, default null/off | Must not affect `start`/`onNotification`/`get`/`close` behavior when disabled |
| Android runtime | `BlueBitApp/app/src/androidMain/kotlin/bluebit/fitbit/session/AndroidInspire3CoapSessionHost.kt` | Wire optional callback through existing runtime; cleanup on `close()` | Preserve `onNotification` and request path |
| Session host / session | `BlueBitApp/app/src/commonMain/kotlin/bluebit/fitbit/session/Inspire3GoldenGateSessionHost.kt`, `Inspire3CoapSession.kt` | Optional observation listener; teardown with rollback/disconnect | Preserve single ownership and auth gating |
| Pairing handler | `BlueBitApp/app/src/androidMain/kotlin/bluebit/fitbit/Inspire3PairingHandler.kt` | No change expected; continues routing raw notifications | Do not alter attach/detach, reset handshake, or GATT ownership |
| Tests | Existing relevant desktop tests + new unit tests | Add default-off dispatch/cleanup/concurrency tests; no Android JNI verification on desktop | Current suite has 4 unrelated failures in `P6ConnectorTest`; do not mask them |

## 5. Verification Plan (If Gate 2 Is Ever Implemented)

1. **Unit tests (desktopTest):**
   - Default listener `null` preserves all current behavior.
   - Inbound event callback delivery on a mocked native/runtime seam.
   - Concurrency: inbound message while an outgoing request is pending; multiple concurrent requests; ordering/backpressure expectations.
   - Lifecycle: shutdown/disconnect cancels and clears any inbound handler; single-GATT owner remains intact.
   - Malformed/unknown-event behavior fails safely without crashing.
2. **Existing tests relevant to change:**
   - `Inspire3GoldenGateSessionHostTest` (12 tests)
   - `Inspire3CoapSessionTest` (19 tests)
   - `CoapRequestLifecycleTest` (6 tests)
   - `CoapResponseClassificationTest` (8 tests)
   - `CoapObservationStoreTest` (4 tests)
   - `CoapReadOnlyProbeTest` (15 tests)
   - Plus `P6ConnectorTest` status must be recorded (currently 4 failures; do not claim green).
3. **Physical-device validation (only with explicit approval):**
   - Existing BOOTSTRAP session, passive observation of `/events`; no state-changing writes, no OTA/DFU, no pairing/auth changes, no second GATT owner.
   - Verify payload semantics separately before adding any endpoint-specific decoding.
   - Document emulator vs physical-device distinction; never claim physical-device behavior from unit tests.

## 6. Current Phase 10 Verification Status

- Source audit: read-only inspection of files listed in `PHASE10_CODE_AUDIT.md`.
- Test execution: actually ran `./gradlew.bat :app:desktopTest --console=plain` from `BlueBitApp` on 2026-12-21; **303 tests completed, 4 failed** (`P6ConnectorTest.kt:219,243,275,348`). Relevant CoAP/session suites passed (12+19+4+4+6+8+4+15 tests).
- Historical `research/p6/TEST_RESULTS.md` (186 tests, 0 failed, 2026-11-04) is recorded separately as historical, not current verification.
- No production code modified; no commits or pushes performed; all Phase 10 safety restrictions respected.

## 7. Completion Criteria for Phase 10

- [x] Complete receive path traced from BLE Gattlink notification through Bridge/RxSource/native stack/CoapEndpoint and application session.
- [x] Existing event-related code and documentation inspected.
- [x] Actual Inspire 3 capture evidence separated from Fitbit Air research evidence.
- [x] Test coverage gaps identified.
- [x] Current test execution recorded (including exact failures and historical/current distinction).
- [x] Three deliverables created: `PHASE10_CODE_AUDIT.md`, `PHASE10_EVENT_FLOW.md`, `PHASE10_IMPLEMENTATION_PLAN.md`.
- **No implementation change required at this time; recommended next action is native contract verification + passive physical-device observation before any code change.**
