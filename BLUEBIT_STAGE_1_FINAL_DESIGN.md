# BlueBit — Stage 1 Final Design Review (Read-Only)

Validates the single-event-stream architecture from
`BLUEBIT_STAGE_1_ERROR_PROPAGATION_SPEC.md` +
`BLUEBIT_STAGE_1_CONCURRENCY_REVIEW.md` before implementation.
No source modified.

---

## 1. Event ordering — `Observable.merge` analysis

### Sources

| Source Observable | Subject | Emission thread |
|---|---|---|
| `observerConnectorError()` | `u` (PublishSubject) | SDK connect/retry chain |
| `observerConnectorState()` | state Subject | same chain, same `onNext` stack |

CONFIRMED from bytecode (`base_retry.txt`): the terminal path emits
`u.onNext(ConnectorError)` at `:172`, then writes cause `y` at `:312`,
then `stateSubject.onNext(DISCONNECTED)` at `:338–343` — **all inside one
sequential call stack on one thread**. Retriable path emits `ConnectorError`
at `:172` then `PRE_CONNECTING` later on the retry timer — again ordered.

### Merge semantics (RxJava 3 contract)

- `Observable.merge` guarantees **serialized downstream `onNext`** — its
  `MergeSubscriber` drains through a queue with emit/miss counters, so
  concurrent source threads cannot invoke downstream `onNext` in parallel.
- Cross-source order = **arrival order at the merge queue**, not causal
  order. For our two subjects, emissions are causally ordered on the same
  SDK thread, so merge preserves it: `ErrorOccurred` always precedes the
  paired `Disconnected` (CONFIRMED by emission order, INFERRED stable
  across threads since both `onNext` calls happen on the same call stack).
- No loss/duplication: merge forwards every `onNext`; backpressure is not
  an issue (subjects → `asFlow` channel, BUFFERED capacity 64, conflation
  only if collector stalls — events are small and rare).

### Critical simplification discovered during review

The concurrency review proposed **two subscriptions** to
`observerConnectorState()` (one for `StateChanged`, one for boundary
`Disconnected` capture). That creates a paired-event ordering ambiguity:
`StateChanged(DISCONNECTED)` and `Disconnected(reason)` could arrive in
either order, and a suspending collector could publish
`ConnectionState.Disconnected` before the reason is stored.

**Better design — ONE subscription, reason captured inside the map:**

```kotlin
sdkConnector.observerConnectorState()
    .map { state ->                                   // RxJava map: synchronous, emitter thread
        if (state == ConnectorState.DISCONNECTED) {
            FitCloudConnectorEvent.Disconnected(
                reason = sdkConnector.disconnectedReason.toFitCloudReason() // sampled NOW, before asFlow buffering
            )
        } else {
            FitCloudConnectorEvent.StateChanged(state.toFitCloudState())
        }
    }
```

- `DISCONNECTED` **never** appears as `StateChanged` — the state and its
  classification are fused into a single atomic event.
- Reason is sampled inside `Observer.onNext` on the emitter thread,
  immediately after the SDK wrote volatile `y` — Issue 1 fully resolved,
  no slot, no reorder hazard.
- `states` convenience flow (existing consumers) can remain a separate
  direct `observerConnectorState().map{}.asFlow()` — Subject multicasts,
  an extra subscription is harmless.

### Final event model

```kotlin
// commonMain — SDK-free
sealed interface FitCloudConnectorEvent {
    data class StateChanged(val state: FitCloudConnectorState) : FitCloudConnectorEvent
    data class Disconnected(val reason: FitCloudDisconnectReason) : FitCloudConnectorEvent
    data class ErrorOccurred(val error: FitCloudConnectorError) : FitCloudConnectorEvent
}
```

Adapter:

```kotlin
val events: Flow<FitCloudConnectorEvent> = Observable.merge(
    sdkConnector.observerConnectorState().map { /* fused map above */ },
    sdkConnector.observerConnectorError()
        .map { FitCloudConnectorEvent.ErrorOccurred(it.toFitCloudError()) },
).asFlow()
```

Ordering guarantees:

- **Same-thread (CONFIRMED):** all events from one connection attempt
  arrive in SDK emission order; `ErrorOccurred` precedes `Disconnected`.
