# BlueBit Phase 10 — Event Flow Analysis

**Date:** 2026-12-21  
**Scope:** Read-only trace of the BlueBit production and diagnostic receive paths, event-related code, and actual Inspire 3 capture evidence. No production code was modified.

## 1. Executive Summary

BlueBit's current Kotlin stack has **no application-level event pipeline for unsolicited, device-initiated CoAP messages**. Raw Gattlink notifications are passed through to the native GoldenGate stack (`Bridge` → `RxSource` → `Stack`), and CoAP is used only through `CoapEndpoint.sendRequest` for client-initiated requests. There is no `ResourceHandler` implementation, no call to `CoapEndpoint.addResourceHandler`, no `/events` or `/eventsSecure` route, and no event listener in the session host or runtime interfaces.

An actual Inspire 3 BOOTSTRAP capture in the repository shows the tracker does send device-initiated CoAP POSTs (`/events` → phone `2.04 Changed`; `/md/3d02` → phone `4.01 Unauthorized` ×2), but this is official-phone capture evidence, not BlueBit handling evidence. No Inspire 3 capture in the repository shows `/eventsSecure`, `wrs-`/`wrs+`, `bsnc`, or `rset`.

## 2. End-to-End Flow Diagram

```
[Inbound raw Gattlink notification — existing BLE owner only]
Inspire3PairingHandler.onCharacteristicChanged (ABBAFF02 / GATTLINK_TRANSMIT)
  BlueBitApp/app/src/androidMain/kotlin/bluebit/fitbit/Inspire3PairingHandler.kt:352-400
      if sessionNotificationSink != null:
          -> sessionNotificationSink(value)                         (lines 358-361)
      else:
          -> reset-handshake / frame-dump path                      (lines 363-398)
                     |
                     v
Inspire3GoldenGateSessionHost.initialize attaches sink:
  onNotification = { data -> createdRuntime.onNotification(data) }
  BlueBitApp/app/src/commonMain/kotlin/bluebit/fitbit/session/Inspire3GoldenGateSessionHost.kt:177-183
                     |
                     v
AndroidGoldenGateRuntime.onNotification
  BlueBitApp/app/src/androidMain/kotlin/bluebit/fitbit/session/AndroidInspire3CoapSessionHost.kt:243-246
      bridge == null -> silent return (no buffer)
      bridge != null -> bridge.receiveFromBle(data)
                     |
                     v
Bridge.receiveFromBle
  BlueBitApp/app/src/androidMain/kotlin/com/fitbit/goldengate/bindings/Bridge.kt:53-65
      !isReady -> logs/drops
      isReady  -> onRxData(data) (empty lambda in production) + rxSource.receiveData(data)
                     |
                     v
RxSource.receiveData JNI
  BlueBitApp/app/src/androidMain/kotlin/com/fitbit/goldengate/bindings/io/RxSource.kt:28-36
                     |
                     v
native libxp.so Stack (DSNG: Gattlink -> NIP/IPv4/UDP -> DTLS -> CoAP)
  Stack.create JNI params: BlueBitApp/app/src/androidMain/kotlin/com/fitbit/goldengate/bindings/stack/Stack.kt:28-70
  DSNG descriptor: BlueBitApp/app/src/androidMain/kotlin/com/fitbit/goldengate/bindings/stack/DtlsSocketNetifGattlinkStackConfig.kt:8-29
  Top-port DataSinkDataSource: Stack.kt:74-83
                     |
                     v
CoapEndpoint attached to stack (CoapEndpoint.kt:78-100; attach in AndroidInspire3CoapSessionHost.kt:188-207)
  requestFilter = CoapGroupRequestFilter() initialized to NONE (CoapEndpoint.kt:30,44-48; CoapGroupRequestFilter.kt:21-25)
  NO addResourceHandler call anywhere in repository
                     |
          +----------+--------------------------------------------+
          |                                                       |
          v                                                       v
[Client-initiated request/response only]               [Unsolicited device request]
CoapEndpoint.sendRequest (CoapEndpoint.kt:104-133)      no Kotlin handler / no listener /
  -> SingleCoapResponseListener.onNext (50-63)           no inbound event API
  -> Inspire3GoldenGateRuntime.get (AndroidInspire3CoapSessionHost.kt:248-272)
  -> Inspire3GoldenGateSessionHost.sendGet (274-303)
  -> Inspire3CoapSession.getForBootstrap (273-312)
       path must be GET /sync/dump and authPrerequisitesMet must be true
       (currently always false after DTLS; Inspire3GoldenGateSessionHost.kt:234-260)
```

