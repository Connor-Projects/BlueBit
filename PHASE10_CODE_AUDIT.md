# BlueBit Phase 10 — CoAP Event Reception Code Audit

**Date:** 2026-12-21  
**Scope:** Read-only audit of the current BlueBit workspace source tree (`BlueBitApp/app/src/**`, repository reports and captures) for unsolicited, device-initiated CoAP reception on Inspire 3.  
**Status:** Research-only. No production code was modified for Phase 10.

## Executive Summary

**Verdict: BlueBit's current production Kotlin architecture does not support unsolicited, device-initiated CoAP messages.**

The production stack is request/response-only:

- BLE notifications on Gattlink `ABBAFF02` are forwarded raw through `Bridge.receiveFromBle` into the native GoldenGate `RxSource`/`Stack`.
- The native stack owns Gattlink reassembly, NIP/IPv4/UDP, DTLS, and CoAP framing, but BlueBit exposes no application-level handler for peer-initiated CoAP requests.
- `CoapEndpoint.sendRequest` creates one `SingleCoapResponseListener` per outgoing request and waits for one response (`CoapEndpoint.kt:104-133`, `SingleCoapResponseListener.kt:13-69`).
- `CoapEndpoint` declares native `addResourceHandler`/`removeResourceHandler` JNI methods (`CoapEndpoint.kt:54,61`) and an empty `ResourceHandler` interface exists (`ResourceHandler.kt:3`), but **nothing in the repository calls `addResourceHandler`, implements `ResourceHandler`, or registers a CoAP resource handler**.
- The production session API only permits client-initiated `GET /sync/dump` and is additionally gated by `authPrerequisitesMet`, which is always false after DTLS setup (`Inspire3CoapSession.kt:273-281,330-349`; `Inspire3GoldenGateSessionHost.kt:234-260`).

**Important evidence from an actual Inspire 3 capture:** the repository contains a decrypted Inspire 3 BOOTSTRAP-session capture in which the tracker sends device-initiated POST requests: `/events` (tracker → phone, phone responds `2.04 Changed`) and `/md/3d02` (tracker → phone, phone responds `4.01 Unauthorized` twice). See §6.1 for exact files/lines. This confirms the Inspire 3 can initiate CoAP requests; it does **not** establish that BlueBit's current stack receives or handles them.

**No confirmed Inspire 3 capture evidence exists in the repository for `/eventsSecure`, `wrs-`/`wrs+`, `bsnc`, `rset`, wrist-state notifications, background sync notifications, or secure event authentication.** Those are previously documented Fitbit Air findings only and must not be treated as confirmed Inspire 3 capabilities.

## 1. Files and Symbols Inspected