- **Concurrent-source (INFERRED):** if the SDK ever emitted error/state on
  different threads, merge still serializes `onNext` but relative order is
  arrival-dependent. Harmless here: `Disconnected` is self-contained
  (carries its own reason); correctness never depends on
  `ErrorOccurred`-before-`Disconnected`.
- **asFlow buffering:** only transports finished immutable events; cannot
  reorder (single channel, FIFO) and cannot corrupt captured reasons.

---

## 2. Atomic provider state

### The observation hazard

If provider keeps `_connectionState`, `_errors`, `lastDisconnectReason` as
independent StateFlows written by **one** collector, the coordinator can
still observe `Disconnected` before `lastDisconnectReason` if the collector
yields between writes. Two-write atomicity cannot be assumed.

### Options

| Option | Verdict |
|---|---|
| A. Multiple independent StateFlows | REJECTED — cross-flow observation race remains |
| B. Single immutable snapshot StateFlow (`ProviderConnectionSnapshot(state, disconnectReason, lastError)`) | SAFE but heavier; requires restructuring `_connectionState` consumers |
| C. Coordinator consumes `events` directly | REJECTED — leaks SDK event model into coordinator, duplicates provider mapping, breaks provider abstraction |

### Recommended: ordered writes inside ONE collector (minimal, sufficient)

Provider's single `events` collector performs, **in this order, with no
suspension between**:

```kotlin
is FitCloudConnectorEvent.Disconnected -> {
    _lastDisconnectReason.value = event.reason        // write 1: classification
    _connectionState.value = ConnectionState.Disconnected // write 2: state
}
```

- `StateFlow.value` writes are synchronous; write 1 happens-before write 2
  in program order on the same coroutine.
- Any observer that sees `connectionState == Disconnected` is therefore
  guaranteed `lastDisconnectReason.value` is already populated
  (StateFlow conflation preserves latest; no path writes Disconnected
  state without first writing the reason).
- `ConnectionState.Disconnected` is produced **only** by the `Disconnected`
  event — `StateChanged` never carries it (fused map guarantees this).
- Coordinator reads `provider.lastDisconnectReason.value` synchronously in
  its `onUnexpectedDisconnect` handler — atomic by construction.

This is Option B's guarantee achieved with two writes instead of a snapshot
object — smallest reliable design. A snapshot would only be needed if a
third concurrent writer appeared; there is none.

Provider additions:

```kotlin
private val _lastDisconnectReason = MutableStateFlow<FitCloudDisconnectReason?>(null)
val lastDisconnectReason: StateFlow<FitCloudDisconnectReason?> = _lastDisconnectReason
```

Cleared on `StateChanged(PRE_CONNECTING)` (new attempt boundary) and on
`CONNECTED` — see §4.

`errors` flow: `_errors.tryEmit(ProviderError.ConnectorRetry(e))` on
`ErrorOccurred` — informational/telemetry + retry-progress UI; **not** the
authoritative classifier (see §3).

---

## 3. Authentication classification (SDK-independent)

### Authoritative SDK facts (corrected)

- `FcAuthException` (implements `InterruptedConnectionException`) →
  `ConnectorError(retryContinue=false)` on `observerConnectorError()`,
  then `DISCONNECTED` with cause `Interrupted(FcAuthException)` →
  `DisconnectedReason.AUTH_LOGIN_FAILED` or `AUTH_BIND_FAILED`.
- `retryContinue=false` alone is **NOT** proof of auth failure — other
  `InterruptedConnectionException` subtypes and terminal BLE errors also
  produce it (INFERRED from `:62 ifne 83` covering the whole
  `InterruptedConnectionException` hierarchy).

### Classification rule

**Auth classification comes ONLY from `DisconnectedReason`** (the cause
enum is written from the actual `DisconnectedCause`, which the SDK derives
from the specific exception). `ConnectorError.retryContinue` is used only
for retry-progress reporting.

commonMain mapping (adapter-side, androidMain):

