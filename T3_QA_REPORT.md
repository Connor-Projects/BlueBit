# T3 QA Report — Production GoldenGate / DTLS / CoAP Transport

Date: 2026-12-20
Milestone: T7 — Inspire 3 Bootstrap Diagnostic Integration (T3)
Base commit: `2c731ab9602932281ff763156d55248321150138`

## 1. Architecture changes

Production transport is now established inside the existing T2 session ownership model.
No separate GATT connection or diagnostic stack is created.

### Ownership and lifecycle

- `Inspire3CoapSessionHost.initialize` now accepts an `onProgress(ProtocolLayer)` callback.
  `Inspire3CoapSession.initialise()` reflects real progress through
  `Initialising(BLE) -> Initialising(GATT) -> Initialising(GATTLINK) -> Initialising(DTLS)`
  and only publishes `Ready(endpointReady=true, dtlsEstablished=true)` after the GoldenGate
  runtime has started and DTLS reaches the established state.
- `Inspire3GoldenGateSessionHost` (commonMain) owns the production initialization/rollback
  policy:
  1. Pair/validate through the existing single pairing/GATT owner.
  2. Attach the session RX/TX hooks before stack startup.
  3. Create the platform runtime with negotiated MTU and the serializer-backed TX callback.
  4. Start Bridge -> Stack -> CoapEndpoint in the documented GoldenGate order.
  5. Wait for DTLS state 2 with bounded timeout and transient-error handling.
  6. Pairing/GATT failure, cancellation or shutdown performs a full rollback and disconnects
     the GATT owner.
  7. Endpoint setup failure after pairing (GoldenGate runtime construction/start, CoAP attach,
     DTLS failure/timeout) closes the native runtime, detaches hooks and aborts/resets the TX
     serializer, but preserves the single GATT owner and publishes
     `Ready(endpointReady=false, unavailableLayer=<failing layer>)`. Bootstrap requests fail
     closed with typed `TransportUnavailable(layer)` and normal device connection is not torn
     down; session disconnect still releases the GATT owner.
- Shutdown is idempotent and interruptible during initialization: a shutdown signal wakes the
  DTLS wait, prevents endpoint publication and prevents any request after shutdown.
- Peripheral ownership (`Inspire3PeripheralOwnership`) and the T2 diagnostics gate remain in
  force; all production and diagnostic GATT access still checks the single owner.

### Android production runtime

`AndroidInspire3CoapSessionHost` now delegates to `Inspire3GoldenGateSessionHost` bound to
`Inspire3PairingHandler` through `AndroidInspire3PairingTransportOwner`.

`AndroidGoldenGateRuntime` reuses the existing bindings:

- `GoldenGate.init()`/`check()` initializes the native XP library and RunLoop.
- `Bridge(onTxDataStatus = { txSink(data) }, logFrames = false)` bridges native TxSink/RxSource
  to the owned GATT. Production frame logging is disabled; diagnostics keep the existing
  default logging behavior.
- `Stack(BluetoothAddressNodeKey(address), txSinkPtr, rxSourcePtr, DtlsSocketNetifGattlinkStackConfig(), isNode = false)` constructs the tracker DSNG stack.
- `CoapEndpoint()` is constructed and attached to the Stack before Bridge/Stack start, matching
  the existing probes.
- Outgoing CoAP requests use `OutgoingRequestBuilder(path, Method.GET)`, append
  `UriQueryOption` values for query parameters and send through the session-owned endpoint.
- Response metadata is sanitized: integer options keep numeric values, string options pass
  through `DiagnosticReportRedactor.redact`, opaque options retain only their length and empty
  options are marked `present`. Raw response bodies are returned transiently as
  `BootstrapRawResponse.body` for the existing bootstrap reducer; they are never stored in
  session state or logs.

### Pairing/GATT preparation

`Inspire3PairingHandler` now aligns the production GATT preparation with the documented official
app trace and existing GoldenGate diagnostics:

- Requests MTU 185 on connection, records the negotiated MTU via `onMtuChanged` (resetting to
  23 on disconnect), then discovers services.
- Enables Generic Attribute Service Changed indications (`00001801/00002A05`, CCC `0x0200`)
  after service discovery, before Gattlink notification setup.
- Continues the existing cache-validation read/write and Gattlink RESET_REQUEST/RESET_COMPLETE
  handshake unchanged; exposes `negotiatedMtu()` for stack MTU update.