**Layer status:** the BLE-to-native path is implemented in Kotlin; Gattlink reassembly, NIP/IPv4/UDP, DTLS, and CoAP framing are inside the native `libxp.so` binary and are not visible as source in this repository. Native inbound-request routing is opaque/unverified.

## 3. Layer-by-Layer Analysis

### 3.1 BLE/Gattlink transport

- **Implemented:** `Inspire3PairingHandler` subscribes to `ABBAFF02` (`GATTLINK_TRANSMIT`, UUID at `Inspire3PairingHandler.kt:54`) and handles `onCharacteristicChanged` (`352-400`). When `sessionNotificationSink != null` (attached via `attachSession`, `665-673`), the value is passed to the sink and the function returns (`358-361`).
- **Implemented:** `detachSession` clears the sink (`676-682`); `disconnect` also clears sink and write-completion fields (`710-721`).
- **Fallback-only event handling:** without a session sink, the handler logs/dumps raw Gattlink traffic and handles Gattlink control bytes `RESET_REQUEST` (`0x80`) → `sendResetComplete` and `RESET_COMPLETE` (`0x81`) (`Inspire3PairingHandler.kt:63-70,374-398`). This is Gattlink reset handshake, not CoAP application events.
- **Inferred risk:** In production, `attachSession` happens before the runtime is ready (`Inspire3GoldenGateSessionHost.kt:177-183`); `AndroidGoldenGateRuntime.onNotification` returns if `bridge` is null (`AndroidInspire3CoapSessionHost.kt:243-246`) and `Bridge.receiveFromBle` drops while `!isReady` (`Bridge.kt:53-58`). Notifications in that startup window are lost. No test exercises the real callback timing.

### 3.2 NIP/UDP/DTLS delivery

- **Implemented at Kotlin boundary:** `Stack` is constructed with `DtlsSocketNetifGattlinkStackConfig` descriptor `"DSNG"` (`DtlsSocketNetifGattlinkStackConfig.kt:8-29`) and `isNode = false` (`AndroidInspire3CoapSessionHost.kt:170-177`); `Stack.create` passes local/remote `Inet4Address`/ports, `TlsKeyResolverRegistry.getResolvers()`, and Gattlink window/timeout parameters into JNI (`Stack.kt:28-70`).
- **DTLS key resolution:** registry chain is `HelloTlsKeyResolver` → `BootstrapTlsKeyResolver` (`TlsKeyResolverRegistry.kt:10-25`; resolver chain `TlsKeyResolver.kt:29-34`). `Stack.setDtlsStatusListener`/`onDtlsStatusChange` forwards native DTLS status to the session host handshake gate (`Stack.kt:105-116`; `Inspire3GoldenGateSessionHost.kt:175-186,210-260`; `Inspire3DtlsHandshake.kt`).
- **Inferred/unverified:** Gattlink reassembly, NIP/IPv4/UDP delivery, DTLS record handling, retransmission, malformed-packet handling, and message ordering are native `libxp.so` responsibilities; no Kotlin implementation or tests cover them. Repository capture evidence confirms the observed wire architecture is BLE → IPv4/UDP → DTLS → CoAP for Inspire 3 (`prototype_analysis/PROTOCOL_PROTOTYPE_REPORT.md` §1, §3; `inspire3_decryption_analysis/DECRYPTION_REPORT.md:150-206`).

### 3.3 CoAP decoding and dispatch