| File | Symbols / line ranges inspected | Relevance |
|---|---|---|
| `BlueBitApp/app/src/androidMain/kotlin/bluebit/fitbit/Inspire3PairingHandler.kt` | UUID constants `49-55`; `onCharacteristicChanged` `352-400`; `attachSession` `665-673`; `detachSession` `676-682`; `submitSerializedWrite` `689-707`; `disconnect` `710-721` | BLE Gattlink `ABBAFF02` receive entry point and session sink routing |
| `BlueBitApp/app/src/androidMain/kotlin/bluebit/fitbit/session/AndroidInspire3CoapSessionHost.kt` | `AndroidInspire3PairingTransportOwner` `66-90`; `AndroidGoldenGateRuntime` `117-320`; `start` `134-241`; `onNotification` `243-246`; `get` `248-272`; `close` `274-300` | Production runtime wiring: Bridge, Stack, CoapEndpoint, RX forwarding |
| `BlueBitApp/app/src/commonMain/kotlin/bluebit/fitbit/session/Inspire3GoldenGateSessionHost.kt` | `Inspire3GoldenGateRuntime` `17-36`; `Inspire3PairingTransportOwner` `59-65`; `initialize` `109-272`; attachSession `178-183`; DTLS outcome `234-263`; `sendGet` `274-303`; rollback `305-344` | Session lifecycle, RX callback attachment, DTLS readiness, request routing |
| `BlueBitApp/app/src/commonMain/kotlin/bluebit/fitbit/session/Inspire3CoapSession.kt` | `Inspire3BootstrapTransport` `41-45`; `Inspire3CoapSessionHost` `77-85`; `getForBootstrap` `273-312`; `disconnect` `315-328`; `bootstrapPrecondition` `330-349`; `Inspire3CoapSessionManager` `390-455` | Production session contract, path restriction, request timeout/cancellation, ownership |
| `BlueBitApp/app/src/androidMain/kotlin/com/fitbit/goldengate/bindings/Bridge.kt` | `Bridge` `7-72`; `receiveFromBle` `53-65` | Raw BLE RX delivery into native `RxSource` |
| `BlueBitApp/app/src/androidMain/kotlin/com/fitbit/goldengate/bindings/io/RxSource.kt` | `receiveData` `28-36` | JNI receive sink feeding the native stack |
| `BlueBitApp/app/src/androidMain/kotlin/com/fitbit/goldengate/bindings/io/TxSink.kt` | `putData` `50-66` | Native TX consumer; not a receive/event path |
| `BlueBitApp/app/src/androidMain/kotlin/com/fitbit/goldengate/bindings/stack/Stack.kt` | `Stack` `12-122`; native `create` `55-70`; port accessors `74-83`; `start` `85-91`; `updateMtu` `93-98`; DTLS listener `107-116` | Native DSNG stack boundary; NIP/UDP/DTLS/Gattlink are native |
| `BlueBitApp/app/src/androidMain/kotlin/com/fitbit/goldengate/bindings/stack/DtlsSocketNetifGattlinkStackConfig.kt` | `8-29` | `"DSNG"` descriptor = DTLS + Socket + Netif + Gattlink; addresses/ports passed to native stack |
| `BlueBitApp/app/src/androidMain/kotlin/com/fitbit/goldengate/bindings/dtls/TlsKeyResolverRegistry.kt` | `10-25` | DTLS PSK chain: Hello → Bootstrap |
| `BlueBitApp/app/src/androidMain/kotlin/com/fitbit/goldengate/bindings/dtls/TlsKeyResolver.kt` | `29-34` | Chain-of-responsibility PSK resolution |
| `BlueBitApp/app/src/androidMain/kotlin/com/fitbit/goldengate/bindings/coap/CoapEndpoint.kt` | `requestFilter` `30`; `attachFilter` `44-48`; `addResourceHandler` `54`; `removeResourceHandler` `61`; `responseFor`/`responseForBlockwise` `62-63`; `sendRequest` `104-133`; `close` `135-144` | CoAP client endpoint; no inbound handler registration |
| `BlueBitApp/app/src/androidMain/kotlin/com/fitbit/goldengate/bindings/coap/SingleCoapResponseListener.kt` | `SingleCoapResponseListener` `13-69`; `onError` `43-48`; `onNext` `50-64` | Per-request response listener; completes on first `onNext` |
| `BlueBitApp/app/src/androidMain/kotlin/com/fitbit/goldengate/bindings/coap/CoapGroupRequestFilter.kt` | `setGroupTo(NONE)` `21-25`; `setGroupTo` `49-53` | Filter attached to endpoint, initialized to `NONE`; never reconfigured elsewhere |
| `BlueBitApp/app/src/androidMain/kotlin/com/fitbit/goldengate/bindings/coap/CoapGroupRequestFilterMode.kt` | `3-7` | `NONE`, `GROUP_1`, `ALL` |
| `BlueBitApp/app/src/androidMain/kotlin/com/fitbit/goldengate/bindings/coap/CoapResponseListener.kt` | `5-14` | Listener callbacks: `onNext`, `onError`, `onAck`, `onComplete`, cleanup; no peer-initiated-request API |
| `BlueBitApp/app/src/androidMain/kotlin/com/fitbit/goldengate/bindings/coap/data/IncomingResponse.kt` | `3-4` | Response-only model (`getResponseCode`, body, options) |
| `BlueBitApp/app/src/androidMain/kotlin/com/fitbit/goldengate/bindings/coap/data/RawResponseMessage.kt` | `5-10` | `responseCode`, `options`, `data`; no request method/path/peer fields |
| `BlueBitApp/app/src/androidMain/kotlin/com/fitbit/goldengate/bindings/coap/handler/ResourceHandler.kt` | `3` | Empty marker interface; no methods or implementations |
| `BlueBitApp/app/src/androidMain/kotlin/com/fitbit/goldengate/bindings/coap/Endpoint.kt` | `6-8` | Contract exposes only `responseFor(outgoingRequest)` |
| `BlueBitApp/app/src/commonMain/kotlin/bluebit/fitbit/protocol/CoapRequestLifecycle.kt` | `6-57` | Idempotent native-listener cleanup on success/error/cancellation |
| `BlueBitApp/app/src/commonMain/kotlin/bluebit/fitbit/session/Inspire3DtlsHandshake.kt` | `37-104` | DTLS status gate and timeout handling |
| `BlueBitApp/app/src/commonMain/kotlin/bluebit/fitbit/protocol/ModelEndpoints.kt` | `83-145` | Inspire 3 endpoint set: `/sync/dump`, `/sync/response`, `/pair/display`, `/bond/control`; no event paths |
| `BlueBitApp/app/src/commonMain/kotlin/bluebit/fitbit/protocol/FitbitResourceRegistry.kt` | `/pair/display` `181`; `/sync/dump` `201`; `/bond/control` `221` | No `/events` or `/eventsSecure` resource entries |
| `BlueBitApp/app/src/commonMain/kotlin/bluebit/fitbit/protocol/BootstrapDiagnostics.kt` | `BootstrapRawResponse` `109-116`; `SYNC_DUMP_PATH` `133` | Current response model (no unsolicited/event abstraction) |
| `BlueBitApp/app/src/androidMain/kotlin/bluebit/fitbit/diagnostics/FitbitGoldenGateDiagnostic.kt` | `sendCoapRequest` `631-651`; uses POST/PUT at `709-711`, `877-884`, `935-937`, `1018-1022` | Diagnostic client-initiated POST/PUT only; no inbound handlers |
| `BlueBitApp/app/src/androidMain/kotlin/bluebit/fitbit/diagnostics/CoapReadOnlyProbe.kt` | stack/endpoint setup `444-454`; `sendCoapRequest` `457-494` | Diagnostic outbound GET only; no inbound handlers |
| `BlueBitApp/app/src/desktopTest/kotlin/bluebit/fitbit/session/Inspire3GoldenGateSessionHostTest.kt` | notification forwarding assertion `185-187` | Only test of BLE-notification-to-runtime forwarding |
| `BlueBitApp/app/src/desktopTest/kotlin/bluebit/fitbit/session/Inspire3CoapSessionTest.kt` | session/ownership/request lifecycle tests | No unsolicited-event or concurrent-request coverage |
| `BlueBitApp/app/src/desktopTest/kotlin/bluebit/fitbit/protocol/CoapRequestLifecycleTest.kt` | cleanup tests | No concurrency/ordering/native-integration coverage |
| `BlueBitApp/app/src/desktopTest/kotlin/bluebit/fitbit/protocol/CoapResponseClassificationTest.kt` | code classification tests | Response-code classification only |
| `BlueBitApp/app/src/desktopTest/kotlin/bluebit/fitbit/protocol/CoapObservationStoreTest.kt` | observation records | No event/inbound coverage |
| `BlueBitApp/app/src/desktopTest/kotlin/bluebit/fitbit/diagnostics/CoapReadOnlyProbeTest.kt` | helper logic tests | Does not exercise Android probe or native transport |
| `inspire3_decryption_analysis/DECRYPTION_REPORT.md` | endpoints table `177-183`; pairing `190-196`; bootstrap window `204-206`; payload unknowns `215` | Actual Inspire 3 decrypted BOOTSTRAP capture |
| `prototype_analysis/phase17/E1_E2_RESULTS.md` | resource table `48-53`; phone-as-server view `74-79`; observed paths `93`; bootstrap identity `107` | Actual Inspire 3 captured CoAP exchanges |
| `prototype_analysis/phase17/out/e1_message_table.csv` | rows for frame 10 `/events` `3`; frames 15/17 `/md/3d02` `8,10` | Raw reconstructed message table |
| `prototype_analysis/phase17/out/e1_summary.md` | `5-27` | Resource/method/status summary |
| `prototype_analysis/offline_poc/test_offline_poc.py` | `/events` frame 10 test `43-50` | Capture fixture assertions |
| `prototype_analysis/PROTOCOL_PROTOTYPE_REPORT.md` | `/events` role `69`; `/md/3d02` role `70`; bootstrap/MobileData boundary `172` | Capture interpretation |
| `Reports/inspire3-fitbit-auth-analysis.md` | `220-234` | Official Fitbit app evidence for `notificationReceiverResourceHandler` / unsolicited data |
| `Reports/fitbit-connection-gatt-analysis.md` | `223-238,261` | Official Fitbit app evidence for `EventConsumer` / `CoapEventBasedSync` |
| `Reports/inspire3-gattlink-native-analysis.md` | JNI symbol inventory `100-120` | Confirms native `CoapEndpoint.addResourceHandler` exists in `libxp.so` |

