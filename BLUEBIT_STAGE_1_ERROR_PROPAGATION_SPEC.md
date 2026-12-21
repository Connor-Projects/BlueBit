# BlueBit — Stage 1 Specification: FitCloud Error Propagation

Read-only investigation. No source modified. SDK under analysis:
`com.topstep.wearkit:sdk-base/sdk-fitcloud:3.0.2.4` (bytecode-verified via
`javap -c -p`; auth semantics identical in 3.0.2.7 per prior report).

Auth constraints restated: production reconnect = LOGIN only; AUTO and
auto-BIND fallback must never appear in production paths.

---

## 1. Executive summary

The SDK exposes **two disjoint error channels**:

1. `observerConnectorError()` → `ConnectorError` events for **retryable**
   failures only (emitted once per retry attempt, before each
   `PRE_CONNECTING`).
2. `DISCONNECTED` state emission → terminal failure; the reason is *not* in
   the event — it must be sampled from `getDisconnectedReason()` /
   `getDisconnectedCause()`.

**CONFIRMED ordering guarantee:** `BaseConnector` writes the
`DisconnectedCause` (volatile field `y`) *before* emitting `DISCONNECTED`
(`base_retry.txt:312` `putfield y` precedes `:338–343` `a(DISCONNECTED)` →
`Subject.onNext`). Reading the reason inside a state collector on
`DISCONNECTED` is race-free for that emission.

**Auth failures never reach `observerConnectorError()`** —
`FcAuthException implements InterruptedConnectionException`, which aborts
the retry chain before the `ConnectorError` onNext. Auth failure is only
distinguishable via `DisconnectedReason.AUTH_LOGIN_FAILED` /
`AUTH_BIND_FAILED` sampled at DISCONNECTED.

Recommended design: extend `FitCloudConnector` with **one** additional flow
of disconnect info sampled at the DISCONNECTED edge, plus one flow for
retryable `ConnectorError`s — both SDK-free.

---

## 2. Verified SDK error behaviour (3.0.2.4)

### 2.1 `observerConnectorError()` — `ConnectorError` stream

- Implementation: `internal.e.observerConnectorError()` →
  `BaseConnector.observeError()` → `Subject u` (`internal.a`).
- Emission site: `internal.a$h$a.a(Throwable)` retryWhen handler,
  `base_retry.txt:152–172`:
  `u.onNext(new ConnectorError(throwable, retryNumber, retryContinue, bleScanException))`
  where `retryNumber` = `AtomicInteger v.getAndIncrement()` and
  `retryContinue = !(t instanceof InterruptedConnectionException) &&
  AutoReconnectMode.canRetryContinue()`.
- Immediately after onNext, `PRE_CONNECTING` is emitted (`:277–282`) —
  **ConnectorError always precedes the retry's PRE_CONNECTING**.
- Can emit **multiple times** — once per retriable failure/retry attempt;
  `retryNumber` increments monotonically per connection session
  (`AtomicInteger`, reset semantics per connect not fully traced — see §15).
- The Subject only ever receives `onNext` — it does not error/complete.

### 2.2 Which errors bypass `observerConnectorError()`

`InterruptedConnectionException` (superinterface of `FcAuthException`):
`retryContinue=false` → abort path (`base_retry.txt:295–349`):

```
a(throwable) → DisconnectedCause.Interrupted(cause)   // :305–312, stored in volatile y
log "retry abort _disconnectedCause:%s"
a(DISCONNECTED)                                       // :338–343 → Subject.onNext
the outer stream → Observable.error → connectError → performClose
```

→ **No `ConnectorError` onNext on this path.** CONFIRMED.

### 2.3 `getDisconnectedReason()` — `internal.e:2263–~2330`

Reads `BaseConnector.getDisconnectedCause()` (volatile `y`) **fresh on every
call** and maps `DisconnectedCause` subclass → `DisconnectedReason`:

| `DisconnectedCause` | `DisconnectedReason` |
|---|---|
| `InitState` | `INIT_STATE` |
| `BtDisabled` | `BT_DISABLED` |
| `ActiveClose` | `ACTIVE_CLOSE` |
| `ActiveDisconnect(customType==1)` | `DISCONNECT_DFU` |
| `ActiveDisconnect(other)` | `DISCONNECT_TEMPORARY` |
| `Interrupted` + cause `FcAuthException` reason byte `1` | `AUTH_LOGIN_FAILED` |
| `Interrupted` + cause `FcAuthException` other | `AUTH_BIND_FAILED` |
| `Interrupted` + other cause | `ERROR_UNKNOWN` |
| `AutoReconnectDisabled` | `AUTO_RECONNECT_DISABLED` |
| else | `ERROR_UNKNOWN` |

