# BlueBit — Stage 1 Implementation Report

Implements `BLUEBIT_STAGE_1_FINAL_DESIGN.md` (approved). Login-only reconnect,
no AUTO, no automatic BIND, SDK init/BALANCED unchanged, P6Connector untouched.

## Files changed

| File | Change |
|---|---|
| `commonMain/.../fitcloud/FitCloudConnector.kt` | Added `events: Flow<FitCloudConnectorEvent>`; new SDK-free types `FitCloudConnectorEvent` (sealed: `StateChanged`/`Disconnected`/`ErrorOccurred`), `FitCloudDisconnectReason` (sealed, 9 objects), `FitCloudConnectorError` (retryNumber/willRetry/detail) |
| `commonMain/.../core/provider/ProviderEvents.kt` | **New.** `DisconnectClassification` (RETRYABLE/AUTHENTICATION_REJECTED/BLUETOOTH_DISABLED/TERMINAL) + `ProviderError` (ConnectorRetry/DisconnectRejected) |
| `commonMain/.../core/provider/WearableProvider.kt` | Added `errorEvents: Flow<ProviderError>` (default empty) and `disconnectClassification: StateFlow<DisconnectClassification?>?` (default null) |
| `androidMain/.../fitcloud/SdkFitCloudConnector.kt` | `events` = `Observable.merge(state.map{fused}, error.map{...}).asFlow()`; reason sampled via `getDisconnectedReason()` inside RxJava `map` before `asFlow()`; all 9 `DisconnectedReason` values mapped |
| `androidMain/.../fitcloud/FitCloudEventReducer.kt` | **New.** Single-collector reducer: ordered writes (reason→classification→DisconnectRejected error→Disconnected state), clears classification on `PRE_CONNECTING`/`CONNECTED`, maps reasons→classifications |
| `androidMain/.../fitcloud/AndroidFitCloudProvider.kt` | State collection moved from `connector.states` to `connector.events` → `eventReducer`; exposes `connectionState`, `disconnectClassification`, `errorEvents`, `lastDisconnectReason` |
| `commonMain/.../core/pairing/PairedDeviceCoordinator.kt` | `onUnexpectedDisconnect` returns early on AUTHENTICATION_REJECTED / BLUETOOTH_DISABLED / TERMINAL; null/RETRYABLE preserves retry |
| `androidUnitTest/.../FakeFitCloudConnector.kt` | Added `events` SharedFlow; `emitState` mirrors real adapter (DISCONNECTED→`Disconnected(Unknown)`); `emitEvent` helper |
| `androidUnitTest/.../SdkFitCloudConnectorTest.kt` | Proxy extended (`observerConnectorError`, `getDisconnectedReason`); +5 event tests |
| `androidUnitTest/.../FitCloudEventReducerTest.kt` | **New.** 12 reducer tests |
| `desktopTest/.../PairedDeviceCoordinatorTest.kt` | FakeProvider gained settable `disconnectClassification`; +5 gating tests |

## Implementation details vs. approved design

- **Fused single-subscription map** implemented exactly as designed:
  `observerConnectorState().map { if (DISCONNECTED) Disconnected(getDisconnectedReason()…) else StateChanged(…) }`
  merged with `observerConnectorError().map { ErrorOccurred(…) }` via
  `Observable.merge(...).asFlow()`. `states` flow retained unchanged for
  `pairedDeviceEvents` and compatibility.
- **Reason capture** is inside RxJava `map` (synchronous, emitter thread),
  before `asFlow()` buffering — Issue 1 resolved per final design.
- **Atomic ordering**: `FitCloudEventReducer.onDisconnected` writes
  `lastDisconnectReason` → `disconnectClassification` → emits
  `DisconnectRejected` (non-retryable only) → `connectionState = Disconnected`,
  all synchronously in one collector step.
- **Stale clearing**: classification cleared on `PRE_CONNECTING` and
  `CONNECTED` in stream order (not at `connect()` invocation).
- **Auth classification** anchored to `DisconnectedReason` only;
  `willRetry=false` alone never classifies as auth (tested).
- **Deviation (justified)**: provider event-handling extracted into
  `FitCloudEventReducer` (internal, androidMain) because androidUnitTest has
  no mocking framework and `AndroidFitCloudProvider` requires a `Context`.
  The reducer holds the StateFlows/SharedFlow directly — same semantics,
  fully unit-testable. Provider exposes them via `asStateFlow()`/`asSharedFlow()`.
- `getDisconnectedReason()` required explicit call syntax
  (`sdkConnector.getDisconnectedReason()`) — SDK declares it as a Kotlin
  function, not a synthetic property.

## Test results

- `:app:testDebugUnitTest` — **27 tests, all pass** (12 reducer + 11 adapter
  incl. 5 new event tests + 4 pre-existing).
- `:app:desktopTest` — **191 tests, 4 failed**: all in
  `bluebit.fitcloud.native.P6ConnectorTest` — the identical 4 failures
  documented in `BLUEBIT_STAGE_0_REPORT.md`. Evidence they are unrelated:
  `git diff HEAD` shows zero changes under `fitcloud/native/` or its tests;
  these files were committed unchanged in `23b47d049`.
- `PairedDeviceCoordinatorTest`: **13/13 pass**, including 5 new gating tests
  (auth-rejected, BT-disabled, terminal suppress; retryable allows;
  stale-classification-cleared-then-retry).

Coverage added: all 9 reason mappings (adapter + reducer), fused
DISCONNECTED event, ConnectorError field mapping, willRetry=false ≠ auth,
reason-before-state ordering, PRE_CONNECTING/CONNECTED clearing, stale
auth cannot suppress new attempt, error/state ordering, fake emit helpers.

## Authentication compatibility verification

- `reconnect()` still calls `connect(bindOrLogin=false)` → SDK LOGIN only.
- `connect()` still `bindOrLogin=true` → BIND, user-initiated only.
- No `AuthMode` reference added anywhere; AUTO unrepresentable.
- Coordinator retry calls `provider.reconnect` — LOGIN path unchanged;
  auth/BT/terminal classifications now suppress the loop entirely.
- USER_ID `bluebit_user` and diagnostic `26544037` untouched.

## Remaining issues

- `states` flow still delivers bare `DISCONNECTED` (no reason) to legacy
  consumers — intentional for compatibility; new consumers should use `events`.
- `errorEvents`/`disconnectClassification` are provider-level; multi-device
  FitCloud providers would share one connector anyway (SDK singleton).
- Subject `onError` remains a theoretical collector-kill path (unchanged
  from Stage 0; no SDK call sites found).
- UI does not yet consume `errorEvents`/`lastDisconnectReason` — Stage 2+.

**Stage 1 complete. Stopping here — no Stage 2 work begun.**