## 2. Current CoAP Receive Architecture

### 2.1 Implemented receive path

```
Gattlink notification on ABBAFF02 (BluetoothGattCallback.onCharacteristicChanged)
  → Inspire3PairingHandler sessionNotificationSink
  → Inspire3GoldenGateSessionHost onNotification callback
  → AndroidGoldenGateRuntime.onNotification
  → Bridge.receiveFromBle
  → RxSource.receiveData (JNI)
  → native DSNG Stack (Gattlink → NIP/IPv4/UDP → DTLS → CoAP)
  → CoapEndpoint.attach(Stack top port)
  → [outgoing request only] CoapEndpoint.sendRequest
  → SingleCoapResponseListener.onNext
  → Inspire3GoldenGateRuntime.get
  → Inspire3GoldenGateSessionHost.sendGet
  → Inspire3CoapSession.getForBootstrap
```

### 2.2 Implemented evidence per layer

| Layer | Implemented behaviour | Evidence |
|---|---|---|
| BLE receive | `onCharacteristicChanged` handles `GATTLINK_TRANSMIT` (`ABBAFF02`); if a session sink is attached, forwards `value` to it and returns. If no sink is attached, falls back to Gattlink frame dump and RESET_REQUEST/RESET_COMPLETE handshake handling. | `Inspire3PairingHandler.kt:49-55,352-400,660-682` |
| Session attachment | `Inspire3GoldenGateSessionHost.initialize` calls `pairingOwner.attachSession(onNotification = { data -> createdRuntime.onNotification(data) }, ...)` before starting the runtime. | `Inspire3GoldenGateSessionHost.kt:177-183`; owner implementation `AndroidInspire3CoapSessionHost.kt:78-84` |
| Runtime RX forwarding | `AndroidGoldenGateRuntime.onNotification` grabs the current `bridge` and calls `receiveFromBle`; if `bridge == null`, it returns silently. | `AndroidInspire3CoapSessionHost.kt:243-246` |
| Bridge | `Bridge.receiveFromBle` drops data while `!isReady`, otherwise logs/forwards to `onRxData` callback (empty lambda in production) and calls `rxSource.receiveData(data)`. | `Bridge.kt:53-65`; production Bridge construction `AndroidInspire3CoapSessionHost.kt:155-161` |
| Native RX sink | `RxSource.receiveData` calls external JNI `receiveData(data, pointer)`. | `RxSource.kt:28-36` |
| Native stack | `Stack.create` passes `configDescriptor = "DSNG"`, node key, transport sink/source pointers, local/remote addresses/ports, `TlsKeyResolverRegistry.getResolvers()`, and Gattlink tuning parameters into JNI. DSNG comment documents DTLS + Socket + Netif + Gattlink. | `Stack.kt:28-70`; `DtlsSocketNetifGattlinkStackConfig.kt:8-29`; `TlsKeyResolverRegistry.kt:10-25` |
| CoAP attachment | Production creates `CoapEndpoint()` and calls `endpoint.attach(stack)` (Stack exposes top port as data sink/source). Endpoint constructor creates and attaches `CoapGroupRequestFilter`, which initializes its group to `NONE`. | `AndroidInspire3CoapSessionHost.kt:188-207,222-227`; `CoapEndpoint.kt:30-48,78-100`; `Stack.kt:74-83`; `CoapGroupRequestFilter.kt:21-25` |
| Outgoing request | `AndroidGoldenGateRuntime.get` builds only `Method.GET`, optionally adds `UriQueryOption`s, calls `endpoint.sendRequest`, and maps response code/body/options into `BootstrapRawResponse`. | `AndroidInspire3CoapSessionHost.kt:248-272`; `BootstrapDiagnostics.kt:109-116` |
| Response listener | Each `sendRequest` creates a fresh `SingleCoapResponseListener`, registers it via native `responseFor`/`responseForBlockwise`, and awaits one `IncomingResponse`; terminal callbacks cancel the native listener through idempotent cleanup. | `CoapEndpoint.kt:104-133`; `SingleCoapResponseListener.kt:13-69`; `CoapRequestLifecycle.kt:6-57` |
| Application request gate | `Inspire3CoapSession.getForBootstrap` rejects every path other than `/sync/dump`; `bootstrapPrecondition` returns `AuthUnavailable` unless `authPrerequisitesMet` is true. Host sets `authPrerequisitesMet = false` after DTLS establishment. | `Inspire3CoapSession.kt:273-281,330-349`; `Inspire3GoldenGateSessionHost.kt:234-260` |
| Diagnostics | `FitbitGoldenGateDiagnostic` sends client-initiated GET/POST/PUT via `sendRequest`; `CoapReadOnlyProbe` sends client-initiated GET. Neither registers an inbound handler. | `FitbitGoldenGateDiagnostic.kt:631-651,703-711,873-885`; `CoapReadOnlyProbe.kt:444-494` |