- Session attachment still suppresses pairing frame logging and routes all ABBAFF02
  notifications to the runtime; all ABBAFF01 session writes are completed through the
  serialized TX path.

## 2. Components reused

| Component | Reused role | Notes |
|---|---|---|
| `GoldenGate` (`GoldenGate.init/check`) | Native library/RunLoop initialization | Global one-time init; failure is detected with `check()` and attributed to GoldenGate. |
| `Bridge`, `TxSink`, `RxSource` | Gattlink native transport bridge | Production uses quiet frame logging; diagnostics retain default logging. |
| `Stack` + `DtlsSocketNetifGattlinkStackConfig` | DSNG Gattlink/DTLS stack | Same `isNode=false` tracker configuration and MTU update behavior as existing probes. |
| `CoapEndpoint` + `OutgoingRequestBuilder` | Reusable CoAP endpoint and GET request construction | Endpoint lifecycle owned by the session runtime; native listener cleanup from T2 remains. |
| `DtlsProbeStateMachine` | DTLS status interpretation | Reused by `Inspire3DtlsHandshake` for state-2 success, transient `-10601` retry and terminal failure semantics. |
| `Inspire3GattlinkTxSerializer` / `Inspire3GattlinkTxPipeline` | Production GATT TX serialization | Every GoldenGate native TX frame is enqueued through the pipeline and submitted via `Inspire3PairingHandler.submitSerializedWrite`. |
| `Inspire3PairingHandler` | Single raw GATT owner | No second `connectGatt`; session hooks and GATT teardown owned by the session. |
| `Inspire3CoapSession` / manager / ownership | Session lifecycle and authorization boundary | Preserved; readiness and failure layers are now driven by real host initialization results. |

## 3. Files created/changed

### Created

- `BlueBitApp/app/src/commonMain/kotlin/bluebit/fitbit/session/Inspire3DtlsHandshake.kt`
- `BlueBitApp/app/src/commonMain/kotlin/bluebit/fitbit/session/Inspire3GoldenGateSessionHost.kt`
- `BlueBitApp/app/src/desktopTest/kotlin/bluebit/fitbit/session/Inspire3DtlsHandshakeTest.kt`
- `BlueBitApp/app/src/desktopTest/kotlin/bluebit/fitbit/session/Inspire3GoldenGateSessionHostTest.kt`
- `T3_QA_REPORT.md`

### Modified

- `BlueBitApp/app/src/commonMain/kotlin/bluebit/fitbit/session/Inspire3CoapSession.kt`
  - Host initialization progress callback and observable `Initialising(layer)` transitions.
- `BlueBitApp/app/src/androidMain/kotlin/bluebit/fitbit/session/AndroidInspire3CoapSessionHost.kt`
  - Replaced the T2 fail-closed stub with the production GoldenGate runtime host, pairing
    adapter, runtime factory and CoAP response mapping.
- `BlueBitApp/app/src/androidMain/kotlin/bluebit/fitbit/Inspire3PairingHandler.kt`
  - MTU negotiation, Service Changed indications, negotiated MTU accessor and connection reset.
- `BlueBitApp/app/src/androidMain/kotlin/com/fitbit/goldengate/bindings/Bridge.kt`
- `BlueBitApp/app/src/androidMain/kotlin/com/fitbit/goldengate/bindings/io/TxSink.kt`
- `BlueBitApp/app/src/androidMain/kotlin/com/fitbit/goldengate/bindings/io/RxSource.kt`
  - Optional `logFrames` mode so production transport bytes are not retained in logcat;
    default remains `true` for diagnostics.
- `BlueBitApp/app/src/desktopTest/kotlin/bluebit/fitbit/session/Inspire3CoapSessionTest.kt`
  - Host interface update plus DTLS/CoAP failure-layer, progress-transition and
    disconnect-during-initialization tests.
- `BlueBitApp/app/src/desktopTest/kotlin/bluebit/fitbit/FitbitProviderSessionOwnerTest.kt`
  - Host interface update only.

## 4. Transport initialization sequence

1. `Inspire3CoapSession.initialise()` claims `Inspire3PeripheralOwnership` and enters
   `Initialising(BLE)`.
