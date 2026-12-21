# Fitbit Inspire 3 — Official App vs BlueBit Architecture Audit

**Date:** 2026-11-10
**Method:** Read-only source audit of `G:\Dev\BlueBit\BlueBitApp` against a live logcat capture of the official Fitbit app (`com.fitbit.FitbitMobile` 5.12.1) pairing an Inspire 3 (`D8:9E:C1:BA:3D:E4`) on the Android emulator via the Bumble BLE bridge.
**Scope:** No source was modified. This report distinguishes *verified implementation*, *partial implementation*, *missing functionality*, and *assumptions*.

---

## 1. Official Fitbit pairing trace (reference)

Captured from `logcat` (app pid 4372) on 2026-11-10:

| Time | Event |
|---|---|
| 16:05:15.989 | LE scan start |
| 16:05:15.995 | `BluetoothGattServer.registerCallback()` UUID=`ebc14dca-1453-4821-9ecc-c165778a42e5`, serverIf=6 |
| 16:05:16.033 | Server `addService`: `16bcfd00-253f-c348-e831-0db3e334d580` |
| 16:05:16.047 | Server `addService`: `abbafc00-e56a-484c-b832-8b17cf6cbfe8` (= ABBAFC00, Link Configuration) |
| 16:05:16.154 | `BluetoothGatt.connect()` → Inspire 3, `auto:false`, clientIf=7 |
| 16:05:16.483 | **Both** server-side and client-side `connected=true` for the same peer |
| 16:05:18.474 | `configureMTU mtu:185` → `onConfigureMTU mtu=247` |
| 16:05:18.505 | Enable notify `00002a05` (Service Changed) |
| 16:05:18.778 | Enable notify `abbaff02-e56a-484c-b832-8b17cf6cbfe8` (Gattlink TX, device-side) |
| 16:05:19+ | GoldenGate `gg.xp.gattlink` traffic — PSN sequence/ack reliability layer active |
| 16:06:17.090 | `createBond()` — ~61 s after session start, *after* GATT session established |
| 16:06:20–23 | Pairing dialog → `BOND_BONDING → BOND_BONDED` |

**Architecture:** dual-role BLE. The phone is simultaneously a GATT **client** (connects to the tracker) and a GATT **server** (hosts services the tracker connects to). Bonding is deliberately deferred until the GoldenGate session is running.

---

## 2. BlueBit implementation inventory

### Production pairing path (what actually runs on Connect)

- `app/src/commonMain/kotlin/bluebit/fitbit/FitbitProvider.kt:82-109` — `connect()` routes Inspire 3 devices (`name contains "Inspire 3"`, line 76-77) to `inspire3PairingHandler`; all other Fitbit devices use the generic `BleConnection` path.
- `app/src/androidMain/kotlin/bluebit/fitbit/Inspire3PairingHandler.kt` — the entire production pairing sequence, ~569 lines, single `BluetoothGattCallback`, **client role only**.
- `app/src/androidMain/kotlin/bluebit/MainActivity.kt:378-389, 931-951` — wiring: `inspire3PairingHandler` lambda and `pairWithInspire3()` diagnostic entry point.

### GoldenGate / Gattlink native stack (diagnostics only)

