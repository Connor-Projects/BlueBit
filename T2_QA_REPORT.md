# T2 QA Report — Inspire 3 Production Session Ownership

Date: 2026-12-20
Milestone: T7 — Inspire 3 Bootstrap Diagnostic Integration (T2)
Base commit: `2c731ab9602932281ff763156d55248321150138`

## 1. Architecture implemented

### Common session owner (`commonMain`)

- **`Inspire3BootstrapTransport`** (`bluebit/fitbit/session/Inspire3CoapSession.kt`)
  - Bootstrap-facing operation `getForBootstrap(path, query, onRequestSent)` with defaults.
  - Only `GET /sync/dump` is accepted; any other path is rejected before I/O with
    `UnexpectedResponse`.
  - Typed result model:
    - `Success(BootstrapRawResponse)` — existing transient response shape used by
      `BootstrapDiagnosticSession`; raw archive bytes are hashed and dropped by the existing
      diagnostic reducer and are never stored in session state or shown to UI.
    - `Disconnected`
    - `TransportUnavailable(layer)`
    - `AuthUnavailable`
    - `Timeout`
    - `UnexpectedResponse`
- **`Inspire3CoapSession`**
  - Single owner per connected Inspire 3 device with observable
    `StateFlow<Inspire3CoapSessionState>` (`Disconnected`, `Initialising(layer)`,
    `Ready(deviceAddress, endpointReady, dtlsEstablished, authPrerequisitesMet,
    unavailableLayer, detail)`, `TransportUnavailable`, `AuthUnavailable`, `Failed`).
  - Serialises initialisation, enforces one peripheral owner, owns the request timeout
    (default 10 s), tracks in-flight request jobs, cancels them on disconnect and uses a
    generation counter to invalidate late results.
  - `disconnect()` is idempotent: cancels pending jobs, transitions to `Disconnected`, calls
    host shutdown exactly once and releases peripheral ownership.
  - Failed host initialisation (exception, `Failed`, `Disconnected`, or cancellation) triggers
    rollback (`host.shutdown()`), releases ownership and closes the session; a closed/failed
    session cannot be reused.
  - Authentication is explicit evidence only: `authPrerequisitesMet` is passed through from
    the host; the session never infers it from BLE/DTLS. A ready endpoint with
    `authPrerequisitesMet=false` returns `AuthUnavailable` without touching the host.
- **`Inspire3PeripheralOwnership`**
  - Atomic single-owner claim with token identity, label and device address.
  - Diagnostics query `isOwnedByOther(null)` before opening GATT; a session token can be
    recognised as re-entrant during pairing.
- **`Inspire3CoapSessionManager` / `Inspire3ConnectionSessionOwner`**
  - Enforces one active session: the same address safely reuses a live session; a different
    address or closed session closes the old owner first and creates a new session.
  - `hostFactory` injection keeps the production Android host out of `commonMain` and lets
    tests supply deterministic fakes.
  - Exposes `activeSessionFlow`/`activeSession()` for later diagnostics UI wiring.
- **`Inspire3GattlinkTxPipeline`**
  - Locked production TX wrapper around the existing `GattlinkTxSerializer`.
  - Exposes enqueue (`0` accepted, platform status rejected, `133` transport failed),
    completion, timeout, abort and reset; enforces one outstanding GATT write.
- **`CoapNativeListenerCleanup` / `withCoapListenerCleanup`**
  - Idempotent native listener cleanup state shared by the CoAP client:
    - cancels once on success, error, exception, timeout or cancellation;
    - a native reference registered after cleanup is cancelled immediately;
    - duplicate cleanup is a no-op.
  - `withCoapListenerCleanup` runs cleanup in `finally` around `CoapEndpoint.sendRequest`.

### Android production boundary (`androidMain`)

- **`AndroidInspire3CoapSessionHost`**
  - Owns the one `Inspire3PairingHandler` GATT lifecycle for a connected Inspire 3 device.
  - Initialises via `pairingHandler.pairDevice(device, extraCaptureMs = 0L, ownerToken)`,
    attaches the production session hooks and creates the locked `Inspire3GattlinkTxPipeline`.
  - **Transport establishment is intentionally fail-closed.** Complete GoldenGate/DTLS/CoAP
    endpoint construction for an already-paired device is not performed because the existing
    GoldenGate/DTLS/CoAP probes each open their own GATT and native stack, and reusing them
    would duplicate BLE ownership or bypass the session. The host reports
    `endpointReady=false`, `unavailableLayer=DTLS`, `authPrerequisitesMet=false`; bootstrap
    requests return `TransportUnavailable(DTLS)` and never open a second connection or send
    unsupported traffic.
  - `shutdown()` detaches the session hooks, aborts/resets the TX pipeline and calls
    `pairingHandler.disconnect()`, releasing the GATT.