- **Implemented:** `CoapEndpoint` creates/attaches `CoapGroupRequestFilter` fixed at `CoapGroupRequestFilterMode.NONE` (`CoapEndpoint.kt:30,44-48`; `CoapGroupRequestFilter.kt:21-25`; `CoapGroupRequestFilterMode.kt:3-7`). The filter's `setGroupTo` is only called during initialization; no other caller exists.
- **Implemented (outgoing only):** `CoapEndpoint.sendRequest` creates a `CompletableDeferred` and a `SingleCoapResponseListener`, calls native `responseFor` (non-blockwise) or `responseForBlockwise`, and awaits one `IncomingResponse` (`CoapEndpoint.kt:104-133`). Native listener cleanup is guaranteed exactly once through `withCoapListenerCleanup` and `CoapNativeListenerCleanup` (`CoapEndpoint.kt:113-132`; `CoapRequestLifecycle.kt:6-57`).
- **Implemented:** `SingleCoapResponseListener.onNext` wraps `RawResponseMessage` (response code, options, data) in an `IncomingResponse` and completes the deferred; `onError` completes exceptionally; `onAck`/`onComplete` only log (`SingleCoapResponseListener.kt:13-69`).
- **Absent:** `CoapEndpoint.addResourceHandler(j, str, resourceHandler, b)` and `removeResourceHandler` are declared external JNI methods (`CoapEndpoint.kt:54,61`), but grep across `BlueBitApp/app/src` finds **no call to `addResourceHandler`**, no implementation of `ResourceHandler`, and `ResourceHandler.kt:3` is an empty interface (`interface ResourceHandler`). `Endpoint.kt:6-8` exposes only `responseFor(outgoingRequest)`.
- **Absent:** `IncomingResponse.kt:3-4`, `RawResponseMessage.kt:5-10`, and `CoapResponseListener.kt:5-14` model responses and per-request callbacks only; they expose no method for peer-initiated request dispatch, no request path/method field, and no event callback.
- **Unverified:** native behavior for inbound CoAP requests with no registered resource handler, `CoapGroupRequestFilterMode.NONE` semantics, native retransmission/timeout/malformed handling, and whether native could surface request-type messages to the existing `CoapResponseListener` interface.

### 3.4 Application-level event handling

- **Absent in production interfaces:** `Inspire3GoldenGateRuntime` has only `start`, `onNotification`, `get`, `close` (`Inspire3GoldenGateSessionHost.kt:17-36`). `Inspire3CoapSessionHost` has only `initialize`, `sendGet`, `shutdown` (`Inspire3CoapSession.kt:77-85`). `Inspire3BootstrapTransport` has only `getForBootstrap` (`Inspire3CoapSession.kt:41-45`).
- **Absent in production routes:** `ModelEndpointSets.inspire3` defines only `/sync/dump`, `/sync/response`, `/pair/display`, `/bond/control` (`ModelEndpoints.kt:83-140`). `FitbitResourceRegistry` likewise has no `/events` or `/eventsSecure` entries (`FitbitResourceRegistry.kt:181,201,221`).
- **Absent in production session:** `getForBootstrap` rejects non-`/sync/dump` paths before I/O (`Inspire3CoapSession.kt:273-281`), and `bootstrapPrecondition` returns `AuthUnavailable` because `authPrerequisitesMet` is always false after DTLS (`Inspire3CoapSession.kt:330-349`; `Inspire3GoldenGateSessionHost.kt:234-260`). Even client GET `/sync/dump` is not currently usable through the production session without explicit auth evidence.
- **Diagnostics only:** `FitbitGoldenGateDiagnostic.sendCoapRequest` builds outgoing requests for arbitrary method/path including POST/PUT probes (`FitbitGoldenGateDiagnostic.kt:631-651,703-711,873-885`); `CoapReadOnlyProbe.sendCoapRequest` sends outbound GET (`CoapReadOnlyProbe.kt:457-494`). Neither handles inbound events.
- **No payload decoding:** no protobuf/event payload decoder exists for `/events` or `/eventsSecure`; only response metadata/classification helpers (`CoapResponseClassification.kt`, `CoapObservationStore.kt`, `BootstrapDiagnostics.kt`).

## 4. Event-Related Code and Documentation Findings