### 2.3 Native boundary limitation

`Stack.kt` and `CoapEndpoint.kt` are JNI wrappers; their external functions have no Kotlin implementation, and the repository contains only the prebuilt `BlueBitApp/app/src/androidMain/jniLibs/arm64-v8a/libxp.so`. The JNI symbol inventory in `Reports/inspire3-gattlink-native-analysis.md:100-120` lists `CoapEndpoint.addResourceHandler`, `removeResourceHandler`, `responseFor`, `responseForBlockwise`, `CoapGroupRequestFilter.setGroup`, and `SingleCoapResponseListener.cancelResponse`.

**Inferred / unverified:** how the native stack routes an inbound CoAP request that has no registered resource handler, whether it drops it, rejects it, or could invoke a JNI `ResourceHandler`, and how `CoapGroupRequestFilterMode.NONE` affects inbound requests. No Kotlin code or repository test establishes those behaviours.

## 3. Research Question Findings

| Question | Finding | Classification | Evidence |
|---|---|---|---|
| Does the implementation only issue client-initiated GET requests? | Production session transport issues only client-initiated GET (and only `/sync/dump`). Diagnostics also issue client-initiated POST/PUT. | **Implemented** | `AndroidInspire3CoapSessionHost.kt:248-261`; `Inspire3CoapSession.kt:273-281`; `FitbitGoldenGateDiagnostic.kt:631-651` |
| Can it receive a CoAP request initiated by the device? | No Kotlin/application-level path exists for peer-initiated requests. Raw notifications are passed to native stack, but no inbound CoAP handler is registered or exposed. | **Implemented gap** | `Bridge.kt:53-65`; `CoapEndpoint.kt:54,61,104-133`; `ResourceHandler.kt:3`; no `addResourceHandler` callers in `BlueBitApp/app/src` |
| Does it distinguish CoAP requests from responses? | The Kotlin response model is response-only (`IncomingResponse`, `RawResponseMessage`, `CoapResponseListener`). `CoapResponseListener.onNext` receives a `RawResponseMessage` containing `responseCode`/options/data and is tied to a single outgoing request; Kotlin performs no request/response direction or token parsing. Native matching is opaque. | **Implemented (response-only surface); native classification unverified** | `IncomingResponse.kt:3-4`; `RawResponseMessage.kt:5-10`; `CoapResponseListener.kt:5-14`; `SingleCoapResponseListener.kt:50-63` |
| Does it handle messages arriving while another request is pending? | No event dispatch path exists. Raw BLE bytes are always forwarded to `Bridge`; client responses are associated with separate `SingleCoapResponseListener` instances via native `responseFor`. No Kotlin queue for peer-initiated messages exists. | **Gap / unverified native behavior** | `AndroidInspire3CoapSessionHost.kt:243-246`; `CoapEndpoint.kt:104-133`; `Inspire3CoapSession.kt:283-311` |
| Does it preserve message ordering and session ownership? | Single GATT ownership is implemented and tested. No CoAP event ordering or buffering is implemented in Kotlin; ordering relies on native stack. A code-level startup race exists (see §5). | **Ownership implemented; event ordering absent** | `Inspire3CoapSession.kt:159-195,390-455`; `Inspire3GoldenGateSessionHost.kt:178-183`; `Bridge.kt:53-58` |
| Does it handle retransmissions, timeouts and malformed packets safely? | Kotlin provides request-level timeout (`withTimeoutOrNull`) and native-listener cleanup on success/error/cancellation. Kotlin contains no CoAP retransmission or malformed-packet parser; native behavior is opaque. `SingleCoapResponseListener.onError` surfaces native error strings. | **Partial / native unverified** | `Inspire3CoapSession.kt:283-311`; `CoapEndpoint.kt:113-132`; `CoapRequestLifecycle.kt:6-57`; `SingleCoapResponseListener.kt:43-48` |
| Are existing event-related handlers present? | No `/events`, `/eventsSecure`, `wrs-`, `wrs+`, `bsnc`, or `rset` handlers in `BlueBitApp/app/src`. Only unrelated FitCloud reducer `onEvent` methods exist. | **Gap** | Search across `BlueBitApp/app/src` returned no matches for `eventsSecure|/events|wrs-|wrs+|bsnc|\brset\b|WristOff|WristOn|SyncRequest|ResetRequest` |
| Are CoAP resource handlers registered? | `CoapEndpoint.addResourceHandler`/`removeResourceHandler` are declared JNI methods but unused; `ResourceHandler` is an empty interface; `Endpoint.kt` exposes only `responseFor(outgoingRequest)`. | **Unimplemented/unused** | `CoapEndpoint.kt:54,61`; `ResourceHandler.kt:3`; `Endpoint.kt:6-8`; grep found no callers |
| Is `/events` or `/eventsSecure` a registered resource? | `ModelEndpointSets.inspire3` defines only `/sync/dump`, `/sync/response`, `/pair/display`, `/bond/control`. `FitbitResourceRegistry` has no `/events` or `/eventsSecure` entry. | **Gap** | `ModelEndpoints.kt:83-140`; `FitbitResourceRegistry.kt:181,201,221` |