- **`CoapEndpoint.sendRequest`**
  - Now wraps native response handling in `withCoapListenerCleanup(listener::cleanupNativeListener)`;
    removes the previous negative-result-only cleanup and guarantees cleanup on cancellation
    while waiting on the deferred response.
- **`SingleCoapResponseListener`**
  - Uses `CoapNativeListenerCleanup`, so normal success/error callbacks and cancellation
    share one idempotent native-reference cancellation path.

## 2. Session lifecycle explanation

1. **Connect/acquire:** `FitbitProvider.connect` for an Inspire 3 delegates to
   `Inspire3CoapSessionManager.connect(address)` instead of running pairing directly.
   The manager reuses a live session for the same address or closes the old session and
   creates a fresh one.
2. **Claim ownership:** `Inspire3CoapSession.initialise()` atomically claims
   `Inspire3PeripheralOwnership` for the address; if another owner exists it fails with
   `TransportUnavailable(BLE)` without calling the host.
3. **Host initialisation:** the Android host runs the pairing/cache-validation/reset sequence
   through the single `Inspire3PairingHandler`, attaches session notification/write hooks
   (payload bytes are discarded without logging after attachment), prepares the serialized TX
   pipeline, and returns `Connected(endpointReady=false, unavailableLayer=DTLS,
   authPrerequisitesMet=false)`.
4. **Ready/readiness exposure:** the session enters `Ready` with explicit transport and auth
   flags. Bootstrap capture sees transport unavailable at DTLS; no request is sent.
5. **Request path (when a ready authenticated host is provided):** path guard → state/auth
   precondition → host request with timeout → generation/closed check. Requests are
   cancelled and mapped to `Disconnected` if a disconnect invalidates them; late host results
   cannot produce success.
6. **Failure rollback:** partial initialisation, host failure, exceptions or cancellation call
   host shutdown once, release peripheral ownership and close the session.
7. **Disconnect/termination:** `FitbitProvider.disconnect` calls the session owner for the
   active Inspire 3 address; the manager disconnects the session, cancels pending requests,
   shuts down the host (including `pairingHandler.disconnect()`), releases ownership and
   clears `activeSessionFlow`. `MainActivity.onDestroy` also calls
   `inspire3SessionManager.disconnectAll()` before tearing down the pairing handler.
8. **Reconnect/device change:** the manager never reuses a closed session or a session from a
   different address; the Android host resets the TX pipeline and pairing starts by cleaning
   its own stale GATT.

## 3. Files created and modified

### Created

- `BlueBitApp/app/src/commonMain/kotlin/bluebit/fitbit/session/Inspire3CoapSession.kt`
- `BlueBitApp/app/src/commonMain/kotlin/bluebit/fitbit/session/Inspire3GattlinkTxPipeline.kt`
- `BlueBitApp/app/src/commonMain/kotlin/bluebit/fitbit/protocol/CoapRequestLifecycle.kt`
- `BlueBitApp/app/src/androidMain/kotlin/bluebit/fitbit/session/AndroidInspire3CoapSessionHost.kt`
- `BlueBitApp/app/src/desktopTest/kotlin/bluebit/fitbit/session/Inspire3CoapSessionTest.kt`
- `BlueBitApp/app/src/desktopTest/kotlin/bluebit/fitbit/session/Inspire3GattlinkTxPipelineTest.kt`
- `BlueBitApp/app/src/desktopTest/kotlin/bluebit/fitbit/protocol/CoapRequestLifecycleTest.kt`
- `BlueBitApp/app/src/desktopTest/kotlin/bluebit/fitbit/FitbitProviderSessionOwnerTest.kt`
- `T2_QA_REPORT.md`

### Modified

- `BlueBitApp/app/src/commonMain/kotlin/bluebit/fitbit/FitbitProvider.kt`
  - Added optional `inspire3SessionOwner`; Inspire 3 connect/disconnect routed through it;
    active address tracked and cleared; existing generic/pairing paths untouched for tests.
- `BlueBitApp/app/src/androidMain/kotlin/bluebit/MainActivity.kt`
  - Additive session manager/host wiring and lifecycle shutdown; replaced the legacy direct
    pairing lambda. FitCloud `fc_push_logo`/`fc_push_custom_dial` hunks are unchanged.