| Finding | Status | Evidence |
|---|---|---|
| Gattlink reset handshake (`0x80`/`0x81`) | Implemented transport control, not CoAP event handling; bypassed when session sink attached | `Inspire3PairingHandler.kt:352-400,636,665-673` |
| Raw BLE notification forwarding | Implemented to native stack only; no decoded CoAP event callback | `Bridge.kt:53-65`; `AndroidInspire3CoapSessionHost.kt:243-246`; `RxSource.kt:28-36` |
| Resource handler support in Kotlin | Empty interface; JNI method declared but never called; no implementation | `ResourceHandler.kt:3`; `CoapEndpoint.kt:54,61`; grep across `BlueBitApp/app/src` |
| CoAP group request filter | Created and attached in mode `NONE`; never reconfigured | `CoapEndpoint.kt:30,44-48`; `CoapGroupRequestFilter.kt:21-25,49-53` |
| Event endpoint definitions | None in `ModelEndpointSets.inspire3` or `FitbitResourceRegistry` | `ModelEndpoints.kt:83-140`; `FitbitResourceRegistry.kt:181-221` |
| Event route strings in production source | No matches for `/events`, `/eventsSecure`, `wrs-`, `wrs+`, `bsnc`, `rset`, `WristOff`, `WristOn`, `SyncRequest`, `ResetRequest` | grep across `BlueBitApp/app/src` |
| Official app unsolicited handling | Existing official-app evidence, not BlueBit implementation | `Reports/inspire3-fitbit-auth-analysis.md:220-234` (`notificationReceiverResourceHandler`, `getUnsolicitedDataObservable`) |
| Official app event consumer | Existing official-app evidence, not BlueBit implementation | `Reports/fitbit-connection-gatt-analysis.md:223-238,261` (`EventConsumer`, `CoapEventBasedSync`) |
| Native JNI symbol availability | `CoapEndpoint.addResourceHandler` exists in `libxp.so` symbol table; contract undocumented in Kotlin | `Reports/inspire3-gattlink-native-analysis.md:100-120` |

## 5. Actual Inspire 3 Capture Flow (Repository Evidence)

### 5.1 Capture facts

From `inspire3_decryption_analysis/DECRYPTION_REPORT.md` and `prototype_analysis/phase17/`:

- Capture: `PROTOCOL_PROTOTYPE_REPORT.md:4` identifies "Fitbit Inspire 3 BLE -> IPv4/UDP/DTLS/CoAP session"; 74 CoAP messages (37 requests, 37 responses) decrypted under BOOTSTRAP (`DECRYPTION_REPORT.md:152`; `PROTOCOL_PROTOTYPE_REPORT.md` §1).
- Bootstrap window: handshake frames 5-8, application data frames 9-55, phone→tracker responses to frame 204; MobileData re-key begins at frame 56 (`DECRYPTION_REPORT.md:204-206`). All 74 decrypted messages are in inner frames 9..204, under BOOTSTRAP (`phase17/E1_E2_RESULTS.md:107`).
- Observed resource table (`phase17/E1_E2_RESULTS.md:48-53`):

| Resource | Requester → responder | Method | Status | Count |
|---|---|---|---|---|
| `/events` | tracker → phone | `0.02 POST` | `2.04 Changed` | 1 |
| `/md/3d02` | tracker → phone | `0.02 POST` | `4.01 Unauthorized` | 2 |
| `/pair/display` | phone → tracker | `0.03 PUT` | `2.04 Changed` | 2 |
| `/sync/config` | phone → tracker | `0.01 GET` | `4.01 Unauthorized` | 1 |
| `/sync/dump` | phone → tracker | `0.01 GET` | `2.05 Content` | 28 |
| `/sync/dump?t=pair` | phone → tracker | `0.01 GET` | `2.05 Content` | 1 |
| `/sync/response` | phone → tracker | `0.03 PUT` | `2.04 Changed` / `2.31 Continue` | 2 |

### 5.2 Frame-level `/events` evidence

- `prototype_analysis/phase17/out/e1_message_table.csv:3`:

```text
10,tracker->phone,22,bin:sample_frame10_client.bin,CON,2,0,2,0.02 POST,0.02 POST,/events,,00003c2f,0,,,,6
```

- Frame 10 is a tracker→phone CON `0.02 POST` to `/events`, token `00003c2f`, MID `0`, no query, payload length 6.
- `prototype_analysis/offline_poc/test_offline_poc.py:43-50` asserts frame 10 parses as `POST /events` with 6-byte payload from hex `44 02 00 00 00 00 3c 2f b6 65 76 65 6e 74 73 ff 08 f4 ca cd 93 07` (the test references `sample_frame10_client.bin`).
- `phase17/E1_E2_RESULTS.md:52,76` records phone response `2.04 Changed` for `/events`; `phase17/out/e1_message_table.csv:4` is frame 11 `phone->tracker` ACK `2.04 Changed` for token `00003c2f`.
- `DECRYPTION_REPORT.md:183,215` confirms `/events` appears once and notes its payload semantics are not yet parsed.
- `phase17/out/e1_message_table.csv:8-11` show frames 15/16 and 17/18: tracker→phone POST `/md/3d02` (32-byte payload each), both answered `4.01 Unauthorized` by the phone (`E1_E2_RESULTS.md:53,77`).
- Full observed path set has no `/eventsSecure` (`E1_E2_RESULTS.md:93`).