## 4. Event-Related Code and Documentation Review

### 4.1 BlueBit production code

- **Reset control handshake is not an event pipeline.** When no session sink is attached, `Inspire3PairingHandler.onCharacteristicChanged` recognizes Gattlink control bytes `0x80` (`RESET_REQUEST`) and `0x81` (`RESET_COMPLETE`) and writes `RESET_COMPLETE` (`Inspire3PairingHandler.kt:64-70,374-398,636`). Once `attachSession` assigns `sessionNotificationSink`, every `ABBAFF02` notification goes to the session sink and that fallback logic is bypassed (`Inspire3PairingHandler.kt:352-362,665-673`). This is transport initialization, not CoAP event handling.
- **No event code in production session interfaces.** `Inspire3CoapSessionHost` exposes only `initialize`, `sendGet`, `shutdown` (`Inspire3CoapSession.kt:77-85`). `Inspire3GoldenGateRuntime` exposes only `start`, `onNotification`, `get`, `close` (`Inspire3GoldenGateSessionHost.kt:17-36`). No callback for decoded CoAP events or inbound requests exists.
- **Diagnostics only send outbound requests.** `FitbitGoldenGateDiagnostic` builds `OutgoingRequestBuilder(path, method)` with `Method.POST`/`Method.PUT` for client probes (`FitbitGoldenGateDiagnostic.kt:631-651,703-711,873-885`). `CoapReadOnlyProbe` sends outbound `Method.GET` (`CoapReadOnlyProbe.kt:457-494`). Neither registers a resource handler or event listener.
- **No event endpoint definitions.** No `/events`/`/eventsSecure` entries exist in `ModelEndpointSets.inspire3` or `FitbitResourceRegistry` (`ModelEndpoints.kt:83-140`; `FitbitResourceRegistry.kt:181-221`).
- **No payload decoding for events.** No protobuf decoder or event-specific parser exists in `bluebit.fitbit` source. `CoapObservationStore`/`BootstrapDiagnostics` record response metadata only; they do not model device-initiated payloads (`CoapObservationStore.kt`; `BootstrapDiagnostics.kt:109-116`).

### 4.2 Official Fitbit app evidence in repository docs

- `Reports/inspire3-fitbit-auth-analysis.md:220-234` documents the official app's `notificationReceiverResourceHandler` handling "Unsolicited small data" and merging with `getUnsolicitedDataObservable()`. This is evidence about the official Android app, **not** about BlueBit's current stack.
- `Reports/fitbit-connection-gatt-analysis.md:223-238,261` documents official app `EventConsumer`/`CoapEventBasedSync` handling tracker events. Again, this is official-app evidence only.
- The presence of official-app handlers confirms that unsolicited event traffic exists in the ecosystem but does not supply BlueBit's missing Kotlin handler or native registration.

## 5. Concurrency, Ordering and Session-Ownership Risks