- `BlueBitApp/app/src/androidMain/kotlin/bluebit/fitbit/Inspire3PairingHandler.kt`
  - Optional session hooks (notification routing without payload logging/dumping; write
    completion routing); serializer submission method (`submitSerializedWrite`); ownership
    guard on `pairDevice(ownerToken=...)`; clears hooks on disconnect; retains the existing
    pairing reset handshake.
- `BlueBitApp/app/src/androidMain/kotlin/bluebit/fitbit/diagnostics/`:
  - `FitbitGattDiagnostic.kt`, `FitbitGattCacheDiagnostic.kt`, `FitbitGattlinkDiagnostic.kt`,
    `GattlinkStartupDiagnostic.kt`, `DtlsBootstrapProbe.kt`, `CoapReadOnlyProbe.kt`,
    `FitbitGoldenGateDiagnostic.kt`
  - Added a peripheral-ownership gate before any diagnostic `connectGatt`/run path so
    diagnostics refuse to start while the production session owns the device.
- `BlueBitApp/app/src/androidMain/kotlin/com/fitbit/goldengate/bindings/coap/CoapEndpoint.kt`
  - Guaranteed native listener cleanup in `finally` around request lifecycle.
- `BlueBitApp/app/src/androidMain/kotlin/com/fitbit/goldengate/bindings/coap/SingleCoapResponseListener.kt`
  - Idempotent native listener cleanup through the shared common helper.

## 4. Transport ownership decisions

- **Pairing GATT:** `Inspire3PairingHandler` remains the single raw GATT owner. The session
  owns the handler's lifetime; no second GATT is opened. `FitbitProvider.disconnect` and
  `MainActivity.onDestroy` now terminate the handler through the session owner.
- **Diagnostics:** all Fitbit/Inspire 3 diagnostic GATT owners check
  `Inspire3PeripheralOwnership` before connecting. Direct diagnostic pairing calls pass
  `ownerToken=null` and are rejected while the session owns the peripheral. FitCloud/P6
  GATT discovery is intentionally untouched (different provider/device and protected scope).
- **Production TX:** after session attachment, all transport frames route through
  `Inspire3GattlinkTxPipeline` (`GattlinkTxSerializer`), whose only submission callback is
  `Inspire3PairingHandler.submitSerializedWrite`. Notification bytes after attachment are not
  logged or retained. The pairing reset handshake remains pairing control traffic.
- **GoldenGate/DTLS/CoAP endpoint:** fail-closed. Existing probes are one-shot, own their own
  GATT/native stacks and do not expose a reusable endpoint; blindly adopting them would
  duplicate BLE connections and bypass ownership. The production host therefore exposes the
  ownership boundary, explicit readiness state and typed failure (`TransportUnavailable(DTLS)`)
  rather than fabricating a working endpoint. No `/sync/response` payload or speculative GATT
  initialisation is introduced.
- **Native CoAP cleanup:** fixed at the source (`CoapEndpoint.sendRequest` plus
  `SingleCoapResponseListener`) and covered by common lifecycle tests; hardware/native
  cancellation still requires device validation.

## 5. Authentication limitations

- No per-device authentication flow is implemented in the repository beyond the existing
  public Hello/Bootstrap PSK resolvers, which were left unchanged.
- The production host hardcodes `authPrerequisitesMet=false`; BLE connection success and DTLS
  establishment are never treated as authentication or protected-resource access.
- When a mocked ready endpoint has `dtlsEstablished=true` and
  `authPrerequisitesMet=false`, `getForBootstrap` returns typed `AuthUnavailable` and makes no
  host request.
- `/sync/response` remains unresolved; no payload expectations or keys are invented.

## 6. Test results

Command run from `G:/Dev/BlueBit/BlueBitApp`:

```text
./gradlew :app:desktopTest --tests "bluebit.fitbit.*" --tests "bluebit.bluetooth.*" --console=plain
```

Result: **BUILD SUCCESSFUL** — **183 tests, 0 failures, 0 errors, 0 skipped**.

New test coverage (29 tests):

- `Inspire3CoapSessionTest` — **16/16 passed**
  - session creation/readiness; single-owner rejection; manager reuse/device-change/fresh
    reconnect; host-factory and init-failure rollback; endpoint unavailable; auth unavailable
    despite DTLS; successful mocked request; invalid path rejection; disconnect invalidation
    of pending request; timeout; unexpected response; init rollback/ownership release;
    idempotent disconnect cleanup; diagnostic gate ownership.
- `Inspire3GattlinkTxPipelineTest` — **4/4 passed**
  - one outstanding write at a time; platform refusal; non-success completion/drops;
    timeout/abort/reset.