- `app/src/androidMain/kotlin/com/fitbit/goldengate/bindings/GoldenGate.kt` — JNI wrapper, loads `libxp.so`, `initModulesJNI`, RunLoop.
- `app/src/androidMain/kotlin/com/fitbit/goldengate/bindings/Bridge.kt` — TX/RX bridge between native stack and BLE bytes.
- `app/src/androidMain/kotlin/com/fitbit/goldengate/bindings/stack/Stack.kt` — native stack lifecycle; `updateMtu(mtu-3)` (line 93-98).
- `app/src/androidMain/kotlin/com/fitbit/goldengate/bindings/stack/GattlinkStackConfig.kt` — descriptor `"G"`.
- `app/src/androidMain/kotlin/com/fitbit/goldengate/bindings/stack/DtlsSocketNetifGattlinkStackConfig.kt` — descriptor `"DSNG"` (DTLS+Socket+Netif+Gattlink — matches Fitbit's tracker config).
- `app/src/androidMain/jniLibs/arm64-v8a/libxp.so` — **arm64-only** native library (426 KB).
- Diagnostics that exercise it: `FitbitGoldenGateDiagnostic.kt` (1328 lines), `FitbitGattlinkDiagnostic.kt`, `GattlinkStartupDiagnostic.kt`, `CoapReadOnlyProbe.kt`, `DtlsBootstrapProbe.kt`, `GattlinkTxSerializer.kt` (commonMain, TX write serializer).

### Other relevant files

- `app/src/commonMain/kotlin/bluebit/fitbit/FitbitGattUuids.kt` — UUID constants.
- `app/src/commonMain/kotlin/bluebit/fitbit/transport/FitbitGattlinkConnector.kt` — link-up: subscribe to ABBAFC01/02/03 notifications.
- `app/src/commonMain/kotlin/bluebit/fitbit/transport/FitbitGattlinkTransport.kt` — write/incoming-frames interface.
- `app/src/commonMain/kotlin/bluebit/fitbit/FitbitPairingApi.kt` — mock-server pairing-API experiment client (not BLE).
- `app/src/androidMain/kotlin/bluebit/bluetooth/android/DirectBondExperiment.kt` — `createBond()` experiment.
- `app/src/androidMain/kotlin/bluebit/MainActivity.kt:840-899` — "BONDING EXPERIMENT" diagnostic (calls `createBond()` then GATT discovery).

---

## 3. Feature comparison

| Feature | Official Fitbit | BlueBit | Status |
|---|---|---|---|
| LE scan | ✅ | ✅ `AndroidBleScanner`, Fitbit UUID filters (`FitbitProvider.kt:51-71`) | **Match** |
| GATT client | ✅ connect to tracker | ✅ `connectGatt(TRANSPORT_LE)` (`Inspire3PairingHandler.kt:364-369`) | **Match** |
| GATT server | ✅ `openGattServer` + callback UUID `ebc14dca-…` | ❌ No `BluetoothGattServer`/`openGattServer` anywhere in `app/src` (verified by grep) | **Missing** |
| Local services on phone | ✅ `16bcfd00-…` and `abbafc00-…` (ABBAFC00) added to server | ❌ None — ABBAFC00 exists only as a *device-side* UUID constant (`FitbitGattUuids.kt:20`) | **Missing** |
| Dual-role operation | ✅ client+server links to same peer, independent `serverIf=6`/`clientIf=7` | ❌ Single `BluetoothGatt` client only | **Missing** |
| Independent connection-state tracking | ✅ separate `BluetoothGatt` (client) and `BluetoothGattServer` (server) callbacks | ⚠️ One `BluetoothGatt` + callback; no server-side state at all | **Partial** |
| Disconnect handling (either side) | ✅ server `onServerConnectionState` + client `onConnectionStateChange` | ⚠️ client disconnect handled (`Inspire3PairingHandler.kt:146-165`); server side N/A | **Partial** |
| Service discovery | ✅ `discoverServices()` after connect | ✅ `onServicesDiscovered` → finds `AC2F0045` cache service (`Inspire3PairingHandler.kt:168-206`) | **Match (different purpose)** |
| MTU negotiation | ✅ requests 185, negotiates **247** | ❌ Production handler never calls `requestMtu` → stays at Android default **23**. Diagnostic requests 185 (`FitbitGoldenGateDiagnostic.kt:215-216`) | **Missing in production** |
| Notifications — Service Changed (2A05) | ✅ enabled | ❌ Not enabled in production path | **Missing** |
| Notifications — Gattlink TX (ABBAFF02) | ✅ enabled | ✅ `enableGattlinkNotifications` + CCC `0x0100` (`Inspire3PairingHandler.kt:481-511`) | **Match** |
| Notifications — Link Config (ABBAFC01/02/03) | ✅ hosted on phone server | ⚠️ `FitbitGattlinkConnector.runLinkUp` subscribes to them as *client* notifications (`FitbitGattlinkConnector.kt:19-33`) — opposite direction | **Different semantics — see §4** |
| GoldenGate protocol | ✅ `gg.xp.gattlink` + DTLS (`"DSNG"` stack) | ⚠️ Native `libxp.so` + full JNI bindings exist, but **only reachable from developer diagnostics**, not production connect | **Partial (diagnostic-only)** |
| PSN sequence/ack reliability | ✅ inside native GG (`GG_GattlinkProtocol_HandleDataPacket`) | ⚠in same native lib when stack runs; Kotlin side only has `GattlinkTxSerializer` write ordering, no PSN logic | **Partial (native, diagnostic-only)** |
| GATTlink framing | ✅ native-generated init frames | ⚠️ Hand-rolled minimal frames: RESET_REQUEST `0x80` / RESET_COMPLETE `0x81 00 00 08 08` (`Inspire3PairingHandler.kt:56-65`) — documented as *not* the real init sequence (`FitbitGattlinkDiagnostic.kt:24-27`) | **Partial** |
| Cache-validation pairing step | (not visible as separate step — GG handles auth) | ✅ Read `AC2F0145` → parse 16-byte UUID → write `0x00` (`Inspire3PairingHandler.kt:208-241, 454-478`) | **BlueBit-specific** |
| Android bonding timing | ✅ `createBond()` ~61 s into session, after GG linkup, user-confirmed dialog | ❌ Production path never calls `createBond()`; bonding only in diagnostics (`MainActivity.kt:866`, `DirectBondExperiment.kt:88`) and GG diagnostic deliberately *skips* it (`FitbitGoldenGateDiagnostic.kt:197-206`) | **Missing in production** |
| Delayed bonding reproduced | n/a | ❌ No production bonding at all | **Missing** |
| Server→device characteristic I/O | ✅ phone server receives writes/reads from tracker | ❌ No server → cannot service device-initiated GATT operations | **Missing** |

---

## 4. Critical semantic finding — ABBAFC00 direction is inverted

BlueBit's `FitbitGattUuids.kt:19-26` treats `ABBAFC00` ("Link Configuration Service") and its characteristics `ABBAFC01/02/03` as **device-side** services the phone subscribes to (`FitbitGattlinkConnector.kt:19-33`).

The official trace shows the phone **hosts** `abbafc00-e56a-484c-b832-8b17cf6cbfe8` on its own GATT **server** — i.e., in the official architecture these characteristics are written/read *by the tracker against the phone*, not notified *by the tracker to the phone*. Same UUID family, opposite role. BlueBit's client-side subscription to them is therefore likely meaningless or non-functional against a real tracker (no such characteristics exist device-side under that service in the observed trace — the device-side service used was `ABBAFF00`).

Similarly `16bcfd00-253f-c348-e831-0db3e334d580` appears **nowhere** in BlueBit's UUID constants — its role is unknown (possibly a Fitbit-specific service or the Service Changed surrogate), so its semantics cannot be confirmed from this trace alone.

---

## 5. What BlueBit's production path actually does (verified)

`Inspire3PairingHandler.pairDevice()` (`Inspire3PairingHandler.kt:101-452`):

1. `connectGatt(TRANSPORT_LE)` — no `requestMtu` → MTU stays 23
2. `discoverServices()` → locate `AC2F0045-…` cache service + `AC2F0145` ephemeral-pointer characteristic
3. Read `AC2F0145` → 16-byte big-endian UUID
4. Write `0x00` (WRITE_NO_RESPONSE) to the parsed ephemeral characteristic
5. Enable notifications on device-side `ABBAFF02` (Gattlink TX) + CCC `0x0100`
6. Wait for device→phone `0x80` RESET_REQUEST on `ABBAFF02`, reply `0x81 00 00 08 08` RESET_COMPLETE on `ABBAFF01`
7. Leave connection open; dump frames to `filesDir/gattlink_dump_*.txt`

This is a **cache-validation + transport-reset handshake only**. It performs no authentication, no key exchange, no DTLS, no CoAP, no PSN session — it cannot complete a real Fitbit pairing as the official app does.

## 6. What exists but is not wired into production

- Complete GoldenGate native stack (`libxp.so`, `GoldenGate`/`Bridge`/`Stack`/`RunLoop`, DTLS `"DSNG"` config, CoAP probes) — reachable only via developer-diagnostics actions (`MainActivity.kt:259-330`).
- `GattlinkTxSerializer` — production-grade TX write serializer with timeout/late-callback handling (commonMain).
- `createBond()` experiments — diagnostic only; `FitbitGoldenGateDiagnostic.kt:197-206` explicitly documents the correct insight that *"Fitbit does NOT call createBond() before GATT connection — bonding happens later via encrypted characteristic access or CoAP over Gattlink"* — consistent with the official trace (bond at ~61 s).

## 7. Notable gaps vs official

1. **No GATT server** — the single largest architectural divergence. The tracker expects to connect to phone-hosted services (`ABBAFC00`, `16bcfd00`); BlueBit cannot accept that connection.
2. **No MTU request in production** — official negotiates 247; BlueBit's production pairing runs at default MTU 23, which would throttle any real Gattlink/DTLS exchange even if the server role existed.
3. **No Service Changed (2A05) notification** — official enables it; BlueBit does not.
4. **No delayed bonding** — official bonds ~61 s in after GG session; BlueBit never bonds in production (diagnostic comment confirms bonding is expected *after* linkup, but nothing implements that trigger).
5. **ABI risk** — `libxp.so` ships arm64-v8a only; on x86_64 emulators/devices the GoldenGate stack cannot load (relevant to the diagnostic path, not production).

## 8. Assumptions & unknowns

- `16bcfd00-253f-c348-e831-0db3e334d580` semantics unknown — needs decompiled official-app GATT service definition or a second trace to identify.
- Whether the Inspire 3 *requires* the phone-side server for pairing completion is unverified — the observed session continued past bonding, but end-to-end sync was not followed to completion.
- BlueBit's ABBAFC01/02/03 client-side subscriptions may still be correct for a *different* Fitbit role (e.g., device-as-server firmware variants); the trace only covers Inspire 3.
- `ebc14dca-1453-4821-9ecc-c165778a42e5` (server callback UUID) has no BlueBit counterpart — likely an internal Fitbit app/service UUID, not a GATT attribute.

## 9. Verdict

BlueBit's **production** Inspire 3 pairing reproduces only the transport-reset slice of the official flow (client connect → cache read → ephemeral write → notification enable → RESET handshake). The official app's defining features — **dual-role GATT (phone-hosted server), MTU 247, Service Changed notifications, deferred post-session bonding, and the GoldenGate/DTLS/PSN session** — are either missing entirely or confined to developer diagnostics. The diagnostic GoldenGate stack is the closest existing asset toward parity, but it is client-only as well (no `BluetoothGattServer` usage found anywhere in the codebase).