2. `Inspire3GoldenGateSessionHost.initialize()` reports `GATT`, calls
   `pairingOwner.pair(...)`:
   - connect existing GATT, request MTU 185, discover services;
   - enable Service Changed indications;
   - read AC2F0145, write 0x00 to parsed ephemeral characteristic;
   - enable ABBAFF02 notifications;
   - complete existing reset handshake and leave GATT open.
3. `GATTLINK` progress -> runtime factory creates `AndroidGoldenGateRuntime` with negotiated MTU
   and `txSink = { data -> txPipeline.enqueue(data) }`.
4. Session hooks attach to the pairing owner:
   - ABBAFF02 notification -> `runtime.onNotification` -> `Bridge.receiveFromBle`;
   - ABBAFF01 write completion -> `txPipeline.onWriteCompleted`.
5. Runtime start:
   - `GoldenGate.init()` + `check()`;
   - `Bridge(..., logFrames=false)`;
   - `Stack(..., DSNG, isNode=false)` with DTLS status listener;
   - `CoapEndpoint` attach;
   - assign/publish runtime resources;
   - `Bridge.start()`, `Stack.start()`, `Stack.updateMtu((negotiatedMtu - 3).coerceAtLeast(20))`.
6. `DTLS` progress -> `Inspire3DtlsHandshake.await()` waits up to 20 s for TLS state 2,
   ignoring only the documented transient `-10601` identity error and treating other state-3
   errors as terminal.
7. On `Established`, host returns
   `Connected(endpointReady=true, dtlsEstablished=true, authPrerequisitesMet=false)`.
8. On runtime construction failure, CoAP attach failure, stack start failure, terminal DTLS
   error or timeout, native resources are released in reverse order
   (`CoapEndpoint.detach/close` -> `Stack.close` -> `Bridge.close`) followed by hook detach and
   serializer abort/reset. The host returns `Connected(endpointReady=false,
   dtlsEstablished=false, authPrerequisitesMet=false, unavailableLayer=<layer>, detail=...)`;
   the session becomes `Ready` with the failing layer and returns typed
   `TransportUnavailable(layer)` for bootstrap requests while keeping the single GATT owner
   until session disconnect.
9. Pairing failure, initialization cancellation or session shutdown performs full rollback
   including `pairingOwner.disconnect()`, releasing the GATT owner and peripheral ownership.

## 5. DTLS and CoAP readiness evidence

**Implemented readiness path (code-verified):**

- Runtime reports ready only after `GoldenGate.check()`, `Bridge`/`Stack`/`CoapEndpoint`
  construction, stack start and DTLS state `2` (`TLS_STATE_SESSION`).
- DTLS timeout/error maps to `Ready(endpointReady=false, dtlsEstablished=false,
  unavailableLayer=DTLS, detail=...)`; CoAP construction/attach maps to
  `unavailableLayer=COAP`; Gattlink/Stack start maps to `unavailableLayer=GATTLINK`;
  GoldenGate init/Bridge construction maps to `unavailableLayer=GOLDENGATE`. Bootstrap
  requests return typed `TransportUnavailable(layer)`.
- `Inspire3CoapSession` publishes `Ready(endpointReady=true, dtlsEstablished=true,
  authPrerequisitesMet=false)` after DTLS establishment and continues to reject bootstrap I/O
  with `AuthUnavailable`.

**Test evidence (mocked/fake runtime):**

- `Inspire3DtlsHandshakeTest` verifies session-established, transient `-10601` then session,
  terminal error with late-session rejection, and timeout outcomes.
- `Inspire3GoldenGateSessionHostTest` verifies startup ordering, progress layers, runtime
  factory creation, serializer wiring (second TX waits for first completion), notification
  routing, pairing failure, runtime construction failure, CoAP startup failure, DTLS terminal
  failure, transient retry, DTLS timeout, shutdown/rollback idempotence, request dispatch,
  GATT-preserving transport failure states and auth-closed session boundary.

**No hardware validation was performed in T3.** The native `GoldenGate`/`Bridge`/`Stack`/
`CoapEndpoint` JNI construction is compile-verified and boundary-tested with fakes, not
executed against an Inspire 3 in this milestone. No `/sync/dump` request was sent or claimed.

## 6. Authentication limitations

- `authPrerequisitesMet` is explicitly `false` in the production host. Neither GATT connection,
  pairing reset handshake, DTLS state 2, nor a public bootstrap session is treated as
  application authentication or authorization for protected resources.