### 5.3 What this capture does and does not prove

**Established (Inspire 3 capture):**

- The Inspire 3 tracker initiates CoAP requests to the phone under the BOOTSTRAP DTLS session.
- Observed device-initiated requests include `POST /events` and `POST /md/3d02`.
- The official phone handles `/events` with `2.04 Changed`; it rejects `/md/3d02` with `4.01`.
- The `/events` request payload length is 6 bytes, but its contents/semantics are not decoded (`DECRYPTION_REPORT.md:215`).

**Not established:**

- No evidence that BlueBit's own stack receives or dispatches `/events`; capture is from the official phone session.
- No `/eventsSecure`, wrist-state (`wrs-`/`wrs+`), `bsnc`/`rset`, background sync notification, or secure event authentication evidence on Inspire 3 in the repository.
- No evidence about how BlueBit's native stack reacts to unsolicited requests; JNI/resource-handler path is untested and unregistered.
- Post-bootstrap `/events` under MobileData keys is out of scope of the decrypted bootstrap analysis (`PROTOCOL_PROTOTYPE_REPORT.md:172`).

## 6. Fitbit Air Comparison (Prior Research Only)

| Area | Prior Fitbit Air findings | Inspire 3 repo evidence | BlueBit current code |
|---|---|---|---|
| Device-initiated POST | Reported `/events` and `/eventsSecure`; `/sync/request` | Observed `/events`, `/md/3d02` in BOOTSTRAP capture | No handler |
| `/events` | Reported `rset`/`bsnc` | Observed 1 tracker POST → phone 2.04; payload not parsed | No route |
| `/eventsSecure` | Reported `wrs-`/`wrs+` | Not observed in repo capture | No route |
| Wrist-state notifications | Reported | Not established on Inspire 3 | No support |
| Background sync (`bsnc`) | Reported | Not established on Inspire 3 | No support |
| Secure event authentication | Reported | Not established on Inspire 3; capture uses BOOTSTRAP | No event-specific auth |
| Proprietary `4eee1c00` c01–c07 | Reported Air-specific | Not observed in repository Inspire 3 evidence | Not referenced in source |

Fitbit Air behaviour is useful for designing future investigation targets only; it must not be treated as confirmed Inspire 3 functionality.

## 7. Concurrency and Session-Ownership Risk Analysis

| Risk / property | Current state | Evidence |
|---|---|---|
| Single GATT owner | Implemented: `Inspire3PeripheralOwnership` claim/release + `Inspire3CoapSessionManager` mutex; tested | `Inspire3CoapSession.kt:159-195,390-455`; `Inspire3CoapSessionTest` 19/19 passed |
| Runtime opens no second GATT | Implemented: runtime receives notifications through existing pairing owner sink/TX path | `AndroidInspire3CoapSessionHost.kt:66-90,117-133`; `Inspire3GoldenGateSessionHost.kt:59-65` |
| Session shutdown/cleanup | Implemented: disconnect cancels active requests, closes host/runtime, detaches session, disconnects owner | `Inspire3CoapSession.kt:315-328`; `Inspire3GoldenGateSessionHost.kt:305-344` |
| Startup RX loss window | Code-level risk: attachSession before runtime Bridge is created/ready; onNotification drops while bridge null; Bridge drops while !isReady | `Inspire3GoldenGateSessionHost.kt:177-183`; `AndroidInspire3CoapSessionHost.kt:209-227,243-246`; `Bridge.kt:48-58` |
| Concurrent requests | No serialization; active jobs tracked but multiple can run; per-call listener; native correlation unverified; no concurrency test | `Inspire3CoapSession.kt:283-311`; `CoapEndpoint.kt:104-133`; `Inspire3CoapSessionTest.kt` |
| Message ordering | No Kotlin queue/order mechanism for inbound data; passes raw notifications synchronously to native stack | `Inspire3PairingHandler.kt:358-361`; `Bridge.kt:53-65` |
| Buffering/backpressure | None in Kotlin for unsolicited messages; `CompletableDeferred` per request only | `CoapEndpoint.kt:104-133` |
| Retransmissions/timeouts | Kotlin request timeout (`withTimeoutOrNull`) + listener cleanup; native CoAP retransmission behavior opaque | `Inspire3CoapSession.kt:283-311`; `CoapRequestLifecycle.kt:6-57` |
| Malformed packets | Kotlin performs no CoAP parsing; native error callback maps to `SingleCoapResponseListener.onError` | `SingleCoapResponseListener.kt:43-48` |
| Request/response distinction | Kotlin types are response-only; no request object/direction check; native dispatch opaque | `IncomingResponse.kt`; `RawResponseMessage.kt`; `CoapResponseListener.kt` |
| Event state persistence | None; no event model, queue, or state flow exists | No event symbols in source |
| First-`onNext` completion | `SingleCoapResponseListener.onNext` completes on first response and cancels listener; no multiple-block handling in Kotlin | `SingleCoapResponseListener.kt:50-64`; `CoapEndpoint.kt:117-123` |