`DisconnectedReason` enum (sdk-base, `javap` verified — 9 constants):
`INIT_STATE, ACTIVE_CLOSE, BT_DISABLED, DISCONNECT_TEMPORARY, DISCONNECT_DFU,
AUTH_LOGIN_FAILED, AUTH_BIND_FAILED, AUTO_RECONNECT_DISABLED, ERROR_UNKNOWN`.

`DisconnectedCause` subclasses: `InitState, BtDisabled, ActiveClose,
ActiveDisconnect, Interrupted, AutoReconnectDisabled, ErrorUnknown`
(plus `isAllowAutoReconnect()` on the base).

### 2.4 Answers to the task's questions

1. **Errors reaching `observerConnectorError()`:** retriable transport/
   protocol failures only — anything not `InterruptedConnectionException`
   while `AutoReconnectMode.canRetryContinue()`. CONFIRMED.
2. **Bypassing it → DISCONNECTED:** all `InterruptedConnectionException`s
   (`FcAuthException`, and any other implementers), plus terminal causes
   written on other abort paths (`ActiveDisconnect`, `BtDisabled`,
   `AutoReconnectDisabled`, `ErrorUnknown`). CONFIRMED for Interrupted;
   other causes written via `a(Throwable)`/`disconnect(...)` paths —
   INFERRED same ordering (same `y`-then-emit pattern, `base_a.txt:1295–1312`).
3. **Disconnect reasons available:** the 9-value enum above.
4. **Auth vs Bluetooth distinguishable:** YES — `AUTH_LOGIN_FAILED` /
   `AUTH_BIND_FAILED` vs `BT_DISABLED` / `ERROR_UNKNOWN` etc.
5. **Cause available synchronously at DISCONNECTED:** YES — volatile `y`
   written before state emission (`base_retry.txt:312` < `:338`).
6. **Duplicate events:** `ConnectorError` repeats per retry (by design,
   `retryNumber` increments). DISCONNECTED emits once per abort.
7. **SDK auto-retry:** retriable errors → `PRE_CONNECTING` + timer backoff
   (foreground-dependent delay computation, `:188–277`); >25 retries sets
   flag `E` (give-up path leading to `AutoReconnectDisabled` — INFERRED
   from `:322–328`); `InterruptedConnectionException` never retried.

### 2.5 State/error Subject error behaviour

Both state and error channels are RxJava `Subject`s fed only via `onNext`;
no `onError`/`onComplete` call sites were found in the inspected paths —
upstream-flow exception risk is theoretical. INFERRED (Subjects could still
receive onError from untraced paths; treat as possible).

---

## 3. Current BlueBit propagation — CONFIRMED

```
SdkFitCloudConnector.states = observerConnectorState().asFlow().map{…}
        │
        ▼
AndroidFitCloudProvider init: states.onEach { map→ConnectionState }.launchIn(scope)
        │   (only observerConnectorState consumed)
        ▼
ConnectionState { Disconnected, Connecting, DiscoveringServices, Connected, … }
        │
        ├──► BlueBitAppShell DeviceDetail (isConnected, connecting, statusNote)
        └──► PairedDeviceCoordinator.observeConnectionState
                Connected→Disconnected ⇒ onUnexpectedDisconnect ⇒ retryLoop ⇒ provider.reconnect (LOGIN)
```

**Swallowed today:** `observerConnectorError()` never collected;
`getDisconnectedReason()/getDisconnectedCause()` never called;
`ConnectionState.Error`/`Failed` never emitted by this provider;
auth failure ⇒ plain `Disconnected` ⇒ coordinator may burn 3 LOGIN retries
then give up silently.

---

## 4. Identified problems

1. Auth failures indistinguishable from transport drops → pointless LOGIN
   retries (safe but futile) and no user-actionable signal.
2. `AUTH_LOGIN_FAILED` on a legacy/unbound record should produce a
   "re-pair required" state, not generic disconnect.
3. `BT_DISABLED` should pause retries, not burn attempts.
4. Retriable `ConnectorError`s are invisible — no "reconnecting (n)" UX.
5. No ordering guarantee *across* separate flows unless designed carefully
   (§10).

---

## 5. Proposed interface additions — `FitCloudConnector` (commonMain)

Keep it minimal — **two new members**, both SDK-free:

```kotlin
/** Retriable connector errors (maps SDK ConnectorError). */
val errors: Flow<FitCloudConnectorError>

/** Terminal disconnect info, sampled once per DISCONNECTED emission. */
val disconnects: Flow<FitCloudDisconnect>

data class FitCloudConnectorError(
    val retryNumber: Int,
    val retryContinue: Boolean,
    val throwableMessage: String?,   // no SDK types cross the seam
)

data class FitCloudDisconnect(
    val state: FitCloudConnectorState,   // always DISCONNECTED today; kept for future-proofing
    val reason: FitCloudDisconnectReason,
)

enum class FitCloudDisconnectReason {
    INIT_STATE, ACTIVE_CLOSE, BT_DISABLED, DISCONNECT_TEMPORARY,
    DISCONNECT_DFU, AUTH_LOGIN_FAILED, AUTH_BIND_FAILED,
    AUTO_RECONNECT_DISABLED, ERROR_UNKNOWN,
}
```

Rationale for sampling-at-edge design (vs exposing raw reason getter):

- `getDisconnectedReason()` is a **pull** API; BlueBit needs push
  semantics aligned with the state stream. The adapter converts the
  DISCONNECTED `onNext` into a `FitCloudDisconnect` carrying the reason
  sampled synchronously — preserving the SDK's write-before-emit ordering.
- A single `disconnects` flow (rather than a reason getter) keeps event
  ordering trivially correct: reason and state are one event.
- `errors` flow is disjoint by construction (retriable-only upstream), so
  two flows cannot interleave contradictory terminal events.

Alternative considered and rejected: exposing
`fun disconnectedReason(): FitCloudDisconnectReason?` — pull API invites
stale reads if called after a newer attempt overwrote `y`; push-at-edge is
strictly safer.

---

## 6. Proposed adapter implementation — `SdkFitCloudConnector`

```kotlin
override val errors: Flow<FitCloudConnectorError> =
    sdkConnector.observerConnectorError()
        .asFlow()
        .map { FitCloudConnectorError(it.retryNumber, it.retryContinue,
                                      it.throwable?.message) }

override val disconnects: Flow<FitCloudDisconnect> =
    sdkConnector.observerConnectorState()
        .asFlow()
        .filter { it == ConnectorState.DISCONNECTED }
        .map {
            FitCloudDisconnect(
                state = FitCloudConnectorState.DISCONNECTED,
                reason = sdkConnector.disconnectedReason.toFitCloudReason(),
            )
        }
```

- `observerConnectorError()` → `observeError()` → Subject `u` — same
  `asFlow()` cancellation semantics as `states` (CONFIRMED pattern).
- Reason sampled **inside the map**, i.e. on the collector thread
  immediately after the SDK's onNext — `y` was written before emission, so
  the value is fresh. Between emission and read, another abort would require
  a full new connect+fail cycle — not possible in the same tick.
  (INFERRED safe; the only overwrite source is a subsequent connection
  attempt, which BlueBit serializes through its own connect path later.)
- Enum mapping is exhaustive over the 9 `DisconnectedReason` values;
  unknown future values → `ERROR_UNKNOWN` via `else` (forward-compat).

---

## 7. Proposed provider behaviour — `AndroidFitCloudProvider`

In `init`, alongside the existing `states` collector (same `scope`):

```kotlin
connector.errors
    .onEach { err -> _errors.tryEmit(ProviderError.Retrying(err.retryNumber)) }
    .launchIn(scope)

connector.disconnects
    .onEach { d -> handleDisconnect(d.reason) }   // emits ProviderError + ConnectionState.Failed where appropriate
    .launchIn(scope)
```

`handleDisconnect` mapping (proposal):

| `FitCloudDisconnectReason` | Provider action |
|---|---|
| `AUTH_LOGIN_FAILED` | emit `AuthRejected(LOGIN_FAILED)`; `_connectionState = Failed("login rejected")` — **terminal** |
| `AUTH_BIND_FAILED` | emit `AuthRejected(BIND_FAILED)`; `Failed` — terminal |
| `BT_DISABLED` | emit `BluetoothDisabled`; `Disconnected` — coordinator pauses retries |
| `ACTIVE_CLOSE` / user-initiated | plain `Disconnected` (coordinator already has `userDisconnect` marker) |
| `DISCONNECT_TEMPORARY` / `AUTO_RECONNECT_DISABLED` / `ERROR_UNKNOWN` / `INIT_STATE` / `DISCONNECT_DFU` | `Disconnected` + `Transport(detail)` error event |

State-flow mapping (`states` collector) stays **unchanged** — DISCONNECTED
still maps to `ConnectionState.Disconnected`; the richer signal travels on
`errorEvents`. Rationale: keeps `ConnectionState` consumers stable; the
coordinator/UI distinguish via the new error flow rather than overloading
the state enum in Stage 1. (Stage 2+ may add `Failed`/`RepairRequired`
states if desired.)