- `CoapRequestLifecycleTest` — **6/6 passed**
  - single native cancel; duplicate cleanup no-op; cleanup-before-reference; reference after
    cleanup; cleanup on success/exception/cancellation.
- `FitbitProviderSessionOwnerTest` — **3/3 passed**
  - provider routes Inspire 3 connect through session owner; disconnect terminates session;
    owner failure produces failure/no paired event.

Existing desktop suites also passed unchanged, including
`FitbitProviderPairedEventTest` (7/7), `BootstrapDiagnosticsTest` (12/12),
`FitbitDeveloperDiagnosticsTest` (11/11), `GattlinkTxSerializerTest` (10/10), and all
Fitbit protocol/GATT/diagnostics suites.

Android command from `G:/Dev/BlueBit/BlueBitApp`:

```text
./gradlew :app:testDebugUnitTest :app:assembleDebug --console=plain
```

Result: **BUILD SUCCESSFUL** — Android unit tests **27/27 passed**
(`FitCloudEventReducerTest` 12/12, `SdkFitCloudConnectorTest` 15/15).

## 7. Build results

- `:app:compileDebugKotlinAndroid` — **BUILD SUCCESSFUL**
- `:app:testDebugUnitTest` — **BUILD SUCCESSFUL**, 27/27
- `:app:assembleDebug` — **BUILD SUCCESSFUL**
- APK produced: `BlueBitApp/app/build/outputs/apk/debug/app-debug.apk`
- Deprecation warnings are pre-existing Android API/unrelated warnings; no new build errors.

## 8. Protected baseline audit

- `HEAD` remains `2c731ab9602932281ff763156d55248321150138`.
- All 10 non-MainActivity protected tracked files match the T1/T2 baseline hashes:
  - `build.gradle.kts` `9c1a3311…` unchanged
  - `AndroidFitCloudProvider.kt` `6792e34d…` unchanged
  - `FitCloudDialInspector.kt` `f11a5059…` unchanged
  - `SdkFitCloudConnector.kt` `fb03b1fa…` unchanged
  - `FakeFitCloudConnector.kt` `b0df34bf…` unchanged
  - `SdkFitCloudConnectorTest.kt` `0714b66a…` unchanged
  - `PairedDeviceCoordinator.kt` `68eda02a…` unchanged
  - `WearableProvider.kt` `aa96a350…` unchanged
  - `FitCloudConnector.kt` `2f134d8d…` unchanged
  - `PairedDeviceCoordinatorTest.kt` `6398837c…` unchanged
- `MainActivity.kt` changed only for T2 session manager/host wiring and `onDestroy` shutdown;
  its protected FitCloud `fc_push_logo`/`fc_push_custom_dial` hunk is byte-identical to the
  pre-T2 baseline (verified by diff extraction). No FitCloud/P6 production files, research
  files, assets, or unrelated untracked paths were reset, cleaned, stashed or modified.

## 9. Blocker / fail-closed boundary and remaining work for T3

**Blocker:** complete production GoldenGate/DTLS/CoAP endpoint establishment could not be
implemented safely from existing components without hardware validation and without creating a
second BLE/GATT owner. The implemented fail-closed boundary is explicit:

- production host reports `Ready(endpointReady=false, unavailableLayer=DTLS)`,
- bootstrap requests return typed `TransportUnavailable(DTLS)` and never open a new GATT or
  send `/sync/dump`,
- authentication remains unavailable (`authPrerequisitesMet=false`).

**Remaining work for T3:**

1. Wire `Inspire3CoapSessionManager.activeSessionFlow` and current session state into
   `DeveloperDiagnosticsScreen` / Protocol Intelligence through additive `MainActivity` wiring.
2. Add one developer-only, user-triggered diagnostic capture action using the existing
   `BootstrapDiagnosticSession` and `Inspire3BootstrapTransport`; display actual session state
   (initialisation, endpoint readiness, auth availability, errors, timestamps/size/metadata/
   repeat differences) and gate duplicate/cancel/disconnect states without stale success.
3. Keep capture clearly labeled `/sync/dump` diagnostic investigation, not synchronisation;
   preserve payload-free redaction and never display raw archives or keys.
4. Either complete and hardware-validate the production GoldenGate/DTLS/CoAP owner, or keep
   the fail-closed status visible until authenticated transport prerequisites are evidenced.
5. Keep `/sync/response` unresolved and do not claim Inspire 3 synchronisation.

**Validation statement:** all passing tests above are mocked/unit/compile verification. No
physical Inspire 3 hardware validation was performed; the fail-closed transport path means
successful hardware `/sync/dump` capture is explicitly not claimed.
