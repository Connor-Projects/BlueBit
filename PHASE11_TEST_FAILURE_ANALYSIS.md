# BlueBit Phase 11 — P6ConnectorTest Failure Analysis

**Date:** 2026-12-21  
**Scope:** Read-only investigation of the four failures from `./gradlew.bat :app:desktopTest --console=plain`. No test or production files were modified.

## 1. Summary of Reported Run

Command run from `BlueBitApp`:

```text
./gradlew.bat :app:desktopTest --console=plain
```

Current result (and repeated targeted runs): **BUILD FAILED — 303 tests completed, 4 failed**. The four failures are all in `bluebit.fitcloud.native.P6ConnectorTest` (11 tests in that class; 7 pass).

XML evidence: `BlueBitApp/app/build/test-results/desktopTest/TEST-bluebit.fitcloud.native.P6ConnectorTest.xml` (tests="11" failures="4" errors="0").

| Test method (line reported by Gradle) | Failing assertion / exception (XML) | Exact message |
|---|---|---|
| `sequence ids start at one per session and reset on disconnect()` (`P6ConnectorTest.kt:275` test method) | `AssertionFailedError` at `P6ConnectorTest.kt:280` | `expected: <2> but was: <1>` |
| `nacks retransmit with the same sn until an accepted ack arrives()` (`P6ConnectorTest.kt:243` test method) | `AssertionFailedError` at `P6ConnectorTest.kt:268` (`assertNull(failure)`) | `expected: <null> but was: <bluebit.fitcloud.native.P6ProtocolException: SN 2 failed after 3 attempts (ack wait timed out for SN 2 (attempt 3))>` |
| `send without device ack retries three attempts with the same sn and fails()` (`P6ConnectorTest.kt:219` test method) | `AssertionFailedError` at `P6ConnectorTest.kt:234` | `expected: <true> but was: <false>` (asserting error message contains `"SN 3 failed after 3 attempts"`; actual exception is for SN 2) |
| `encrypted inbound frames mirror the flag into outgoing sends()` (`P6ConnectorTest.kt:348` test method) | `P6ProtocolException` thrown from `P6Connector.sendPayload` (`P6Connector.kt:255`) | `SN 2 failed after 3 attempts (ack wait timed out for SN 2 (attempt 3))` |

> Note: Gradle's console line numbers refer to the `@Test` method declaration lines (`219`, `243`, `275`, `348`); XML stack traces give the assertion source lines `234`, `268`, `280`, and the `sendPayload` throw at `P6Connector.kt:255`.

## 2. Determinism

- Full-suite run and two separate targeted runs (`--tests "bluebit.fitcloud.native.P6ConnectorTest"`) produced identical results: 11 tests completed, same 4 failed, same assertion lines/messages.
- Tests use `kotlinx.coroutines.test.runTest` with virtual time and a deterministic `FakeBleConnection` (`BlueBitApp/app/src/desktopTest/kotlin/bluebit/bluetooth/FakeBleConnection.kt`); no wall-clock sleeps or randomness affect the failing assertions. Failures are deterministic.

## 3. Root Cause

### 3.1 Current connector contract: submit-first authentication claims one TX sequence ID

`P6Connector.kt:75-81` documents the hardware-verified submit-first auth flow; `authenticate()` (`P6Connector.kt:348-377`) sends **only** `P6AuthPackets.submit(...)` (`355-356`), then waits for the device result push (`360-364`). It does **not** send an auth probe.

`P6SessionState.claimTxSequenceId()` increments `nextTxSequenceId` starting at 1 (`P6SessionState.kt:17-18,48-49`). The single auth submit claims SN 1, leaving `nextTxSequenceId == 2`. The device result ACK written by `handleInbound()`/`writeAck()` (`P6Connector.kt:296-345`) does **not** claim an outgoing TX sequence ID. Therefore the first `sendPacket` after login gets **SN 2**, not SN 3.

`P6SessionState.onAck()` accepts only an ACK whose `sequenceId == pendingAckSequenceId` (`P6SessionState.kt:79-86`); ACKs for a different SN (e.g., SN 3 while SN 2 is pending) are ignored, so `sendPayload` retries three times with SN 2 and times out (`P6Connector.kt:226-258`).

### 3.2 Test expectations still assume probe + submit (two claimed IDs before next send)

`P6ConnectorTest.kt:92-106` correctly describes `completeLogin` as submit (SN 1) → device ack → result(ok) push. The test `login submit is sent first...` (`109-130`) expects two writes (submit + ACK of device result) and passes. But the four failing tests retain old probe+submit assumptions:

- **Lines 219-240:** expects next send to use **SN 3** (`expected` fixture at `225-227` has SN bytes `00 03`; assertion at `234` requires `"SN 3 failed after 3 attempts"`; retransmit count at `236-239` matches SN 3 fixture). Actual next send uses SN 2; line 234 fails with `false`. (The SN-3 retransmit count assertion at 236-239 would also be wrong after the message check is fixed.)
- **Lines 243-272:** test sends packet, then injects NAK/ACK for **SN 3** (`260,262,264`) and expects success, SN 3, and three SN-3 writes (`269-270`), plus `nextTxSequenceId - 1 == 3` (`271`, comment still says probe + submit + send). Actual pending send is SN 2; injected SN-3 ACKs/NAKs are ignored; `sendPayload` times out; `assertNull(failure)` at line 268 fails with `SN 2 failed after 3 attempts`.
- **Lines 275-288:** after login expects `nextTxSequenceId - 1 == 2` (`280`, comment `// probe + submit only`). Actual value is 1 (one auth submit claimed); `expected <2> but was <1>` at line 280.
- **Lines 348-394:** after login sends a packet expecting SN 3 (`362-372` comment and `assertEquals(3, sentSn)`), injects `acknowledge(3)` at `369`, and verifies encryption of the last written frame. Actual send gets SN 2; `acknowledge(3)` does not match pending SN 2; `sendPayload` throws at `P6Connector.kt:255` (`SN 2 failed after 3 attempts`), failing the test before its assertions.

### 3.3 Documentation inconsistency in the connector

`P6Connector.kt:65-67` class KDoc still says `auth probe + submit -> collect config pushes`, which conflicts with `:75-81` and `authenticate()` (`348-377`) submit-first behavior. This stale comment matches the stale probe+submit assumptions in the four tests and is likely the source of the mismatch. No behavior change is made here; owner should align the comment and test fixtures.

## 4. Pre-Phase-9 History and Relation to Phase 9/Native Stack

- **Git history available in workspace:** `P6Connector.kt` and `P6ConnectorTest.kt` were introduced in commit `23b47d049` (`2026-11-09 18:24:34 +0000`, "Add FitCloud connector seam, native P6 stack, diagnostics and research reports"). `git diff 23b47d049..HEAD -- P6Connector.kt P6ConnectorTest.kt` is empty; no later tracked commit modifies either file.
- **Phase 9:** Phase 9 deliverables in this workspace are untracked documentation files (`PHASE9_IMPLEMENTATION_REPORT.md`, `PHASE9_TEST_REPORT.md`); no tracked production source was changed by Phase 9. The current `BootstrapDiagnostics.kt:109-116` contains no `coap_code`/`payload_size`/`classifyCoapCode` additions, so no Phase 9 source edits exist in this tree. The P6 connector/test files are untouched by Phase 9; the failures are therefore unrelated to Phase 9 changes and predate Phase 9 work in this workspace (they are present in the committed P6 connector/test pair).
- **Historical report:** `research/p6/TEST_RESULTS.md` records a `2026-11-04` run with `186 tests, 0 failed` and describes an older probe-first login flow ("login flow writes probe then result ack then submit"; 3 writes). That date precedes commit `23b47d049` (2026-11-09) and the current 303-test tree. It is historical documentation, not current verification and not evidence that these four current assertions passed. Current P6ConnectorTest is consistent with submit-first, not the old probe-first sequence described in that historical report.
- **Relationship to native stack:** none. These tests run pure Kotlin P6 protocol/connector logic against `FakeBleConnection`; they do not instantiate `Bridge`, `Stack`, `CoapEndpoint`, `libxp.so`, JNI, Android Bluetooth, or any native CoAP code. They are unrelated connector/test-fixture failures, not native-stack failures.

## 5. Whether Production Changes Are Needed

- **For these four test failures: no production code change is justified from the investigation.** The current connector behavior is internally consistent with its documented submit-first contract and hardware-capture notes (`P6Connector.kt:75-81,348-377`); the failing assertions are stale test expectations/fixtures assuming an old probe+submit sequence.
- **Do not modify tests merely to make them pass** in Phase 11 (per restriction). Recommended follow-up owner action (separate from this research phase): update the stale test fixtures/assertions to the submit-first contract (one claimed TX ID after login → next send SN 2; ACK SN 2; `nextTxSequenceId - 1 == 1` after login; remove stale probe+submit comments) or, if the intended contract is actually probe+submit, first produce physical-device evidence and fix the connector rather than weakening tests. No test edits were made in Phase 11.
- **Documentation debt:** reconcile `P6Connector.kt:66-67` KDoc with submit-first behavior.

## 6. Current Test Status Summary

| Suite / class | Current result |
|---|---|
| Full desktop test run | 303 tests completed, 4 failed (all `P6ConnectorTest`) |
| `P6ConnectorTest` | 11 tests, 4 failed, 7 passed |
| Related CoAP/session suites | `Inspire3GoldenGateSessionHostTest` 12/12 pass; `Inspire3CoapSessionTest` 19/19 pass; `Inspire3DtlsHandshakeTest` 4/4 pass; `Inspire3GattlinkTxPipelineTest` 4/4 pass; `CoapRequestLifecycleTest` 6/6 pass; `CoapResponseClassificationTest` 8/8 pass; `CoapObservationStoreTest` 4/4 pass; `CoapReadOnlyProbeTest` 15/15 pass |
| Historical `research/p6/TEST_RESULTS.md` | 186 tests, 0 failed, dated 2026-11-04 — historical, not current, and describes probe-first login inconsistent with current submit-first connector |
