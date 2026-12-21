# BlueBit — Stage 0 Read-Only Review: RxJava → Flow Migration

Scope: `AndroidFitCloudProvider` connector-state observation only. No files
modified. Compared pre-Stage-0 (`HEAD~1`) vs current (`HEAD`).

## Files/lines inspected

- Old: `git show HEAD~1:BlueBitApp/app/src/androidMain/kotlin/bluebit/fitcloud/AndroidFitCloudProvider.kt` lines 40–66 — `CompositeDisposable` + `connector.observerConnectorState().subscribe { … }` (single-argument `subscribe(Consumer)`).
- New: `AndroidFitCloudProvider.kt:46` (`scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)`), `:58–69` (`connector.states.onEach{}.launchIn(scope)`), `:333` (`scope.cancel()` in `dispose()`).
- Adapter: `SdkFitCloudConnector.kt:24–28` — `states = sdkConnector.observerConnectorState().asFlow().map { … }` (`kotlinx.coroutines.rx3.asFlow`, coroutines-rx3 1.8.1).
- Library internals verified in `kotlinx-coroutines-rx3-1.8.1.jar`: `RxConvertKt$asFlow$1` (channelFlow builder) + `RxConvertKt$asFlow$1$observer$1` (holds `AtomicReference<Disposable>`) + `RxAwaitKt.disposeOnCancellation`.

## Old Rx behaviour — CONFIRMED

```kotlin
disposables.add(
    connector.observerConnectorState().subscribe { fcState ->   // subscribe(Consumer) = onNext only
        …map to ConnectionState…
    }
)
```

- **onNext:** yes — mapping + `_connectionState.value` write.
- **onError:** **none supplied.** Errors went to `RxJavaPlugins.onError` → the global handler installed in `FitCloudSdkInit.kt` (`throw RuntimeException(throwable)` for non-ignored throwables) → likely crash on the emitting thread.
- **onComplete:** none (SDK `ConnectorState` Subject never completes in practice).
- **Lifecycle:** single `CompositeDisposable`; `dispose()` → `disposables.dispose()` unsubscribed the Rx chain.

## New Flow behaviour — CONFIRMED

- `observerConnectorState()` (RxJava `Observable<ConnectorState>` over a
  `Subject`) → `.asFlow()` → `.map { toFitCloudConnectorState() }` →
  provider `.onEach { map + write }.launchIn(scope)`.
- **Cancellation/disposal:** `asFlow()` registers
  `disposeOnCancellation` — cancelling the collecting coroutine disposes the
  upstream Rx `Disposable`. `dispose()` → `scope.cancel()` → collector
  cancelled → Rx subscription disposed. **Equivalent to old
  `disposables.dispose()`.** CONFIRMED via bytecode.
- **Error propagation:** upstream `onError` resumes the channel with the
  throwable → the `launchIn` child coroutine fails with that exception →
  handled by `CoroutineExceptionHandler` (default: uncaught → crash on
  Android, same severity class as the old RxJavaPlugins path). The
  `SupervisorJob` keeps `scope` alive but **this collector is not restarted** —
  `_connectionState` freezes at its last value. CONFIRMED (no retry/restart
  operator anywhere in the chain).
- **Exceptions inside `onEach`:** propagate to the same child-coroutine
  failure path — collector dies, state freezes, scope survives. Old code:
  a throw inside the Rx `Consumer` was caught by RxJava and routed to
  `onError`/plugin handler — also fatal to the subscription. Equivalent.

## Old vs new comparison

| Aspect | Old (RxJava) | New (Flow) | Verdict |
|---|---|---|---|
| onNext mapping | identical | identical | same |
| onError handler | none → RxJavaPlugins (throws) | none → coroutine CEH (throws) | same severity, different channel |
| onComplete | n/a | n/a | same |
| Dispose on `dispose()` | `CompositeDisposable.dispose()` | `scope.cancel()` → upstream Disposable disposed | equivalent |
| Collector restart after failure | none | none | same |
| Emission thread | SDK emitter thread | `Dispatchers.Default` collector | benign — writes a `MutableStateFlow` only |
| Backpressure | Subject (unbounded, drops per Rx contract) | `asFlow` channel (default buffer) | equivalent for a state Subject |
| `else` branch | `else -> Disconnected` for unknown enum | enum exhaustive (5 values) | same coverage |

## Regressions found

**None that change behaviour in practice.** The only theoretical deltas:

1. Error channel moved from `RxJavaPlugins` handler to coroutine exception
   handling — both end in an uncaught exception; neither restarts the
   collector. If the SDK `Subject` ever errors, `_connectionState` freezes
   identically in both versions.
2. `pairedDeviceEvents` was already a cold `Flow` collected by the
   coordinator's own scope — unaffected by the provider-scope change.

## Verdict

**PASS WITH MINOR FOLLOW-UP.**

Stage 0 is approved: state mapping, lifecycle, cancellation, and practical
error behaviour are preserved. Optional follow-up (proposal only, not
implemented): if desired, add explicit error handling around
`connector.states` (e.g. `.catch { … }` + supervised restart, or surface
upstream errors into `errorEvents` per the patch spec) — this would actually
*improve* on both old and new behaviour, which share the same
freeze-on-error weakness.
