# BlueBit — Stage 1 Concurrency Review (Read-Only)

Resolves three issues in `BLUEBIT_STAGE_1_ERROR_PROPAGATION_SPEC.md`.
No source modified. Bytecode refs: `internal.a$h$a.a(Throwable)` in
`wearkit-base` (`/tmp/base_retry.txt`), `internal.e` in `sdk-fitcloud`.

---

## Issue 1 — Synchronous disconnect-reason capture

### Problem confirmed

The proposed adapter sampled the reason inside `.map{}` **after**
`asFlow()`. `kotlinx-coroutines-rx3:1.8.1` `Observable.asFlow()` is a
channelFlow-style builder (`RxConvertKt$asFlow$1` +
`$asFlow$1$observer$1`): upstream `onNext` is enqueued into a buffered
channel and the downstream operators run later on the collector's context.

Consequences (CONFIRMED by library internals + reasoning):

- The `volatile DisconnectedCause y` write happens-before the SDK's
  `Subject.onNext`, but **nothing guarantees the downstream `map` reads `y`
  before another SDK write**. A buffered/lazy collector widens the window:
  any subsequent connection cycle that writes `y` (next abort, next
  `disconnect()`, next `connect()` init) can overwrite it first.
- Write-before-emit protects the *emission instant*, not *delivery time*.
  The spec's assumption was therefore **not safe as written**.

### Correct approach — capture at the Rx boundary, before `asFlow()`

RxJava operators execute **synchronously inside `onNext` on the emitter
thread**. Mapping to the final event *before* `asFlow()` captures the
reason at the SDK emission boundary with zero buffering in between:

```kotlin
// SdkFitCloudConnector — recommended
private val disconnectEvents: Flow<FitCloudDisconnect> =
    sdkConnector.observerConnectorState()
        .filter { it == ConnectorState.DISCONNECTED }   // RxJava filter: sync
        .map {                                              // RxJava map: sync, emitter thread
            FitCloudDisconnect(
                reason = sdkConnector.disconnectedReason.toFitCloudReason(),
            )
        }
        .asFlow()                                           // transports finished events only
```

- `filter`/`map` here are **RxJava** operators (not kotlinx Flow) — they
  run inside `Observer.onNext`, i.e. while the SDK is still inside its
  `Subject.onNext` call, immediately after `y` was written. The sampled
  reason is frozen into an immutable `FitCloudDisconnect` before any
  coroutine scheduling occurs.
- No SDK modification needed; no slot/AtomicReference; no reorder hazard
  (each event carries its own captured reason — a later emission cannot
  retroactively change an already-built event).
- Same pattern applies to `errors`: map `ConnectorError` →
  `FitCloudConnectorError` in RxJava space before `asFlow()` for
  consistency (its fields are already snapshots, so strictly optional).

**Residual risk (INFERRED, minimal):** a *concurrent* SDK write to `y`
from another thread during the same onNext window. The SDK's connect
chain is serialized internally; BlueBit will serialize connect calls
(Stage 2 mutex). Acceptable.

---

## Issue 2 — ConnectorError emission: CORRECTION to prior spec

### Re-verified control flow — `a$h$a.a(Throwable)` (`base_retry.txt`)

```
:44-55   isAdapterEnabled() → ifeq 83            // BT off → retryContinue=false
:58-62   throwable instanceof InterruptedConnectionException → ifne 83
:65-72   AutoReconnectMode.canRetryContinue() → ifeq 83
:78-84   istore_3 = retryContinue (1 only if adapter on AND not Interrupted AND mode allows)
:85-118  synchronized(connector): verify connection id A matches
:152-172  u.onNext(new ConnectorError(throwable, ++retryNumber, retryContinue, bleScanException))
:175     ifeq 295                                 // retryContinue==false → ABORT
:178-291 retry path: PRE_CONNECTING + timer backoff
:295-349 abort path: y = a(throwable); a(DISCONNECTED); Observable.error
```

### Conclusions — corrected