1. **Session ownership is implemented.** `Inspire3PeripheralOwnership.tryClaim`/`release` and `Inspire3CoapSessionManager`'s mutex enforce one active Inspire 3 session; `Inspire3CoapSession.initialise` uses `initMutex`; tests cover single-owner rejection, reuse/replacement, and disconnect ownership release (`Inspire3CoapSession.kt:174,194,390-455`; `Inspire3CoapSessionTest.kt`, 19 tests, 0 failures in current run). `AndroidGoldenGateRuntime` does not open GATT connections; it uses the existing owner's attached sink and serialized TX path (`AndroidInspire3CoapSessionHost.kt:66-90,117-133`; `Inspire3GoldenGateSessionHost.kt:59-65`).
2. **Attach-before-ready loss window [inferred risk].** `Inspire3GoldenGateSessionHost.initialize` calls `pairingOwner.attachSession` at `178-181` before `createdRuntime.start(...)` at `183`. Inside `AndroidGoldenGateRuntime.start`, the `bridge` field is not published until `209-220`, and `Bridge.isReady` becomes true only at `newBridge.start()` (`223`). `AndroidGoldenGateRuntime.onNotification` silently returns when `bridge == null` (`243-245`); `Bridge.receiveFromBle` logs and drops when `!isReady` (`53-58`). Any Gattlink notification during startup before `newBridge.start()` is lost. No test exercises this window with real Android callbacks; `FakeRuntime` test only checks callback wiring after initialize (`Inspire3GoldenGateSessionHostTest.kt:185-187`).
3. **Concurrent client requests are not serialized.** `Inspire3CoapSession` tracks active jobs in a set and allows multiple concurrent `getForBootstrap` calls; `initMutex` protects only `initialise` (`Inspire3CoapSession.kt:174,194,283-311`). `CoapEndpoint.sendRequest` creates an independent listener/deferred per call and does not serialize calls (`CoapEndpoint.kt:104-133`). Native correlation/order semantics for overlapping requests are unverified. Tests contain no concurrent-request case.
4. **No event queue or ordering guarantee.** Inbound bytes are forwarded synchronously from GATT callback to native `RxSource` through `Bridge` (`Inspire3PairingHandler.kt:358-361`; `AndroidInspire3CoapSessionHost.kt:243-246`; `Bridge.kt:53-65`); there is no Kotlin queue, priority, backpressure, or delivery-state machine for unsolicited messages.
5. **First-response completion semantics.** `SingleCoapResponseListener.onNext` sets `completed`, delivers the response, and cancels the native listener; `onAck`/`onComplete` only log. If the native stack delivers more than one `onNext` for a request/block sequence, Kotlin has no handling beyond the first completion. Whether native blockwise reassembly prevents multiple `onNext` calls is unverified (`SingleCoapResponseListener.kt:35-64`; `CoapEndpoint.kt:117-123`).
6. **Cancellation cleanup is implemented.** `withCoapListenerCleanup` + `CoapNativeListenerCleanup` ensure native listener cancellation once on success, error, exception, or coroutine cancellation (`CoapEndpoint.kt:113-132`; `CoapRequestLifecycle.kt:6-57`); `CoapRequestLifecycleTest` covers cleanup paths (6 tests, 0 failures current). These guarantees apply to client-initiated requests, not device-initiated events.
7. **Disconnect/shutdown.** `Inspire3CoapSession.disconnect` cancels active request jobs, marks closed, shuts down host once, and releases ownership (`Inspire3CoapSession.kt:315-328`); host rollback closes runtime (endpoint, stack, bridge), detaches session, and disconnects pairing owner (`Inspire3GoldenGateSessionHost.kt:305-344`). Any future inbound event listener would need to be torn down in the same lifecycle path to preserve single-GATT ownership; none exists today.

## 6. Evidence Separation: Inspire 3 Capture vs Fitbit Air

### 6.1 Actual Inspire 3 capture evidence (repository)

The repository holds a decrypted Inspire 3 BOOTSTRAP-session capture and offline reconstruction outputs:

- `inspire3_decryption_analysis/DECRYPTION_REPORT.md:152` — 74 application-data records validate AES-CCM and parse as CoAP under the BOOTSTRAP key.
- `inspire3_decryption_analysis/DECRYPTION_REPORT.md:177-183` — observed URI paths: `/sync/dump` (29), `/pair/display` (2), `/md/3d02` (2), `/sync/response` (2), `/events` (1), `/sync/config` (1).
- `inspire3_decryption_analysis/DECRYPTION_REPORT.md:204-206` — bootstrap session spans handshake frames 5-8, app frames 9-55, phone→tracker responses up to frame 204; MobileData re-key begins at frame 56.
- `prototype_analysis/phase17/E1_E2_RESULTS.md:48-53` — 37 completed transactions across 7 resources; `/events` is tracker → phone `0.02 POST` → `2.04 Changed` (n=1); `/md/3d02` is tracker → phone `0.02 POST` → `4.01 Unauthorized` (n=2).
- `prototype_analysis/phase17/E1_E2_RESULTS.md:74-79` — explicitly identifies the phone-as-CoAP-server view: tracker POSTs `/events` → phone `2.04 Changed`; tracker POSTs `/md/3d02` → phone `4.01` ×2.
- `prototype_analysis/phase17/E1_E2_RESULTS.md:93` — full observed path set is exactly `/events`, `/md/3d02`, `/pair/display`, `/sync/config`, `/sync/dump`, `/sync/response`; no `/eventsSecure` appears.
- `prototype_analysis/phase17/out/e1_message_table.csv:3` — frame 10, `tracker->phone`, CON, code `0.02 POST`, `/events`, token `00003c2f`, MID `0`, payload length 6.
- `prototype_analysis/phase17/out/e1_message_table.csv:8,10` — frames 15 and 17, `tracker->phone`, code `0.02 POST`, `/md/3d02`, payload lengths 32 each.
- `prototype_analysis/offline_poc/test_offline_poc.py:43-50` — asserts frame 10 parses as `POST /events` with 6-byte payload.
- `prototype_analysis/PROTOCOL_PROTOTYPE_REPORT.md:69-70` — describes `/events` as tracker POST/subscribe with phone `2.04 Changed`, and `/md/3d02` as tracker MobileData metadata push rejected with `4.01` twice.
- `prototype_analysis/PROTOCOL_PROTOTYPE_REPORT.md:172` — post-bootstrap `/events` under MobileData keys is explicitly out of scope of the decrypted analysis.