- The existing public Hello/Bootstrap PSK resolver chain (`TlsKeyResolverRegistry`) is reused
  unchanged; no per-device credentials, PSKs, keys or authentication messages are invented.
- With `Ready(endpointReady=true, dtlsEstablished=true, authPrerequisitesMet=false)`,
  `Inspire3CoapSession.getForBootstrap` returns `AuthUnavailable` without invoking the runtime.
- No protected-resource request is attempted to test authorization. `/sync/response` remains
  unresolved and no payload structure is implemented.

## 7. Tests and build results

### Desktop tests (after final common/test edits)

Command from `G:/Dev/BlueBit/BlueBitApp`:

```text
./gradlew :app:desktopTest --tests "bluebit.fitbit.*" --tests "bluebit.bluetooth.*" --console=plain
```

Result: **BUILD SUCCESSFUL — 202 tests, 0 failures, 0 errors, 0 skipped**.

Session/transport suites:

- `Inspire3CoapSessionTest` — **19/19 passed**
- `Inspire3DtlsHandshakeTest` — **4/4 passed**
- `Inspire3GattlinkTxPipelineTest` — **4/4 passed**
- `Inspire3GoldenGateSessionHostTest` — **12/12 passed**

Additional T2/T3 tests in scope: `CoapRequestLifecycleTest` 6/6,
`FitbitProviderSessionOwnerTest` 3/3, plus all existing Fitbit protocol/GATT/diagnostics and
Bluetooth suites (202 total).

### Android verification (final run)

Commands from `G:/Dev/BlueBit/BlueBitApp`:

```text
./gradlew --stop
./gradlew :app:testDebugUnitTest :app:assembleDebug --console=plain
```

Result: **BUILD SUCCESSFUL** — Android unit tests **27/27 passed**
(`FitCloudEventReducerTest` 12/12, `SdkFitCloudConnectorTest` 15/15); `:app:compileDebugKotlinAndroid`
succeeded; APK produced at `BlueBitApp/app/build/outputs/apk/debug/app-debug.apk`.

One intermediate Gradle daemon JVM crash occurred during a verification attempt; after
restarting Gradle daemons the final run above succeeded. The crash artifact was removed.

### Test type statement

All automated tests above are desktop JVM mocked/fake tests or Android JVM/compile checks.
They are not hardware validation. The native GoldenGate stack, MTU negotiation, Service Changed
procedure and actual DTLS handshake have not been executed against a physical Inspire 3 in
this milestone.

## 8. Remaining hardware requirements

Physical Inspire 3 validation is still required before claiming production transport success:

1. Validate MTU 185 request/negotiated value and Service Changed CCC handling on the real
   device with the modified `Inspire3PairingHandler`.
2. Validate that the existing pairing reset handshake followed by production GoldenGate
   `Bridge`/`Stack` startup interoperates with the device's Gattlink session initialization
   (no duplicate stack, no missed notifications, no GATT write contention).
3. Confirm DTLS reaches state 2 (`TLS_STATE_SESSION`) using the existing bootstrap PSK resolver
   chain on an arm64 device (native `libxp.so` is arm64-v8a only).
4. Confirm `CoapEndpoint` can carry a request over the production session-owned stack and that
   cancellation/native listener cleanup leaves no native resource leak.
5. Confirm reconnect and disconnect cleanly release the single GATT owner, native Stack/Bridge/
   CoapEndpoint and all session hooks.
6. Do not send protected `/sync/dump` until authentication prerequisites are independently
   established; do not claim synchronisation or `/sync/response` support.

## 9. Protected working-tree confirmation

- `HEAD` remains `2c731ab9602932281ff763156d55248321150138`.
- All non-MainActivity protected tracked hashes match the T1/T2 baseline:
  `build.gradle.kts`, FitCloud/P6 production files, `PairedDeviceCoordinator.kt`,
  `WearableProvider.kt`, `FitCloudConnector.kt`, and protected test files are unchanged.
- `MainActivity.kt` was not modified by T3; its existing T2 session wiring remains, and its
  protected FitCloud `fc_push_logo`/`fc_push_custom_dial` hunk is byte-identical to the
  pre-T3 baseline (verified by diff extraction).
- No FitCloud/P6 functionality, Fitbit Air behavior, build configuration, unrelated untracked
  work, or research artifacts were reset, cleaned, stashed, overwritten or committed.

**T3 stops here. T4/physical device validation is not started.**