`WearableProvider` addition (commonMain, default no-op):

```kotlin
val errorEvents: Flow<ProviderError> get() = emptyFlow()
```

with `ProviderError` sealed type per patch spec §1.4
(`AuthRejected`, `Transport`, `Retrying`, `BluetoothDisabled`).

---

## 8. Event ordering & concurrency

- **Within `disconnects`:** trivially ordered — one event per DISCONNECTED.
- **`errors` vs `disconnects`:** disjoint upstream sources; a retriable
  failure emits `ConnectorError` then `PRE_CONNECTING` (never DISCONNECTED),
  an abort emits only DISCONNECTED. No contradictory interleaving possible.
- **`states` vs `disconnects`:** both derive from the same
  `observerConnectorState()` Observable — **two independent subscriptions**
  to the same Subject. RxJava `Subject` delivers onNext to each subscriber
  in subscription order on the emitting thread; both flows see identical
  sequences. The `disconnects` collector samples the reason at its own
  onNext — still before any subsequent SDK write (same argument as §6).
  Ordering between the two collectors is not guaranteed, but they carry
  redundant info (state + reason), so no correctness dependency exists.
- **Stale events:** `disconnects`/`errors` are cold Flows re-collected per
  provider instance; SDK Subjects don't replay — a new connection attempt
  cannot receive the previous attempt's DISCONNECTED (it already fired).
  `retryNumber` may continue incrementing across attempts (AtomicInteger
  not confirmed reset — see §15) — cosmetic only.
- **Alternative single-stream design** (rejected for Stage 1): merging
  states+errors+disconnects into one `Flow<FitCloudConnectorEvent` would
  guarantee global ordering but complicates the existing `states` consumer
  contract; two focused flows are simpler and sufficient.

---

## 9. Lifecycle & collector failure

- Both new collectors join the existing provider `scope`
  (`SupervisorJob + Dispatchers.Default`) — cancelled by `dispose()`.
- If `errors`/`disconnects` collector throws (e.g. adapter map throws on a
  weird SDK value), that child dies silently (SupervisorJob) — **same
  weakness as the existing `states` collector** (documented in Stage-0
  review). Recommendation for implementation: wrap the `onEach` bodies in
  `runCatching`/`tryEmit`-safe code and/or add `.catch{}` logging — minimal,
  no auto-restart (recovery semantics deferred; the SDK Subjects don't
  error in practice).
- Upstream `asFlow()` errors (theoretical): surface as collector failure —
  acceptable; no data loss beyond the frozen state already documented.

---

## 10. Retry-policy compatibility

| Mechanism | Interaction |
|---|---|
| SDK `AutoReconnectMode.BALANCED` | unchanged — drives `ConnectorError`/`PRE_CONNECTING` retries; `errors` flow merely *observes* them |
| `PairedDeviceCoordinator.retryLoop` | must be gated: skip when last error was `AuthRejected`/`BluetoothDisabled`. Requires coordinator to collect `provider.errorEvents` (new collector in `start()`). Stage-1 spec includes the gating hook; the coordinator change itself is part of implementation. |
| LOGIN-only reconnect | untouched — `reconnect()` still `bindOrLogin=false`; auth failure now *surfaces* instead of silently retrying |
| User BIND (`connect()`) | `AUTH_BIND_FAILED` now visible; BIND path unchanged |
| Duplicate retries | none introduced — `errors` is observe-only; coordinator gating *reduces* retries |

No auth semantics change anywhere in this design.

---

## 11. Unit-test plan (`FakeFitCloudConnector` + `SdkFitCloudConnectorTest`)

Extend `FakeFitCloudConnector` with `errorsFlow`/`disconnectsFlow`
(`MutableSharedFlow`s) + `emitError()`/`emitDisconnect()` helpers.

Provider-level tests need the `FitCloudConnector` seam (already injected).
Coordinator tests fake `WearableProvider` incl. `errorEvents`.