```kotlin
sealed interface FitCloudDisconnectReason {
    data object LoginRejected : FitCloudDisconnectReason      // AUTH_LOGIN_FAILED
    data object BindRejected : FitCloudDisconnectReason       // AUTH_BIND_FAILED
    data object BluetoothDisabled : FitCloudDisconnectReason  // BT_DISABLED
    data object OtaInProgress : FitCloudDisconnectReason      // DISCONNECT_DFU
    data object AutoReconnectDisabled : FitCloudDisconnectReason // AUTO_RECONNECT_DISABLED
    data object UserClosed : FitCloudDisconnectReason         // ACTIVE_CLOSE
    data object Initializing : FitCloudDisconnectReason       // INIT_STATE
    data object TemporaryDisconnect : FitCloudDisconnectReason// DISCONNECT_TEMPORARY
    data object Unknown : FitCloudDisconnectReason            // ERROR_UNKNOWN
}
```\n
`FitCloudConnectorError` (SDK-free):

```kotlin
data class FitCloudConnectorError(
    val retryNumber: Int,
    val willRetry: Boolean,        // ConnectorError.retryContinue
    val detail: String? = null,    // throwable.message — diagnostic only
)
```

Coordinator gating on `Disconnected`:

| `lastDisconnectReason` | Action |
|---|---|
| `LoginRejected` / `BindRejected` | Suppress retryLoop → surface recovery-required state (no auto-BIND, ever) |
| `BluetoothDisabled` | Suppress retryLoop (environmental; existing BT-state handling applies) |
| `OtaInProgress` / `AutoReconnectDisabled` / `UserClosed` | No retryLoop |
| `Initializing` / `TemporaryDisconnect` / `Unknown` / `null` | Existing bounded retryLoop (LOGIN-only, unchanged) |

`null` covers the theoretical case where `Disconnected` state arrived
without a `Disconnected` event — cannot happen with the fused map, but the
coordinator defaults to the safe existing behaviour (retry), matching
current semantics.

---

## 4. Stale-event handling

### Threat model

- SDK `Subject` emits in order per connection attempt; BlueBit's connect
  calls will be mutex-serialized (Stage 2).
- The `asFlow` channel + collector can lag the SDK emitter. An old
  attempt's `Disconnected(reason)` could still be *in flight* when a new
  `connect()` is invoked.

### Why attempt IDs are NOT necessary

Stream order is the correlation key:

```
attempt N:   … PRE_CONNECTING … DISCONNECTED(reason_N)
attempt N+1: PRE_CONNECTING … (only after connect() N+1)
```

The new attempt's first state (`PRE_CONNECTING`) always appears in the
stream **after** the old attempt's `Disconnected`. Therefore clearing
`_lastDisconnectReason` **in the collector on `StateChanged(PRE_CONNECTING)`**
(not at `connect()` invocation time) gives correct attribution:

- Old `Disconnected(reason_N)` processed → sets reason + `Disconnected` state.
- New attempt's `PRE_CONNECTING` processed → clears reason, sets `Connecting`.
- Any stale reason is gone before the new attempt can produce its own
  `Disconnected`.

Clearing on `connect()` invocation would be WRONG (invocation can precede
processing of old events). Clearing on `CONNECTED` is kept as belt-and-
braces for the success path.

Residual window: coordinator reads `lastDisconnectReason` for attempt N's
`Disconnected` — the read happens synchronously in its state collector,
before any new attempt's `PRE_CONNECTING` can be processed (which requires
a `connect()` call that itself requires coordinator/user action after
seeing `Disconnected`). Sufficient under current architecture.

If a future change allows overlapping `connect()` calls or multiple
connector instances, attempt IDs would become necessary — documented as a
revisit trigger, not needed now.

---

## 5. Updated unit-test plan (FakeFitCloudConnector)

`FakeFitCloudConnector` gains:

```kotlin
private val _events = MutableSharedFlow<FitCloudConnectorEvent>(extraBufferCapacity = 64)
override val events: Flow<FitCloudConnectorEvent> = _events
fun emitEvent(e: FitCloudConnectorEvent) = _events.tryEmit(e)
// keep states/errors as derived views or direct fakes for compat tests
```

Tests (androidUnitTest, `SdkFitCloudConnectorTest`/`AndroidFitCloudProviderTest`):

