# BlueBit — Stage 1 Final Source Audit (Read-Only)

Independent audit of the Stage 1 implementation against
`BLUEBIT_STAGE_1_FINAL_DESIGN.md`. No files modified.

---

## 1. Overall verdict: **PASS WITH CAVEATS**

The implementation matches the approved design on every load-bearing
requirement: fused synchronous reason capture, single ordered event stream,
reason-before-state publication, stream-order stale clearing, and
classification-gated retry. Caveats are minor, documented below — none are
blocking. Two residual races are fail-safe (they degrade to the historical
retry behaviour, never to unsafe BIND/AUTO).

---

## 2. Architecture review (verified)

```
FcConnector.observerConnectorState() ──RxJava map (fused)──┐
FcConnector.observerConnectorError() ──RxJava map──────────┼─ Observable.merge ──asFlow──▶
                                                                                     FitCloudConnector.events
                                                                                              │ single collector
                                                                                              ▼
                                                                              FitCloudEventReducer.onEvent
                                                                              (AndroidFitCloudProvider.init:72-74)
                                                                                     │
                                              connectionState / disconnectClassification /
                                              lastDisconnectReason / errorEvents ────────┼──▶ PairedDeviceCoordinator
                                                                                              (gating at :124-130)
```

- `SdkFitCloudConnector.events` (`SdkFitCloudConnector.kt:37-50`) is a
  single `Flow<FitCloudConnectorEvent>` built from `Observable.merge` of
  two RxJava-mapped observables, converted once via `asFlow()`.
- The provider collects **only** `connector.events` (`AndroidFitCloudProvider.kt:72-74`)
  — no second event stream reconstructs disconnects. `connector.states`
  remains for `pairedDeviceEvents` (`:262`) and compatibility.
- `FitCloudEventReducer` (`FitCloudEventReducer.kt:28-102`) is the sole
  writer of `connectionState`, `disconnectClassification`,
  `lastDisconnectReason`, `errors` — no competing writers exist.

---

## 3. RxJava event ordering — evidence

**Verified (source):**

- Reason sampled inside RxJava `map` at `SdkFitCloudConnector.kt:38-46` —
  `sdkConnector.getDisconnectedReason()` executes inside `Observer.onNext`
  on the SDK emitter thread, before `asFlow()` buffering. No downstream
  Flow operator reads `getDisconnectedReason()` (grep: only call site is
  line 41).
- `DISCONNECTED` can never appear as `StateChanged`: the fused `if` at
  `:39-45` routes it exclusively to `FitCloudConnectorEvent.Disconnected`.
- `states` flow unchanged (`:24-27`), still emits bare `DISCONNECTED` for
  legacy consumers — compatibility preserved.
- All nine `DisconnectedReason` values mapped explicitly
  (`:138-149`) with `else → Unknown` for forward compatibility.

**Merge ordering (evidence + inference):**

- SDK bytecode (`base_retry.txt`, verified earlier): `u.onNext(ConnectorError)`
  at `:172` precedes cause-write `:312` and `stateSubject.onNext(DISCONNECTED)`
  at `:338-343`, all on one call stack/thread. RxJava `merge` serializes
  downstream `onNext` through its drain loop, so arrival order = SDK
  emission order: `ErrorOccurred` before `Disconnected`. **CONFIRMED** for
  the terminal path; **INFERRED** stable if the SDK ever emits on multiple
  threads (harmless anyway — `Disconnected` is self-contained).
- `merge` cannot lose or duplicate events: both upstreams are SDK Subjects
  (multicast, resubscribable); each `asFlow()` subscription is independent.
  `observerConnectorState()` is invoked once for `states` and once inside
  `events` — two subscriptions to the same underlying subject; both receive
  every emission (Subject semantics). **CONFIRMED** by SDK Subject usage
  in bytecode; the exact `observerConnectorState()` return-type wrapping
  (e.g. `.hide()`) is **INFERRED** but irrelevant to correctness.

---

## 4. Reducer publication ordering — evidence

`FitCloudEventReducer.onDisconnected` (`:65-73`) executes, in program order
on the single collector coroutine:

1. `lastDisconnectReason.value = reason` (`:67`)
2. `disconnectClassification.value = classification` (`:68`)
3. `errors.tryEmit(DisconnectRejected)` for non-RETRYABLE (`:69-71`)
4. `connectionState.value = Disconnected` (`:72`)

**Actual guarantee (honest analysis):** `MutableStateFlow.value` writes are
synchronous volatile writes, but the *collector* observing
`connectionState` resumes asynchronously. The guarantee is:

- Any thread that observes `connectionState.value == Disconnected` **after**
  step 4 is guaranteed steps 1-2 are visible — same-thread program order +
  StateFlow's atomic value semantics (CONFIRMED).