## 8. Test Coverage Map and Execution Status

### 8.1 Current execution

Command run from `BlueBitApp` on 2026-12-21:

```text
./gradlew.bat :app:desktopTest --console=plain
```

Result: **BUILD FAILED — 303 tests completed, 4 failed**. All four failures are in `P6ConnectorTest` (`P6ConnectorTest.kt:219,243,275,348`); relevant CoAP/session suites passed:

- `Inspire3GoldenGateSessionHostTest`: 12/12 passed
- `Inspire3CoapSessionTest`: 19/19 passed
- `Inspire3DtlsHandshakeTest`: 4/4 passed
- `Inspire3GattlinkTxPipelineTest`: 4/4 passed
- `CoapRequestLifecycleTest`: 6/6 passed
- `CoapResponseClassificationTest`: 8/8 passed
- `CoapObservationStoreTest`: 4/4 passed
- `CoapReadOnlyProbeTest`: 15/15 passed

Historical report `research/p6/TEST_RESULTS.md` records `186 tests, 0 failed` for 2026-11-04; it is historical and does not reflect the current 303-test tree or the 4 current failures.

### 8.2 Event-flow coverage map

| Flow element | Existing coverage | Gap |
|---|---|---|
| BLE `ABBAFF02` -> session sink -> runtime | `Inspire3GoldenGateSessionHostTest.kt:185-187` uses fake pairing owner/runtime to verify forwarding | No real `Inspire3PairingHandler` callback test; no Bridge/native path |
| Bridge/RxSource/Stack/CoapEndpoint | None in desktopTest | No JNI/instrumented tests |
| Outgoing request timeout/cancellation/cleanup | `CoapRequestLifecycleTest` (6), `Inspire3CoapSessionTest` timeout/disconnect tests | No concurrent request test; no native listener test |
| Response classification/metadata | `CoapResponseClassificationTest` (8), `CoapObservationStoreTest` (4), `CoapReadOnlyProbeTest` (15 helper tests) | No inbound request/event classification |
| Unsolicited `/events` `/eventsSecure` | None | Complete gap |
| Wrist-state/sync notifications | None | Complete gap |
| Session ownership lifecycle | `Inspire3CoapSessionTest` (19) | No event lifecycle/teardown test |
| Retransmission/malformed/ordering | None | Complete gap |

## 9. Phase 10 Verdict

**Phase 10 is research-only. No production implementation change is warranted by current evidence.**

- The current Kotlin architecture supports client-initiated CoAP GET requests and their responses, not unsolicited device-initiated messages.
- The only native hook (`CoapEndpoint.addResourceHandler`) is an unused JNI method with an empty `ResourceHandler` interface and no documented callback contract in this repository.
- Actual Inspire 3 capture evidence confirms the tracker sends `/events` and `/md/3d02` POSTs to the official phone, but it does not confirm BlueBit's stack can receive or handle them.
- Adding `/events` or `/eventsSecure` handlers now would be speculative and would violate the Phase 10 restrictions.

**Recommended next action:** verify the native `ResourceHandler`/inbound-request contract offline, then run a passive physical-device observation under the existing single-GATT owner and BOOTSTRAP/DTLS session; only after that evidence should a default-off observation seam be considered.