**Confirmed from Inspire 3 capture:** the Inspire 3 tracker sent device-initiated CoAP POST requests to `/events` and `/md/3d02` during the captured BOOTSTRAP session; the official phone responded `2.04` and `4.01` respectively. This is evidence of device-initiated CoAP traffic, **not** evidence that BlueBit can receive or process it.

**Not established by Inspire 3 capture evidence:** `/eventsSecure`, `wrs-`/`wrs+`, wrist-state notifications, `bsnc`, `rset`, background sync requests, secure event authentication, or the semantics of the 6-byte `/events` payload (`DECRYPTION_REPORT.md:215` says payload formats inside `/sync/dump`, `/md/3d02`, and `/events` are not parsed).

### 6.2 Prior Fitbit Air findings (not Inspire 3 confirmation)

The previously supplied Fitbit Air research documents (Phase 1–5 deliverables) describe Fitbit Air behaviour including band-initiated POST `/events` (`rset`, `bsnc`), POST `/eventsSecure` (`wrs-`, `wrs+`), `/sync/request` (`DEVICE_BGSYNC` + 16-byte UUID), and proprietary service `4eee1c00` characteristics c01–c07. None of those behaviours has an Inspire 3 capture in this repository. Per the task rule, they must not be described as confirmed Inspire 3 capabilities.

### 6.3 Status comparison

| Capability | Fitbit Air prior research | Inspire 3 capture in repo | BlueBit production code |
|---|---|---|---|
| Device-initiated CoAP POST | Confirmed in prior Air research | **Observed**: `/events`, `/md/3d02` tracker→phone in BOOTSTRAP capture | No inbound handler |
| `/events` | Confirmed (rset/bsnc) | **Observed** (1 transaction: tracker POST → phone 2.04; payload not decoded beyond 6 bytes) | No route/resource handler |
| `/eventsSecure` | Confirmed (wrs-/wrs+) | **Not observed** in decrypted BOOTSTRAP capture | No route/resource handler |
| Wrist-state notifications | Confirmed on Air | **Not established** | No support |
| Background sync notifications | Confirmed on Air (`bsnc`) | **Not established** (no `bsnc` in capture) | No support |
| Secure event authentication | Prior Air research | **Not established**; capture is BOOTSTRAP session | No event-specific auth; session authPrerequisitesMet always false |
| `4eee1c00` c01–c07 | Confirmed on Air | **Not established** | Not referenced in BlueBit source |

## 7. Test Coverage and Execution Status

### 7.1 Current execution (actually run against this workspace)

Command executed from `BlueBitApp`:

```text
./gradlew.bat :app:desktopTest --console=plain
```

Result on 2026-12-21:

- **BUILD FAILED**
- **303 tests completed, 4 failed**
- All 4 failures are in `P6ConnectorTest` (`BlueBitApp/app/src/desktopTest/kotlin/bluebit/fitcloud/native/P6ConnectorTest.kt`): assertion failures at lines `219`, `243`, `275`, and `P6ProtocolException` at line `348`. XML failures report e.g. `expected: <2> but was: <1>` and `SN 2 failed after 3 attempts (ack wait timed out for SN 2 (attempt 3))`. These failures are outside the CoAP/session tests, but the suite result is not green.

Relevant CoAP/session test classes did execute and pass in the same run (`BlueBitApp/app/build/test-results/desktopTest/TEST-*.xml`):

| Test class | Tests | Failures |
|---|---|---|
| `bluebit.fitbit.session.Inspire3GoldenGateSessionHostTest` | 12 | 0 |
| `bluebit.fitbit.session.Inspire3CoapSessionTest` | 19 | 0 |
| `bluebit.fitbit.session.Inspire3DtlsHandshakeTest` | 4 | 0 |
| `bluebit.fitbit.session.Inspire3GattlinkTxPipelineTest` | 4 | 0 |
| `bluebit.fitbit.protocol.CoapRequestLifecycleTest` | 6 | 0 |
| `bluebit.fitbit.protocol.CoapResponseClassificationTest` | 8 | 0 |
| `bluebit.fitbit.protocol.CoapObservationStoreTest` | 4 | 0 |
| `bluebit.fitbit.diagnostics.CoapReadOnlyProbeTest` | 15 | 0 |

**Historical vs current verification:** `research/p6/TEST_RESULTS.md` records `186 tests, 0 failed` for a 2026-11-04 run (`.\gradlew.bat :app:assembleDebug :app:desktopTest --console=plain`). That is historical documentation, not current verification. The current tree contains 303 desktop tests and the current run has 4 failures. No test result is claimed as passed unless it appears in the current XML results above.