| Question | Answer |
|---|---|
| Does `InterruptedConnectionException` reach `u.onNext()`? | **YES — CONFIRMED.** The emit at `:152–172` is unconditional once inside the id-matched synchronized block; `InterruptedConnectionException` only forces `retryContinue=false` (`:62 ifne 83`), it does not skip emission. |
| Are `retryContinue=false` events emitted? | **YES — CONFIRMED.** `FcAuthException` produces `ConnectorError(throwable=FcAuthException, retryNumber=n, retryContinue=false, bleScanException=lastScanEx)` on `observerConnectorError()`, immediately followed by `DISCONNECTED`. |
| Does `FcAuthException` reach `observerConnectorError()`? | **YES — CONFIRMED.** `getThrowable()` returns the `FcAuthException` instance itself. |
| Are auth failures represented *exclusively* by DISCONNECTED reasons? | **NO — corrected.** They appear on **both** channels: a terminal `ConnectorError(retryContinue=false)` AND `DisconnectedReason.AUTH_LOGIN_FAILED`/`AUTH_BIND_FAILED`. |

### Impact on the Stage 1 spec

- §2.2/§4 claims "auth failures bypass `observerConnectorError()`" were
  **wrong** — same class of error as the earlier AUTO/LOGIN inversion.
  Corrected here.
- Design impact: **minor simplification.** The `errors` flow WILL carry
  auth failures (as `retryContinue=false`); the `disconnects` flow remains
  the authoritative classifier (reason enum). Provider should treat
  `retryContinue=false` `ConnectorError`s as terminal warnings and rely on
  `disconnects` for the definitive reason — they are consistent by
  construction (same throwable, same abort).
- `FitCloudConnectorError` should therefore carry `retryContinue` (already
  in the proposed data class — good) so consumers can distinguish
  "will retry" from "terminal" without waiting for DISCONNECTED.
- `retryNumber` increments even for the terminal auth failure
  (`getAndIncrement` at `:114–121` precedes the emit) — cosmetic.

---

## Issue 3 — Coordinator retry race and stale errors

### The race, precisely

Today (and in the Stage-1 spec as written):

```
provider scope (Dispatchers.Default):
  collector A: states → _connectionState = Disconnected
  collector B: disconnects → classify → errorEvents.tryEmit(AuthRejected)
coordinator scope:
  collector C: connectionState → sees Disconnected → onUnexpectedDisconnect → retryLoop
```

Collectors A/B/C run on different dispatchers with **no ordering
guarantee**: C can observe `Disconnected` and launch `retryLoop` before B
has classified the reason → pointless LOGIN retry (safe but wasteful) or,
worse, an *old* `AuthRejected` in a replayed/buffered `errorEvents` could
suppress retries for a *newer* attempt.

### Options compared

| Option | Ordering | Stale protection | Complexity |
|---|---|---|---|
| **A. StateFlow-backed latest classification** (`provider.lastDisconnect: StateFlow<FitCloudDisconnect?>`) | Weak — still two collectors; C may read before B writes | Needs explicit clearing on CONNECTED/connect | Low |
| **B. Connection-attempt IDs** | Requires SDK-side correlation that doesn't exist; provider can stamp locally but events still cross flows | Strong if fully plumbed | High |
| **C. Single ordered connector event stream** | **Strong** — one collector produces state+classification atomically | Natural — events consumed in SDK order | Medium |

### Recommended: Option C — one ordered `events` flow end-to-end

**Adapter** (`SdkFitCloudConnector`): merge the three SDK observables into
one ordered stream *in RxJava space* (preserves arrival order; RxJava
`Observable.merge` interleaves by emission time):

```kotlin
enum/class FitCloudConnectorEvent {
    data class StateChanged(val state: FitCloudConnectorState)
    data class ErrorOccurred(val error: FitCloudConnectorError)
    data class Disconnected(val reason: FitCloudDisconnectReason)  // reason captured at boundary per Issue 1
}

val events: Flow<FitCloudConnectorEvent> =
    Observable.merge(
        sdkConnector.observerConnectorState()
            .map { FitCloudConnectorEvent.StateChanged(it.toFitCloud()) },
        sdkConnector.observerConnectorError()
            .map { FitCloudConnectorEvent.ErrorOccurred(it.toFitCloud()) },
        sdkConnector.observerConnectorState()          // second subscription for boundary capture
            .filter { it == ConnectorState.DISCONNECTED }
            .map { FitCloudConnectorEvent.Disconnected(reason = sdkConnector.disconnectedReason…) },
    ).asFlow()
```