- The coordinator's `connectionState.collect` (`PairedDeviceCoordinator.kt:104`)
  receives `Disconnected` only after the provider's collector performed all
  four writes (the StateFlow conflation delivers the latest value; the
  collector coroutine is resumed after the writes complete). When it then
  reads `provider.disconnectClassification?.value` (`:124`), the
  classification write is already globally visible. **CONFIRMED** for the
  normal path.
- Caveat (see §9): a *subsequent* event (`PRE_CONNECTING`) processed before
  the coordinator's collector resumes can clear the classification first —
  the read then returns `null` → retry proceeds. Fail-safe direction.

**Clearing correctness:** `PRE_CONNECTING` and `CONNECTED` clear both
fields (`:48-53`). `CONNECTING`, `PRE_CONNECTED`, `DISCONNECTED`-as-
StateChanged (unreachable via events but handled), and `ErrorOccurred`
cannot clear — verified by inspection of the `when` at `:45-55`.
`ErrorOccurred` touches only `errors` (`:75-83`). No unrelated event can
clear a live classification.

**Nine-reason mapping** (`:85-101`): LoginRejected/BindRejected→
AUTHENTICATION_REJECTED; BluetoothDisabled→BLUETOOTH_DISABLED;
OtaInProgress/AutoReconnectDisabled/UserClosed→TERMINAL;
Initializing/TemporaryDisconnect/Unknown→RETRYABLE. Exhaustive `when` over
the sealed interface — compiler-enforced.

---

## 5. Coordinator retry lifecycle — findings

`PairedDeviceCoordinator.onUnexpectedDisconnect` (`:119-138`):

- `AUTHENTICATION_REJECTED`, `BLUETOOTH_DISABLED`, `TERMINAL` → early
  `return` before any `retryJobs` entry — **no retry loop launched**
  (CONFIRMED, `:124-130`).
- `RETRYABLE` and `null` (including providers that don't override
  `disconnectClassification` — FitbitProvider, desktop FitCloudProvider,
  test fakes) → `else -> Unit` → existing loop unchanged (CONFIRMED).
- Retry timing/backoff untouched: `retryLoop` (`:145-162`) identical —
  `delayFor(attempt)`, `maxAttempts`, `connectionState` re-check,
  `userDisconnectedKeys` checks all preserved.
- Suppression is **per-disconnect-event, not permanent**: nothing latches.
  A later disconnect with RETRYABLE/null classification retries normally
  (test `stale auth classification cleared before new attempt allows
  retry` proves the end-to-end path).
- User-initiated reconnect after suppression: `userConnect`/`connect`
  paths unchanged; `restoreOnLaunch`/`reconnect` unaffected by the gate
  (the gate only guards the *automatic* retry loop). **CONFIRMED** — a
  suppressed auth failure leaves the device unmanaged-for-retry but fully
  reconnectable on user action.
- No double-processing: `errorEvents` is consumed by nobody in production
  yet; `disconnectClassification` is read once per `onUnexpectedDisconnect`
  call; `pairedDeviceEvents` uses `connector.states` (CONNECTED only) —
  disjoint paths, no overlap (CONFIRMED).
- `wasConnected` resets before the gate (`:112-114`), so a suppressed
  disconnect correctly re-arms detection for the *next* unexpected drop.

**Behavioural side-effect worth noting (verified, acceptable):**
`provider.disconnect()` → `connector.close()` → SDK `ACTIVE_CLOSE` →
`UserClosed` → TERMINAL → retry suppressed even if the caller forgot
`coordinator.userDisconnect()`. This is strictly safer than before (user
closes no longer risk a retry loop) — an improvement, not a regression.

---

## 6. Authentication compatibility — verified

| Requirement | Evidence |
|---|---|
| Reconnect = LOGIN only | `AndroidFitCloudProvider.kt:137-138` `bindOrLogin = false` — unchanged |
| First connect = BIND, user-initiated | `:114-115` `bindOrLogin = true` — unchanged |
| Diagnostic LOGIN | `testConnectLogin` `:168-169` `bindOrLogin = false`, userId `26544037` — unchanged |
| No AUTO | `grep AuthMode` → zero hits in app source; `FitCloudAutoReconnectMode` is transport policy, not auth |
| No auto-BIND fallback | No new connect paths; coordinator only calls `provider.reconnect` |
| `bluebit_user` | `USER_ID` const `:343` unchanged |
| BALANCED | `:76` unchanged |
| SDK init / P6Connector / pairing store | untouched (see §7) |

---

## 7. Git diff scope review

`git diff HEAD --stat`: 8 files, +403/−16 — exactly the Stage 1 file set:

- Modified: `FitCloudConnector.kt`, `SdkFitCloudConnector.kt`,
  `AndroidFitCloudProvider.kt`, `PairedDeviceCoordinator.kt`,
  `WearableProvider.kt`, `FakeFitCloudConnector.kt`,
  `SdkFitCloudConnectorTest.kt`, `PairedDeviceCoordinatorTest.kt`
- New: `FitCloudEventReducer.kt`, `FitCloudEventReducerTest.kt`,
  `ProviderEvents.kt`

- `P6Connector.kt` and all of `fitcloud/native/` — **zero diff**;
  last commit touching them is `23b47d049` (Stage 0 batch).
- No build.gradle/dependency changes; no unrelated refactors.
- `FitCloudProvider` (desktopMain) and `FitbitProvider` inherit the new
  `WearableProvider` defaults (`errorEvents=emptyFlow()`,
  `disconnectClassification=null`) → behaviour identical to pre-Stage-1.
- Stage 0 seam intact: `connector` constructor param default unchanged.

---

## 8. Test results

Reported and re-verified against test-result XMLs:

- `testDebugUnitTest`: **27/27 pass** (12 `FitCloudEventReducerTest` +
  11 `SdkFitCloudConnectorTest` + 4 others).
- `PairedDeviceCoordinatorTest`: **13/13 pass** — XML confirms, including
  all 5 new gating tests.
- `desktopTest`: **187/191** — 4 failures, all in
  `P6ConnectorTest` (sequence-id reset, NACK retransmit, send-without-ack,
  encrypted-flag mirror).

**Baseline evidence for the 4 failures:** `BLUEBIT_STAGE_0_REPORT.md`
documented the *identical* 4 `P6ConnectorTest` failures before any Stage 1
work; `git diff` proves `fitcloud/native/` is byte-identical to that
baseline. What this establishes: the failures cannot be caused by Stage 1
diff content. What it does **not** establish: whether they were failing
before Stage 0's commit (they were first observed during Stage 0's test
run, after the native stack was added in the same commit batch) — they are
pre-existing relative to Stage 1 but their origin predates this audit's
scope. They are timing/ack-timeout assertions in native protocol code,
unrelated to connector events.

---

## 9. Remaining defects, races, unverified assumptions

| # | Item | Severity | Assessment |
|---|---|---|---|
| 1 | Coordinator reads `disconnectClassification` asynchronously; a fast new attempt's `PRE_CONNECTING` can clear it first → `null` → retry proceeds on an auth failure | Low | Fail-safe: bounded LOGIN-only retries, never BIND. Requires user/restore reconnect within the collector-resume window (~ms). Acceptable. |
| 2 | `errors.tryEmit` silently drops when >16 events pending without a collector | Low | Events are rare (per-retry); production has no `errorEvents` consumer yet. Cosmetic until UI subscribes. |
| 3 | `errorEvents`/`disconnectClassification` are provider-scoped, not per-device | Low | SDK connector is a singleton — one device per provider by design. |
| 4 | SDK Subject `onError` would kill the events collector (no restart) | Low/Unknown | Same exposure as Stage 0; no SDK call sites found; unchanged risk. |
| 5 | `observerConnectorState()` invoked twice (states + events) — assumes SDK returns independently-subscribable observables over the same subject | Low | Subject semantics confirmed in bytecode; if the SDK returned a one-shot observable, `states` would already have been broken in Stage 0. |
| 6 | Diagnostic `testConnectLogin` shares the connector → its DISCONNECTED events now also publish classification/state | Low | Pre-existing diagnostic-isolation concern (flagged since the auth review); Stage 1 makes its disconnects *visible* but does not worsen pairing safety. Stage 2 scope. |
| 7 | Cross-thread merge ordering if SDK emits error/state concurrently | Low | `Disconnected` is self-contained; correctness doesn't depend on pairing order. |

**Unverified (explicitly):** real-device timing of the §9.1 race window;
whether `getDisconnectedReason()` can ever return a value for a
*non*-DISCONNECTED-triggered read (impossible in this design — it's only
called inside the DISCONNECTED branch).

---

## 10. Final recommendation

**Stage 1 can be closed.** The implementation faithfully realizes the
approved final design; all load-bearing ordering and classification
guarantees are enforced by construction (fused RxJava map, single ordered
stream, synchronous ordered writes, stream-order clearing). The residual
items are fail-safe, low-severity, and appropriately deferred to Stage 2
(diagnostic isolation, UI consumption of `errorEvents`, mutex serialization).

Suggested (non-blocking) follow-ups for Stage 2 planning:
- Consume `errorEvents`/`lastDisconnectReason` in UI for recovery-required
  states after auth rejection.
- Diagnostic session isolation (pre-existing concern, now slightly more
  visible).
- Investigate the 4 `P6ConnectorTest` failures separately — they are
  unrelated to Stage 1 but represent real native-protocol test debt.