### 7.2 Coverage gaps relevant to Phase 10

| Gap | Evidence / notes |
|---|---|
| No tests for unsolicited/device-initiated CoAP requests | No test source mentions `/events`, `/eventsSecure`, `wrs`, `bsnc`, `rset`, or `ResourceHandler`; grep across `BlueBitApp/app/src` found no matches |
| No tests for request-vs-response discrimination | `CoapResponseListener`/`SingleCoapResponseListener` tests are absent; only cleanup helper and response classification/store tests exist |
| No tests for messages arriving while a request is pending | `Inspire3CoapSessionTest` has timeout, disconnect-invalidation, and delegation tests but no concurrent request/pending-inbound test (`Inspire3CoapSessionTest.kt`) |
| No Android/JNI integration tests for receive path | Desktop tests use `FakePairingOwner`/`FakeRuntime`; `Bridge`, `RxSource`, `Stack`, `CoapEndpoint`, `ResourceHandler` are not exercised by desktop tests; `CoapReadOnlyProbeTest` explicitly says Android-only probe is not exercised (`CoapReadOnlyProbeTest.kt` doc comment) |
| No native transport tests | `libxp.so` JNI methods (`addResourceHandler`, `responseFor`, etc.) have no test harness in repo; native inbound-request and retransmission behaviour unverified |
| Only notification forwarding assertion | `Inspire3GoldenGateSessionHostTest.kt:185-187` verifies bytes passed from pairing sink to fake runtime; it does not test `Bridge` readiness, native delivery, or CoAP dispatch |
| No ordering/concurrency/retransmission/malformed-packet tests | None found in relevant test files |

## 8. Confirmed Capabilities vs Unverified Assumptions

**Confirmed by source inspection and/or executed tests:**

- Single GATT owner/session ownership architecture is implemented and tested (`Inspire3CoapSession.kt:159-195,390-455`; `Inspire3CoapSessionTest` 19/19 passed).
- Gattlink notifications on `ABBAFF02` are attached to the session sink and forwarded to the runtime (`Inspire3PairingHandler.kt:352-362,665-682`; `Inspire3GoldenGateSessionHost.kt:177-183`; test at `Inspire3GoldenGateSessionHostTest.kt:185-187`).
- Outgoing CoAP requests use `CoapEndpoint.sendRequest`, `SingleCoapResponseListener`, request timeout, and idempotent native listener cleanup (`CoapEndpoint.kt:104-133`; `Inspire3CoapSession.kt:283-311`; `CoapRequestLifecycle.kt:6-57`; current CoAP lifecycle tests 6/6 passed).
- DTLS readiness gating and rollback are implemented (`Inspire3GoldenGateSessionHost.kt:175-260,305-344`; `Inspire3DtlsHandshake.kt`; current session-host tests 12/12 passed).
- Production session only permits GET `/sync/dump`; `authPrerequisitesMet` remains false after DTLS (`Inspire3CoapSession.kt:273-281,330-349`; `Inspire3GoldenGateSessionHost.kt:234-260`).
- Actual Inspire 3 BOOTSTRAP capture contains tracker→phone POST `/events` and `/md/3d02` (repository capture files and reports in §6.1).

**Unverified / inferred (do not treat as established):**

- Native stack's handling of peer-initiated CoAP requests when no `ResourceHandler` is registered.
- JNI contract and callback shape of `CoapEndpoint.addResourceHandler`/`ResourceHandler` (interface is empty; no implementation).
- Semantics of `CoapGroupRequestFilterMode.NONE` on inbound requests.
- Whether native transport retransmits, deduplicates, orders, or rejects malformed inbound CoAP frames.
- Whether `RawResponseMessage`/`CoapResponseListener` could surface request-type messages or only responses.
- Inspire 3 support for `/eventsSecure`, wrist-state (`wrs-`/`wrs+`), `bsnc`/`rset`, background sync, secure event authentication, and `4eee1c00`.

## 9. Recommended Next Action

1. **Keep Phase 10 research-only; do not add speculative event handlers or endpoints.** No production code should call `addResourceHandler` or add `/events`/`/eventsSecure` handlers until the native JNI contract and a physical Inspire 3 passive observation confirm what the BlueBit stack actually receives.
2. **Verify native contract first (offline/read-only).** Inspect `libxp.so` / upstream GoldenGate JNI for `CoapEndpoint.addResourceHandler` expected `ResourceHandler` callback methods and request-routing semantics; inspect `CoapGroupRequestFilter` semantics. No Kotlin implementation exists to guess from.
3. **Run passive physical-device observation only after explicit device-test approval.** Establish the existing BOOTSTRAP/DTLS session and capture whether a tracker-initiated `/events` POST appears to BlueBit's `CoapEndpoint`; do not send experimental writes, change pairing/authentication, open a second GATT owner, or enable speculative endpoints.
4. **If and only if observation confirms a usable native inbound path**, plan the smallest opt-in observation seam (default off) that registers a handler for the observed path, preserves the single-GATT owner, and tears down in the existing shutdown path. See `PHASE10_IMPLEMENTATION_PLAN.md`.

**Phase 10 verdict:** **Research-only / no production implementation change.** The current Kotlin architecture does not support unsolicited CoAP messages, and the native hook is not yet evidenced or wired; adding handlers now would violate the no-speculative-handlers constraint.