(RxJava `merge` of the two state subscriptions is fine — `Subject`
multicasts; alternatively `publish`/`replay` shares one subscription —
implementation detail.)

**Provider**: replace the `states` collector with ONE `events` collector:

```kotlin
connector.events
    .onEach { event -> when (event) {
        is StateChanged -> {
            if (event.state == DISCONNECTED) lastDisconnectReason = … // from preceding Disconnected event? NO —
            _connectionState.value = map(event.state)
        }
        is ErrorOccurred -> _errors.tryEmit(Retrying(...))
        is Disconnected -> { _lastReason.value = event.reason; _errors.tryEmit(classify(event.reason)) }
    }}
    .launchIn(scope)
```

Ordering subtlety: `StateChanged(DISCONNECTED)` and `Disconnected(reason)`
are two events in the same ordered stream — the reason event is emitted by
the *second* subscription whose `map` ran at the same SDK onNext instant.
Both arrive adjacently; the provider's single collector processes them
sequentially, so `lastDisconnectReason` is set in the same collector pass —
**guaranteed before** `_connectionState` reflects a *subsequent* state, and
for the coordinator the classification is already in `lastDisconnectReason`
StateFlow when/after `Disconnected` is visible.

To make it airtight, the provider can emit the classification **with** the
state transition: keep `lastDisconnectReason: StateFlow<FitCloudDisconnectReason?>`
updated in the same collector, cleared on `CONNECTED` and on each
`connect()`/`reconnect()` call (new attempt). Coordinator, on unexpected
`Disconnected`, reads `provider.lastDisconnectReason.value`:

- `AUTH_*`/`BT_DISABLED` → suppress retryLoop (terminal/environmental)
- `null`/transport → existing bounded retryLoop (LOGIN-only, unchanged)

Stale-event safety: events are push-once in SDK order; an old
`Disconnected(AUTH_LOGIN_FAILED)` cannot be delivered after a new
`connect()` because the SDK Subject already emitted it earlier in the
stream — the collector processes stream order, and `lastDisconnectReason`
is cleared at connect time *before* any new events arrive.

### Why not A or B

- **A alone** still leaves collector-ordering races (B may lag C).
- **B** requires correlating SDK-internal attempts; the SDK exposes no
  attempt id — a local epoch counter approximates it but adds plumbing for
  no gain over C.
- **C** is the smallest design that makes classification and state
  transition atomic by construction.

### Compatibility

- LOGIN-only reconnect: untouched.
- No AUTO, no BIND fallback introduced anywhere.
- `errors`/`disconnects`/`states` can remain as convenience views
  (`events.filterIsInstance`) for Stage-1 compatibility, or be replaced —
  implementation choice; recommend keeping `states` (existing consumers)
  and adding `events` as the primary stream.

---

## Verdict

**Stage 1 spec requires revision before implementation — verdict: PASS WITH
REQUIRED CHANGES.**

Required changes to `BLUEBIT_STAGE_1_ERROR_PROPAGATION_SPEC.md`:

1. §6 adapter: move reason sampling into **RxJava `map`/`filter` before
   `asFlow()`** (Issue 1).
2. §2.2/§4/§7: correct the claim that auth failures bypass
   `observerConnectorError()` — they emit `ConnectorError(retryContinue=false)`
   carrying the `FcAuthException` (Issue 2).
3. §10/§11: adopt the **single ordered `events` stream** +
   `lastDisconnectReason` StateFlow for coordinator gating (Issue 3).

Unresolved risks: concurrent `y` overwrite window (INFERRED minimal),
`retryNumber` reset semantics (cosmetic), Subject `onError` theoretical.