| # | Test | Given/When/Then |
|---|---|---|
| E1 | Retriable error propagation | fake emits `FitCloudConnectorError(3,true,"gatt")` → `provider.errorEvents` gets `Retrying(3)`; `connectionState` unchanged |
| E2 | Auth login failure | fake emits `disconnects(DISCONNECTED, AUTH_LOGIN_FAILED)` → `errorEvents` `AuthRejected(LOGIN_FAILED)`; coordinator starts **no** retryLoop |
| E3 | Auth bind failure | same with `AUTH_BIND_FAILED` → `AuthRejected(BIND_FAILED)`, terminal |
| E4 | BT disabled | `BT_DISABLED` → `BluetoothDisabled` event; retries suppressed |
| E5 | Transport disconnect | `ERROR_UNKNOWN`/`DISCONNECT_TEMPORARY` → `Transport` event; retryLoop still allowed |
| E6 | Unknown SDK value | adapter maps unrecognized reason → `ERROR_UNKNOWN` (forward-compat `else`) |
| E7 | Duplicate events | two identical `disconnects` emissions → two events, no dedup/crash |
| E8 | Ordering | emit `errors(1)` then `disconnects(AUTH_LOGIN_FAILED)` → collector sees error-then-disconnect in order |
| E9 | Disposal | `provider.dispose()` → both flows stop emitting; fake records no further collector activity |
| E10 | Collector failure | `onEach` throws once → child dies, `scope` alive, `connectionState` frozen (documents known weakness; no restart asserted) |
| E11 | LOGIN never BINDs | `reconnect()` → fake `connectCalls[0].bindOrLogin == false` (regression guard) |
| E12 | AUTO never selected | no API path produces AUTO — assert interface has no AuthMode exposure (compile-time) + fake records only boolean |
| E13 | Stale-event isolation | disconnect emitted, then new `connect()` → old disconnect doesn't retroactively mark new attempt (events are push-once; assert no replay into new collection) |
| E14 | Adapter reason sampling | proxy `observerConnectorState` emits DISCONNECTED after stubbed `getDisconnectedReason`→`AUTH_LOGIN_FAILED` → `disconnects` carries `AUTH_LOGIN_FAILED` (needs Proxy stub for `getDisconnectedReason` — extend `CallLog`) |
| E15 | Adapter error mapping | proxy `observerConnectorError` emits `ConnectorError(t, 7, true, null)` → `errors` carries `retryNumber=7, retryContinue=true` |

## 12. Files to modify during implementation

| File | Change |
|---|---|
| `commonMain/.../fitcloud/FitCloudConnector.kt` | add `errors`, `disconnects`, `FitCloudConnectorError`, `FitCloudDisconnect`, `FitCloudDisconnectReason` |
| `androidMain/.../fitcloud/SdkFitCloudConnector.kt` | implement both flows + enum mapping |
| `androidMain/.../fitcloud/AndroidFitCloudProvider.kt` | collect both flows; `handleDisconnect`; emit `ProviderError`s |
| `commonMain/.../core/provider/` (new `ProviderError.kt`) | sealed error types |
| `commonMain/.../core/provider/WearableProvider.kt` | `errorEvents` default |
| `commonMain/.../core/pairing/PairedDeviceCoordinator.kt` | collect `errorEvents`; gate `retryLoop` on auth/BT-disabled |
| `androidUnitTest/.../FakeFitCloudConnector.kt` | new flows + emit helpers |
| `androidUnitTest/.../SdkFitCloudConnectorTest.kt` + new provider/coordinator tests | E1–E15 |

Unchanged: auth selection, userIds, SDK init, `P6Connector`, stores,
transport, `AutoReconnectMode.BALANCED`.

## 13. Risks, unresolved questions, assumptions

- **UNKNOWN:** whether `retryNumber` (`AtomicInteger v`) resets per
  connection attempt — cosmetic only.
- **INFERRED:** `y` cannot be overwritten between DISCONNECTED onNext and
  the adapter's reason read — requires a full new connect+fail cycle;
  safe under BlueBit's serialized connect model (mutex arrives Stage 2+).
- **UNKNOWN:** whether SDK Subjects can ever receive `onError` — no call
  sites found; treated as theoretical.
- **UNKNOWN:** `DisconnectedCause.ErrorUnknown` wrapping — reason collapses
  to `ERROR_UNKNOWN`; detail only in `getDisconnectedCause()` throwable —
  not propagated in Stage 1 (could add `detail: String?` later).
- **Assumption:** `observerConnectorError` Subject emits on SDK threads;
  `asFlow` handles thread-hop (same as `states` — proven pattern).
- **Risk:** coordinator gating depends on `errorEvents` timing vs
  `observeConnectionState`'s DISCONNECTED→retryLoop path — the error event
  and state event are emitted from different collectors; a retryLoop could
  launch before `AuthRejected` arrives. **Mitigation:** coordinator should
  also re-check `provider`'s latest error state (e.g. `errorEvents` replay=1
  or a `StateFlow`-backed last-error) rather than relying solely on event
  order — flagged for implementation.

## 14. Readiness

Specification is implementation-ready for Stage 1 with the §13 caveats
noted. Auth semantics untouched; design is observe-only.