| # | Name | Given/When/Then |
|---|---|---|
| 1 | `events-emit-state-changed` | fake emits `StateChanged(Connected)` → collector receives it |
| 2 | `events-fused-disconnect-carries-reason` | fake emits `Disconnected(LoginRejected)` → single event, no separate state event |
| 3 | `provider-sets-reason-before-disconnected-state` | emit `Disconnected(BluetoothDisabled)` → after collector runs, `lastDisconnectReason==BluetoothDisabled` AND `connectionState==Disconnected` (assert reason readable when state observed) |
| 4 | `auth-reason-suppresses-retry` | coordinator + `Disconnected(LoginRejected)` → no `reconnect()` calls |
| 5 | `transport-reason-allows-retry` | `Disconnected(TemporaryDisconnect)` → bounded retryLoop fires LOGIN reconnect |
| 6 | `bind-reason-suppresses-retry` | `Disconnected(BindRejected)` → no retry, no BIND |
| 7 | `stale-reason-cleared-on-new-attempt` | `Disconnected(LoginRejected)` then `StateChanged(PRE_CONNECTING)` → `lastDisconnectReason==null` |
| 8 | `error-occurred-emits-provider-error` | `ErrorOccurred(willRetry=true)` → `errorEvents` emits retry-progress, connectionState unaffected |
| 9 | `retryContinue-false-alone-does-not-classify-auth` | `ErrorOccurred(willRetry=false)` with no Disconnected → NOT treated as auth rejection |
| 10 | `login-reconnect-never-binds` | retry path → connector.connect called with bindOrLogin=false only |
| 11 | `disposal-cancels-events-collector` | dispose() → no further event processing |
| 12 | `event-ordering-preserved` | emit ErrorOccurred then Disconnected → provider observes error before disconnect classification |

Adapter-side tests (SDK mocked or instrumentation-only — flagged):
verify RxJava `map` captures reason synchronously (can be unit-tested with
a fake `FcConnector`-shaped Observable if the SDK connector is mockable;
otherwise covered by code review + the fused-map structure).

---

## 6. Files to modify during implementation

| File | Change |
|---|---|
| `commonMain/.../fitcloud/FitCloudConnector.kt` | Add `events`, `FitCloudConnectorEvent`, `FitCloudConnectorState`, `FitCloudDisconnectReason`, `FitCloudConnectorError` |
| `androidMain/.../fitcloud/SdkFitCloudConnector.kt` | Implement fused RxJava map + `Observable.merge` + mappings |
| `androidMain/.../fitcloud/AndroidFitCloudProvider.kt` | Replace `states` collector with `events` collector; add `_lastDisconnectReason`; emit `ProviderError`s |
| `commonMain/.../core/connection/ConnectionState.kt` (or provider) | Expose disconnect classification to coordinator (via provider property — no ConnectionState change needed) |
| `commonMain/.../core/pairing/PairedDeviceCoordinator.kt` | Gate `retryLoop` on `provider.lastDisconnectReason` |
| `androidUnitTest/.../FakeFitCloudConnector.kt` | Add `events` + emit helpers |
| `androidUnitTest/.../*Test.kt` | New tests per §5 |

`states` flow retained for compatibility (existing UI/diagnostic consumers).

---

## 7. Remaining risks

| Risk | Level | Note |
|---|---|---|
| Cross-thread merge ordering if SDK emits on different threads | INFERRED low | Harmless — `Disconnected` is self-contained |
| `asFlow` channel overflow (>64 buffered events) | Low | Events are rare; conflation drops only intermediates, `Disconnected` always delivered |
| Collector lag + rapid connect() before old events processed | Low | Mitigated by stream-order clearing (§4); revisit if connect serialization changes |
| `retryNumber` reset semantics per attempt | Cosmetic | Not used for classification |
| Subject `onError` (theoretical, no call sites found) | Unknown | Would kill collector — same exposure as Stage 0; unchanged |
| `getDisconnectedReason()` enum-name check at impl time | Low | 9 values confirmed via javap; mapping verified during implementation |

---

## Verdict

**PASS — READY FOR IMPLEMENTATION**

The fused single-subscription map eliminates the paired-event race;
reason-before-state ordered writes give the coordinator atomic
classification; stream-order attempt boundaries make attempt IDs
unnecessary under the planned connect serialization; auth classification
is anchored to the verified `DisconnectedReason` enum, not the ambiguous
`retryContinue` flag.
