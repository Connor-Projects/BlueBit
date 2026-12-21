# Fitbit Authentication & Server Architecture — Stage 0 Research Report

**Scope:** Read-only investigation of how the official Fitbit Android app authenticates and
authorises an Inspire 3 wearable, and what role Fitbit's backend plays relative to the local
GoldenGate/GATTLink session. No source code was modified. No pairing, bonding, or credential
extraction was performed.

**Evidence base:**
- Decoded official Fitbit APK sources: `G:\Dev\BlueBit\Decoded\Fitbit-base\sources`
- Official app emulator logcat: `/tmp/fitbit_logcat.txt` (Inspire 3 pairing, 2025-11-10 16:05–16:06)
- BlueBit sources under `G:\Dev\BlueBit\BlueBitApp\app\src`
- Prior audit: `G:\Dev\BlueBit\FITBIT_INSPIRE3_OFFICIAL_VS_BLUEBIT_AUDIT.md`

---

## 1. Executive summary

Fitbit device authentication is **three layered mechanisms**, not one:

1. **Account authentication (backend, HTTPS).** The user signs in to Fitbit's service with a
   normal account session (OAuth-style bearer auth via the app's API client). This is
   independent of the wearable and is a prerequisite for backend-mediated steps.

2. **Device credential provisioning (backend → phone).** The backend issues **per-device
   AES-256 key pairs** (`primaryKey`/`secondaryKey` with `keyId`s) through an authenticated API
   call, `GET user/-/devices/device/{deviceId}/keys` (decoded source:
   `defpackage/pdk.java`, method `d()`). The phone stores them in **AndroidKeyStore**. These keys
   are the pre-shared keys used for the **DTLS "mobile data" identity** (`MD-<keyId>-<instanceId>`)
   inside GoldenGate. **VERIFIED** — see §5/§6.

3. **Local device session (BLE + GoldenGate + DTLS-PSK + CoAP).** The phone and tracker establish
   a dual-role GATT link, run GoldenGate/PSN over GATTLink, optionally DTLS with PSK identities
   (`hello`, `BOOTSTRAP`, `MD-…`), and exchange CoAP requests (`pair/display`, `bond/control`,
   `pair/affiliation`, `pair/attestation`, `pair/registration`). Android Bluetooth bonding is a
   *separate, delayed* link-layer step (~61 s after session start). **VERIFIED** for mechanism;
   per-endpoint semantics partially verified.

**Bottom line:** the backend does not sit in the data path of the BLE session, but it **does
provision the cryptographic credentials** (DTLS PSKs and likely registration/attestation data)
that the local session uses. Whether a *fresh* pairing can complete fully offline is not proven
by available evidence — see §10.

---

## 2. Official Fitbit pairing timeline (from `/tmp/fitbit_logcat.txt`)

Device: Inspire 3, address `D8:9E:C1:BA:3D:E4` (Bluetooth alias redacted in places).
App: `com.fitbit.FitbitMobile` 5.12.1, uid 10211.

| Time | Event | Evidence |
|---|---|---|
| 16:04:13–16:04:57 | Fitbit app process restarts; several `ConnectivityService.requestNetwork` calls for uid 10211 (app sync/startup activity, likely post sign-in) | logcat lines ~18290–35204 |
| 16:05:15.989 | LE scan start (scannerId=5) | GATT/BT stack logs |
| 16:05:15.995 | GATT **server** `registerCallback`, app UUID `ebc14dca-1453-4821-9ecc-c165778a42e5` | BluetoothGattServer log |
| 16:05:16.033 | Local GATT service `16bcfd00-253f-c348-e831-0db3e334d580` added | GATT server log |
| 16:05:16.047 | Local GATT service `abbafc00-e56a-484c-b832-8b17cf6cbfe8` added (ABBAFC family) | GATT server log |
| 16:05:16.154 | GATT **client** `connect()` → `D8:9E:C1:BA:3D:E4`, autoConnect=false; client app UUID `afd4a16d-5d9e-4979-9250-cd6f44bdcb17` | GATT client log |
| 16:05:16.483 | **Both** server-side and client-side links report connected — dual-role established | GATT server+client logs |
| 16:05:18.474 | `configureMTU` → MTU 247 | GATT log |
| 16:05:18.505 | Service Changed (`00002A05`) notifications enabled | GATT log |
| 16:05:18.778 | Notifications enabled on `abbaff02-e56a-484c-b832-8b17cf6cbfe8` (GATTLink TX) | GATT log |
| ~16:05:19.0–19.3 | GoldenGate (`gg.xp.gattlink`) session active; PSN sequence/ack traffic | GoldenGate logs |
| ~16:05:19.1 | **DTLS warning:** `GG_DtlsProtocol_ResolvePsk … GG_TlsKeyResolver_ResolveKey failed to resolve key with identity 4D442D41333736423033432D3641463839353730` (hex = `MD-A376B03C-6AF89570`) → DTLS reset/restart | GoldenGate log |
| 16:06:17.090 | `BluetoothAdapterService.createBond()` for the tracker, uid 10211 | logcat line 38794 |
| 16:06:20 | Android pairing dialog shown; user confirms | UI/bond logs |
| 16:06:23.865 | `BOND_BONDING → BOND_BONDED` | bond state logs |
| 16:06:27+ | Companion-device association / post-pair sync | system logs |
| (next `requestNetwork` for uid 10211) | 16:21:41 — **no new network requests during the 16:05–16:06 pairing window** | ConnectivityService log |

**Important caveat on the network row:** `requestNetwork` is issued per connectivity *need*, and
the app may reuse an already-bound network. Absence of new `requestNetwork` calls is **weak
evidence** that no HTTPS traffic occurred during pairing — it does not prove it. See §4.

---

## 3. BLE vs GoldenGate vs backend authentication — architecture

```
┌─────────────────────────────┐         HTTPS (account session)         ┌──────────────────┐
│   Fitbit backend            │◄───────────────────────────────────────►│  Fitbit app      │
│  - user auth (OAuth session)│   GET user/-/devices/device/{id}/keys   │  (uid 10211)     │
│  - device key provisioning  │   → primaryKey/secondaryKey AES keys     │                  │
│  - device registration /    │   → stored in AndroidKeyStore            │  API client: skx │
│    attestation (inferred)   │                                          │  (bjbv/qvx DI)   │
└─────────────────────────────┘                                          └────────┬─────────┘
                                                                                   │
                                              ┌────────────────────────────────────┤
                                              │ dual-role BLE                     │
                                              ▼                                    ▼
                                    ┌───────────────────┐            ┌──────────────────────┐
                                    │  GATT client role │            │  GATT server role    │
                                    │  (connect to      │            │  services:           │
                                    │   tracker)        │            │  16bcfd00…, ABBAFC00 │
                                    └─────────┬─────────┘            └──────────┬───────────┘
                                              │   GATTLink frames (notifications) │
                                              ▼                                 ▼
                                    ┌────────────────────────────────────────────────────┐
                                    │  GoldenGate / PSN (seq+ack reliability)            │
                                    │  over GATTLink — local, tracker↔phone only        │
                                    └───────────────────────┬────────────────────────────┘
                                                            │
                                              optional DTLS layer ("DSNG" stack)
                                              PSK identities:
                                                "hello"     → fixed 16-byte demo key
                                                "BOOTSTRAP" → fixed 16-byte bootstrap key
                                                "MD-<id>-<iid>" → AndroidKeyStore AES key
                                                            │
                                                            ▼
                                              CoAP endpoints (local, over GG link):
                                                pair/display (PUT)
                                                bond/control (PUT)
                                                pair/affiliation, pair/attestation,
                                                pair/registration (observed in BlueBit
                                                diagnostic probes; official app has
                                                PairCommandsHandler + CoAP resources)
                                                            │
                                              ~61 s later:
                                              Android createBond() → pairing dialog
                                              → BOND_BONDED (link-layer encryption,
                                              independent of DTLS)
```

**Key architectural fact:** the backend is **not in the BLE/CoAP data path**. It provisions
credentials *before/alongside* the local session, and (inferred) receives registration/sync
updates *after*. The tracker never talks to Fitbit's servers directly in this trace — all
server traffic is phone↔backend HTTPS.

---

## 4. Timestamp-correlated network and BLE events

| Window | BLE/GG events | Network events (uid 10211) | Interpretation |
|---|---|---|---|
| 16:04:13–16:04:57 | — (emulator recovering from system_server restart; app process restarts pid 2213→3879→4372) | 8× `requestNetwork` | App startup / post-sign-in sync burst. These are the only confirmed network requests near pairing. |
| 16:05:15–16:06:30 | Full pairing sequence: scan → dual-role GATT → MTU 247 → GG/PSN up → DTLS `MD-…` resolve **failure + restart** → `createBond` at 16:06:17 → BONDED 16:06:23 | **No new `requestNetwork` entries** | Either pairing completed using already-fetched credentials/sockets, or HTTPS calls reused an existing binding (invisible to this log). **Cannot distinguish.** |
| 16:21:41 | — | `requestNetwork` resumes | Periodic sync/background activity. |

**Explicit statement:** no HTTPS request/response bodies, hostnames, or endpoint URLs were
captured in this logcat (no HTTP client logging at default level). **Backend authentication
mechanism during this specific pairing trace remains UNVERIFIED at the wire level** — the
backend role is established from decoded source code, not from observed traffic.

Corroborating detail: the DTLS `MD-A376B03C-6AF89570` key-resolution **failure** at ~16:05:19,
immediately followed by a DTLS reset/restart, indicates the mobile-data key was **not yet in
AndroidKeyStore at GG startup** — consistent with key sync happening lazily (via
`SyncMobileDataKeysOperation`) either just before or shortly after GG came up. Whether the
session succeeded on retry with a fetched key, or fell back to `hello`/`BOOTSTRAP`, is not
determinable from this log.

---

## 5. Authentication mechanism findings

### 5.1 DTLS credential chain (decoded source — VERIFIED)

`G:\Dev\BlueBit\Decoded\Fitbit-base\sources\com\fitbit\goldengate\bindings\dtls`:

- `TlsKeyResolverRegistry` initializes the resolver chain with `HelloTlsKeyResolver`, then
  registers `BootstrapTlsKeyResolver`, and (per `nnw.java` DI wiring) a
  `MobileDataTlsKeyResolver` fed by `qwi` → `pdk` (MobileDataKeyManager).
- `HelloTlsKeyResolver`: identity `"hello"` → fixed 16-byte key (demo/bootstrap value —
  **not** a real credential; treat as protocol placeholder).
- `BootstrapTlsKeyResolver`: identity `"BOOTSTRAP"` → fixed 16-byte key (bootstrap phase).
- `MobileDataTlsKeyResolver`: recognizes 20-byte identity `MD-<8 hex>-<8 hex>` (e.g.
  `MD-A376B03C-6AF89570` — exactly the identity in the logcat failure) and calls
  `plj.b(keyId)` to obtain the real key.

`defpackage/nnw.java:73` — `nqj.h = new qwi(pdk.b())`: the `plj` provider is backed by
**MobileDataKeyManager** (`pdk`).

`defpackage/qwi.java` — `b(long keyId)` → `pdk.a(keyId)` → AndroidKeyStore `getKey` →
`SecretKey.getEncoded()`.

`defpackage/pdk.java` ("MobileDataKeyManager"):
- `d(skx, deviceId)` performs authenticated API GET
  `user/-/devices/device/{deviceId}/keys` → parses `data.attributes.primaryKey` /
  `secondaryKey` (`key` = Base64 AES key, `keyId` = long) → stores both as
  `SecretKeySpec(..., "AES")` in AndroidKeyStore (`f()`), then persists the keystore
  (`c().b(keyStore)`).
- Guarded by `yuy.b(context)` (connectivity/device check).

`defpackage/okk.java` — `SyncMobileDataKeysOperation.c()`: background sync op that calls
`pdk.b().d(apiClient, deviceId)` and broadcasts
`ACTION_MOBILE_DATA_KEYS_SYNCED` with `EXTRA_ENCODED_ID`.

`defpackage/okl.java` — broadcast receiver that re-triggers `okk` (key re-sync path).

### 5.2 Local CoAP endpoints (VERIFIED in source)

Official app (`com.fitbit.goldengate`):
- `commands/PairCommandsHandler.java:82,115` — `OutgoingRequestBuilder("pair/display", PUT)`
- `bond/CoapBondControlResource.java:53` — `OutgoingRequestBuilder("bond/control", PUT)`

BlueBit diagnostic probes (`FitbitGoldenGateDiagnostic.kt` ~lines 723–731) target
`pair/affiliation`, `pair/attestation`, `pair/registration` — consistent with a device-side
pairing/attestation/registration resource family, though official-side handlers for those
exact paths were not located in the time-boxed search (**PARTIALLY VERIFIED**).

### 5.3 What was NOT found

- No certificate/X.509 mutual-TLS path in the DTLS resolvers — DTLS is **PSK-only** in the
  observed chain (VERIFIED for the resolvers present; other resolvers could exist).
- No evidence the tracker itself contacts Fitbit servers — all backend traffic observed is
  app↔backend HTTPS.
- No captured HTTPS bodies/hosts during pairing (§4 caveat).

---

## 6. Native GoldenGate authentication capabilities (`libxp.so`)

BlueBit's JNI bindings (`app/src/androidMain/kotlin/com/fitbit/goldengate/bindings/`):

- `GoldenGate.kt` — loads `libxp.so`, `initModulesJNI`, logger registration, run loop. **No
  credential fetching, no backend calls.**
- `Bridge.kt` — native TX → BLE write; BLE RX → native. Status-returning TX path exists.
- `Stack.kt` — `create` receives the configured `TlsKeyResolver` chain (passed to native);
  `updateMtu(mtu)` forwards `mtu-3`; DTLS status callback exposed.
- `GattlinkStackConfig.kt` — native config descriptor `"G"`.
- `DtlsSocketNetifGattlinkStackConfig.kt` — descriptor `"DSNG"`: DTLS + socket + netif +
  GATTLink, with RX/TX window, buffer hysteresis, expected-ACK timeout parameters.

**What `"DSNG"` enables:** the full stack = DTLS-secured socket over a GATTLink netif — i.e.,
CoAP/UDP-style traffic carried inside the DTLS session over BLE GATTLink. `"G"` is the bare
GATTLink transport without DTLS/socket/netif.

**Credential supply path:** Kotlin constructs the `TlsKeyResolver` chain → JNI → native stack.
The resolvers themselves are **Java/Kotlin objects invoked from native via JNI callbacks**
(the `GG_TlsKeyResolver_ResolveKey` log line is the native→Java callback failing). The native
stack does **not** fetch credentials itself — it asks the registered resolver, which reads
AndroidKeyStore, which was populated by the backend sync (`pdk.d`). **VERIFIED.**

**Does native expect backend credentials?** Indirectly yes: the `MD-…` identity keys only exist
if `SyncMobileDataKeysOperation` previously fetched them. `hello`/`BOOTSTRAP` are static
fallbacks usable without backend. **VERIFIED** (mechanism), **INFERRED** (that production
sessions require `MD-` keys — the observed resolve failure suggests they are expected).

**CoAP probes** (`CoapReadOnlyProbe.kt`, `DtlsBootstrapProbe.kt`,
`FitbitGoldenGateDiagnostic.kt` ~562–704): create CoAP endpoints over the stack and probe
pairing resources — read-only diagnostics; they expose endpoint existence/response codes but
no auth bypass. BlueBit's `DtlsBootstrapProbe` presumably exercises the `BOOTSTRAP` identity.

---

## 7. Backend dependencies

| Dependency | Evidence | Classification |
|---|---|---|
| User account auth before pairing | App requires sign-in before device setup; API client `skx`/`bjbv` is session-authenticated | VERIFIED |
| Per-device DTLS key provisioning | `pdk.d()` → `user/-/devices/device/{id}/keys` → AES keys → AndroidKeyStore | VERIFIED (mechanism) |
| Device registration endpoint | Onboarding code exists under `device/onboarding/impl/tracker`; exact calls not traced | PARTIALLY VERIFIED |
| Attestation/registration over CoAP | `pair/attestation`, `pair/registration` resource names in BlueBit probes; official handlers not confirmed | PARTIALLY VERIFIED |
| Post-pair sync | `ACTION_MOBILE_DATA_KEYS_SYNCED` broadcast; companion association at 16:06:27 | VERIFIED (existence), details UNKNOWN |
| Internet required for initial pairing | Not proven either way — see §10 Q9 | UNKNOWN |

---

## 8. BlueBit implementation gaps

### Local implementation requirements (all currently missing or diagnostic-only in production)

| Requirement | BlueBit status |
|---|---|
| Dual-role GATT (client + server with `16bcfd00…`, `ABBAFC00…` services) | **MISSING** in production — `Inspire3PairingHandler.kt` is client-only; no `BluetoothGattServer` anywhere in `app/src` |
| GoldenGate/PSN over GATTLink | Native stack exists (`libxp.so` + full JNI bindings) but **diagnostic-only**; not wired into `Inspire3PairingHandler`/`FitbitProvider` production path |
| DTLS (`DSNG` config + resolver chain) | Implemented in diagnostics; `hello`/`BOOTSTRAP` resolvers present; **no `MobileDataTlsKeyResolver` equivalent** — no AndroidKeyStore key provisioning, no backend key sync |
| CoAP client over GG | `CoapReadOnlyProbe`/`FitbitGoldenGateDiagnostic` only |
| MTU 247 negotiation | Missing in production handler (stays 23) |
| Service Changed (`2A05`) notifications | Missing in production |
| Delayed bonding (~61 s post-linkup) | Missing in production; diagnostics document the correct insight but don't implement it |
| Device identity / ephemeral UUID exchange | Partially present (cache-pointer read/write + ephemeral UUID write in `Inspire3PairingHandler`) |

### Backend requirements (if BlueBit ever targets genuine Fitbit device sessions)

- Legitimate Fitbit account authentication — **cannot be fabricated**; requires real user
  credentials/OAuth flow or an officially sanctioned partner API.
- Device registration + credential provisioning via Fitbit's authenticated API
  (`user/-/devices/device/{id}/keys` etc.) — requires authorized API access.
- Session authorization/sync — backend-issued, not locally derivable.

### Unknowns (cannot be resolved from available evidence)

- Exact CoAP resource set and payload schemas for `pair/affiliation`, `pair/attestation`,
  `pair/registration`, `bond/control` (request/response formats, ordering, required fields).
- Whether `pair/attestation` carries backend-issued tokens or device-generated proofs.
- Whether initial pairing strictly requires prior key sync, or `BOOTSTRAP` suffices for
  first-contact (the observed `MD-` failure + DTLS restart hints at retry-after-sync, unproven).
- Offline pairing behavior (Q9/Q10 below).
- Whether the backend learns of pairing via a dedicated "device registered" call during the
  session or only via later sync.

---

## 9. Security and compatibility considerations

- **Do not fabricate credentials.** The `hello`/`BOOTSTRAP` keys are protocol placeholders;
  using them to impersonate a provisioned session would be both insecure and non-functional
  against real `MD-`-expecting peers.
- **DTLS is PSK, not certificate-based** in the observed chain — key custody = AndroidKeyStore
  + backend sync. Any BlueBit implementation must treat provisioned keys as secrets.
- **Bonding ≠ authentication.** Android bonding (delayed ~61 s) provides link-layer encryption
  but is not the device-authorization mechanism; DTLS PSK + CoAP pair/attestation carry the
  actual trust.
- **Dual-role is mandatory.** The official app's server role (`16bcfd00…`, `ABBAFC00…`) is how
  the tracker initiates/accepts phone-side resources; a client-only implementation cannot
  reproduce the official session.
- Compatibility risk: reproducing GoldenGate/DTLS faithfully enough for a real Inspire 3 to
  accept the session is a substantial reverse-engineering effort with no official spec.

---

## 10. Answers to the ten architecture questions

| # | Question | Verdict | Basis |
|---|---|---|---|
| 1 | Does the app authenticate the user independently of the wearable? | **VERIFIED** | Sign-in precedes pairing; all backend calls use the authenticated `skx`/`bjbv` API client |
| 2 | Does the backend authenticate or register the Inspire 3? | **PARTIALLY VERIFIED** | Backend provisions per-device keys (`pdk.d`) — VERIFIED mechanism; explicit "register this device" call not traced |
| 3 | Does the tracker authenticate itself to the phone? | **PARTIALLY VERIFIED** | CoAP `pair/attestation`/`pair/display`/`bond/control` exchange over local GG link; exact attestation semantics UNKNOWN |
| 4 | DTLS certs, PSK, or other? | **VERIFIED** | PSK via `TlsKeyResolver` chain: `hello`, `BOOTSTRAP`, `MD-<keyId>-<iid>` → AndroidKeyStore AES keys |
| 5 | Is a backend-issued credential required before GG session? | **PARTIALLY VERIFIED** | `MD-` keys require prior backend sync; `hello`/`BOOTSTRAP` work without. Observed `MD-` resolve failure + DTLS restart suggests `MD-` is expected for the real session — INFERRED |
| 6 | CoAP local, remote, or both? | **VERIFIED (local)** | CoAP runs over the native netif inside the DTLS/GATTLink session — phone↔tracker only; no CoAP-to-internet path observed |
| 7 | Role of Android bonding? | **VERIFIED** | Delayed link-layer pairing ~61 s after GG linkup; independent of DTLS/CoAP auth; user-confirmed |
| 8 | Device-specific credentials from backend? | **VERIFIED** | `primaryKey`/`secondaryKey` AES keys + keyIds per device, fetched via authenticated API, stored in AndroidKeyStore |
| 9 | Which pairing parts work without internet? | **PARTIALLY VERIFIED** | BLE + GG + CoAP pair/* plausibly offline; `MD-` DTLS keys and any registration require prior sync. No offline test performed — INFERRED for the offline-capable subset |
| 10 | What if backend unavailable? | **UNKNOWN** | No evidence captured. Likely: pairing may proceed on `BOOTSTRAP`/cached keys but key sync, registration, and post-pair sync fail. Needs a controlled offline test (not performed per scope) |

---

## 11. Recommended next research milestone

**Milestone R1 — CoAP pairing protocol capture (read-only, official app).**
Instrument the *official* app's GoldenGate/CoAP layer (Frida hook on the CoAP resource handlers
or GG send/recv, **without** decrypting DTLS or extracting keys) to record:

1. Ordered CoAP request/response sequence during Inspire 3 pairing
   (`pair/display`, `pair/attestation`, `pair/affiliation`, `pair/registration`, `bond/control`).
2. Exact timing of `SyncMobileDataKeysOperation` relative to GG startup and the observed
   `MD-…` DTLS restart — resolves Q5/Q9.
3. Whether any HTTPS request fires inside the pairing window (packet capture or Cronet/OkHttp
   logging on a non-production test build of the official app — requires authorized access).

This converts the largest UNKNOWNs (endpoint schemas, backend timing, offline behavior) into
VERIFIED facts without touching BlueBit production code or Fitbit credentials.

**Do not proceed to BlueBit implementation** until R1 establishes whether the local CoAP
pairing flow is self-contained (backend only provisions keys) or inherently requires live
backend registration — that determines whether a legitimate BlueBit implementation is even
architecturally possible without Fitbit partner authorization.

---

## Appendix — key source references

| Fact | Path |
|---|---|
| MobileDataKeyManager (backend key fetch → AndroidKeyStore) | `Decoded/Fitbit-base/sources/defpackage/pdk.java` (`d()` ~line 76, `a()` ~line 60) |
| Key sync operation | `defpackage/okk.java` (`SyncMobileDataKeysOperation.c()` ~line 36) |
| Re-sync receiver | `defpackage/okl.java` |
| DI wiring of key provider | `defpackage/nnw.java:73-74` |
| `plj` provider impl | `defpackage/qwi.java` |
| DTLS resolvers (hello/BOOTSTRAP/MD-) | `Decoded/Fitbit-base/sources/com/fitbit/goldengate/bindings/dtls/` |
| Official CoAP pair/bond endpoints | `com/fitbit/goldengate/commands/PairCommandsHandler.java:82,115`; `com/fitbit/goldengate/bond/CoapBondControlResource.java:53` |
| BlueBit GG bindings | `BlueBitApp/app/src/androidMain/kotlin/com/fitbit/goldengate/bindings/{GoldenGate,Bridge,Stack,GattlinkStackConfig,DtlsSocketNetifGattlinkStackConfig}.kt` |
| BlueBit GG diagnostic (CoAP probes, bond-after-linkup note) | `BlueBitApp/app/src/androidMain/kotlin/bluebit/fitbit/diagnostics/FitbitGoldenGateDiagnostic.kt` (~197–206, 562–704, 723–731) |
| Production pairing handler (client-only) | `BlueBitApp/app/src/androidMain/kotlin/bluebit/fitbit/Inspire3PairingHandler.kt` |
| Official pairing logcat | `/tmp/fitbit_logcat.txt` (device `D8:9E:C1:BA:3D:E4`, 16:05:15–16:06:30) |

---

# R1 Addendum — Live Protocol Capture Results (2025-11-10)

**Method:** official Fitbit app 5.12.1 on rooted userdebug emulator (`google_apis;android-35;x86_64`,
`adb root`, frida-server 16.7.19), BLE via Bumble/netsim bridge to real Inspire 3
(`D8:9E:C1:BA:3D:E4`). Two complementary capture paths:

1. **Native GG verbose logging** — `setprop debug.gg.log.config info` enables FINE/FINER/FINEST
   logging inside `libxp.so` (property read by native code; string `debug.gg.log.config` and
   env `GG_LOG_CONFIG` found in libxp.so). Zero instrumentation risk. Capture: `/tmp/gg_logcat.txt`.
2. **Frida Java hooks** (frida 16.7.19 — frida 17 unbundled the Java bridge) for CoAP builder,
   DTLS PSK resolver, OkHttp/Cronet. **Findings: several hooks destabilize the app** — see §R1.4.

## R1.1 Verified: DTLS session parameters (native log, handshake at 17:21:03)

```
GG_StackBuilder_BuildStack: stack is secure: true
stack IP MTU = 1280            local=169.254.0.2  remote=169.254.0.3  netmask=255.255.255.254
compression enabled: no        UDP port 5684 (CoAP)
creating DTLS element          MbedTLS 3.6.7
creating Datagram Socket       local_port=5684 remote_port=5684
creating Gattlink client       buffer_size=2560, tx/rx_window=0, initial_max_fragment_size=20
GG_DtlsProtocol_ResolvePsk:    resolving PSK identity, size=20
GG_TlsKeyResolver_ResolveKey returned 0          (SUCCESS — key already in keystore)
ssl handshake completed:       cipher suite TLS-PSK-WITH-AES-128-CCM, version DTLSv1.2
state = GG_TLS_STATE_SESSION
```

- **DTLS 1.2, PSK-only, AES-128-CCM** — VERIFIED at protocol level.
- PSK identity size=20 bytes = `"MD-" + 8hex + "-" + 8hex` (MobileData identity). Resolved
  successfully on reconnect because `SyncMobileDataKeysOperation` had previously populated
  AndroidKeyStore. **VERIFIED.**
- Stack layering VERIFIED: `CoAP → DTLS(mbedtls) → UDP/5684 → IPv4 link-local → lwip netif →
  GATTLink(PSN) → BLE`. `"secure: true"` corresponds to the `"DSNG"` config.
- Only **one** DTLS handshake observed (phone's GG *client* role). No second/server-role
  handshake appeared in ~7 min of capture — the phone-hosted GATT services
  (`16bcfd00…`, `ABBAFC00…`) did not trigger a visible second DTLS session in this window
  (PARTIALLY VERIFIED — tracker→phone CoAP may reuse the same session or a different mechanism).

## R1.2 Verified: CoAP protocol on the wire (native log, message-level)

`GG_CoapEndpoint_LogMessage` prints every CoAP message: code, type (CON/NON/ACK),
msg id, token, options, payload size. Uri-Path = option 11, Uri-Query = option 15.
Blockwise BLOCK2 transfers (1024-byte blocks) confirmed for large responses.

**Session-establishment sequence** (immediately after DTLS `GG_TLS_STATE_SESSION`, 17:21:03.9+):

| Order | Dir | Method+Path | Query | Payload | Notes |
|---|---|---|---|---|---|
| 1 | out | GET `exercise/sessions` | — | 0 | capability/session probe |
| 2 | in | POST `events` | — | 6 | tracker→phone event |
| 3 | out | GET `sync/config` | — | 0 | → 4.04 observed |
| 4 | out | GET `exercise/capabilities` | — | 0 | → 2.05 (9B) |
| 5 | out | GET `liveactivity` | — | 0 | → 2.05 (25B), then ~1 Hz polling |
| 6 | ? | POST `md/3d02` | — | **32** | ×3 — "md/" = mobile-data namespace; `0x3d02`=15618 matches phone-registered resource `md/<hex>` in `GoldenGateCommandHandler` |

Steady state (7+ min): `GET liveactivity` ~1 Hz; on pull-to-refresh:
`GET sync/dump` + `PUT sync/response` with query `event=PULL_TO_REFRESH_FOREGROUND&req=<uuid>`;
`GET /settings/capabilities`; blockwise multi-KB responses.

**Not observed:** `pair/*`, `bond/control`, `pair/attestation` — this was a *reconnect*
session on an already-paired device. Fresh-pairing CoAP flow remains uncaptured (see R1.5).

## R1.3 Backend correlation (partial)

- `ConnectivityService.requestNetwork` for `com.fitbit.FitbitMobile` (uid 10209) at
  **17:21:05.158** — ~1.3 s after DTLS session establishment (17:21:03.897). Indicates backend
  work is triggered by/alongside session bring-up (key sync, registration check, or sync).
- App uses **in-process GMS Cronet** (`org.chromium.net.impl`, `cr_CronetUrlRequestContext`
  logs in app pid) for API traffic — confirmed active at 17:18:37 (startup burst) and
  17:24:42. URL-level capture still not achieved (see R1.4).
- **HTTPS request URLs during device sync: still UNVERIFIED.** `requestNetwork` proves
  connectivity need, not specific endpoints.

## R1.4 Frida stability findings (important for future instrumentation)

- frida 17.x python bindings **do not auto-load the Java bridge** (`Java is not defined`).
  Use frida **16.7.19** (venv) + matching frida-server.
- Hooking `CoapEndpoint.addResourceHandler` → **SIGSEGV in `artQuickGenericJniTrampoline`**
  during `GoldenGateCommandHandler.registerResourceHandlers` (GG init). Deferred hooking did
  not help — the wrapper itself is the problem.
- `Stack.create` hook → SIGSEGV inside `Stack.createStack` (native call).
- Even minimal hooks (OutgoingRequestBuilder.$init + HttpEngine + Cronet) correlated with a
  later SIGSEGV on `RxComputationTh` inside `LiveDataCommandsHandler.readLiveData` JNI path —
  **inconclusive** whether hook-caused or pre-existing native instability; app ran clean for
  minutes with zero hooks.
- `defpackage.*` jadx names are **not** runtime names (R8 obfuscated; `okk`/`pdk` resolved to
  unrelated classes). Always verify with `Java.enumerateLoadedClassesSync` + `Java.use` probe.
- GMS Cronet classes (`org.chromium.net.impl.*`) live in a **separate classloader**;
  `Java.use` fails, `Java.enumerateClassLoaders` API errored in frida 16.7.19.
- **Recommended future path:** rely on `debug.gg.log.config` native logging (stable, complete
  for GG/CoAP/DTLS) + logcat; use frida only for Java-layer HTTPS if a stable hook point is
  found (e.g., Retrofit service interface or `bjbv` API client — needs correct class names).

## R1.5 Remaining unknowns after R1

- Fresh-**pairing** CoAP sequence (`pair/display`, `pair/attestation`, `pair/affiliation`,
  `pair/registration`, `bond/control`) — requires unpairing + re-pairing under GG verbose
  logging (the native log will capture it with zero instrumentation risk — recommended next step).
- `md/3d02` POST payload semantics (32 bytes ×3 at session start — possibly key/attestation
  confirmation; payload content not decoded).
- Whether tracker→phone direction uses a second DTLS context (none observed in reconnect window).
- Exact HTTPS endpoints fired at session bring-up (17:21:05 requestNetwork) — needs working
  HTTPS hook or authorized packet capture.
- Offline pairing behavior — still untested.

---

# R2 Addendum — Fresh Pairing Capture (2025-11-10 17:41 UTC)

Device removed from Fitbit account in-app, tracker placed in pairing mode, re-paired.
Captures: `/tmp/gg_logcat.txt` (GG verbose, `debug.gg.log.config=info`),
`/tmp/full_logcat_r1.txt` (unfiltered logcat).

## R2.1 Pairing session timeline (GG native log)

| Time (UTC) | Event |
|---|---|
| 17:41:44–45 | BLE reconnect → `GG_StackBuilder_BuildStack`: `stack is secure: true`, local 169.254.0.2 / remote 169.254.0.3 |
| 17:41:46.118 | `GG_DtlsProtocol_ResolvePsk`: PSK identity **size=20** → `GG_TlsKeyResolver_ResolveKey returned 0` (**SUCCESS**) |
| 17:41:46.140 | DTLS handshake completed — `TLS-PSK-WITH-AES-128-CCM`, DTLSv1.2 → `GG_TLS_STATE_SESSION` |
| 17:41:46.169 | **PUT `pair/display`** (payload=2 bytes) — first pairing-specific CoAP request |
| 17:41:46.2–.4 | POST `events`(6B) → 2.04; GET `sync/config` → 2.04/2.05(9B) |
| 17:41:47.2–.3 | POST `md/3d02` ×2 (32-byte payloads) → 2.04 |
| 17:41:52.099 | **GET `sync/dump` with query `t=pair`** — pairing-type data dump; blockwise response 165B then multi-1024B blocks |
| 17:41:54.895 | **PUT `pair/display`** again (payload=2) → 2.04 |
| 17:41:55+ | GET `sync/dump` (no query) → large blockwise responses; steady-state resumes |

## R2.2 Key findings

1. **`pair/display` is a PUT with a 2-byte payload**, sent twice (~8s apart) bracketing a
   `sync/dump?t=pair` — consistent with `PairCommandsHandler` (`pair/display`, PUT) showing a
   pairing prompt/status on the tracker display. VERIFIED endpoint + method + rough semantics.
2. **`sync/dump?t=pair`** — the `t=` query parameter selects a pairing-scoped dump. VERIFIED.
3. **DTLS PSK resolved successfully during pairing** — the `MD-` key was already in
   AndroidKeyStore. Because the device was removed at the *account* level but the tracker
   retained its key material, this was account-repair, not factory-fresh pairing. A true
   factory-reset pairing may exercise `BOOTSTRAP`/`hello` identities instead — **untested**.
4. **`PUT bond/control` observed** (17:42:41.772, ~0.8s before Android `createBond`):
   URI `bond/control`, CoAP option 27 (uint) = **6**, 2-byte payload → 2.04. This is the
   `CoapBondControlResource` (`com/fitbit/goldengate/bond/CoapBondControlResource.java`) —
   GoldenGate notifies the tracker to expect bonding, then the phone calls
   `BluetoothDevice.createBond()` at 17:42:42.545; BOND_BONDING 17:42:42.566 →
   BOND_BONDED 17:42:55.257 (~13s, user confirmation). This **corrects R2.2 item 4**:
   `bond/control` DOES exist and is the bridge between the CoAP session and Android
   bonding. VERIFIED endpoint, method, and ordering. Option-27 value 6 and payload
   semantics remain UNKNOWN.
5. **No `pair/attestation`, `pair/registration`, or `pair/affiliation` CoAP messages
   observed** — pairing authorization appears to ride on the DTLS-PSK session +
   `pair/display` + `md/3d02` exchanges + backend account linking. PARTIALLY VERIFIED —
   factory-fresh pairing may differ.
6. `md/3d02` POSTs (32-byte payload) recur at every session start including pairing —
   likely a mobile-data key/identity confirmation message. INFERRED.
7. Backend `requestNetwork` for the app fired at 17:41:11.9 (pre-pairing, account removal
   sync) — pairing-window HTTPS correlation still not URL-level verified.
8. **Bonding timing confirmed**: `PUT bond/control` → `createBond()` ~0.8s later →
   BOND_BONDED ~13s after (user confirm dialog). This matches the R1-reconnect delay
   (~60s post-linkup) only coincidentally — here bonding was triggered by the
   `bond/control` exchange during the pairing flow, ~56s after stack build
   (17:41:45→17:42:42).

## R2.3 Updated architecture conclusions

- **Local session bootstrap requires NO live backend call**: BLE → GATTLink → IPv4/UDP5684 →
  DTLS-PSK (`MD-` key from AndroidKeyStore) → CoAP — all local. The only backend dependency is
  *prior* key provisioning (`SyncMobileDataKeysOperation`) and account-level device linking.
- **Q5 refined:** a backend-issued credential IS required before GoldenGate's *secure* session —
  but it must have been synced *previously*; the session itself does not fetch it inline.
- **Q9/Q10 refined:** reconnect works fully offline once keys are cached (this session ran on
  cached `MD-` key). Whether *first-ever* pairing works offline depends on whether
  `BOOTSTRAP`-identity DTLS suffices before key sync — still UNKNOWN (needs factory-reset test).
- Android bonding is **CoAP-triggered, not timer-triggered**: `PUT bond/control` (option
  27=6, 2-byte payload) precedes `createBond()` by <1s; BOND_BONDED ~13s later after user
  confirmation. VERIFIED.

---

# R3 Addendum — Protocol Semantics Decoded from Source + API-Layer Hook (2025-11-10)

## R3.1 `bond/control` decoded — VERIFIED

`com/fitbit/goldengate/bond/CoapBondControlResource.java` + `BondControlRequestBuilder.java`:
- `PUT bond/control`, body = protobuf `BondControl.Control{ operationTimeout: int32 }`
- `enable(address, timeout)` validates **0 < timeout ≤ 255** and sends `operationTimeout=timeout`;
  `disable(address)` sends `operationTimeout=0`
- `BondCommandsHandler.create()` flow (`bond/BondCommandsHandler.java`):
  1. `peripheralBondStatusChecker` — skip if already bonded
  2. `bleBondTimeout().a(address)` — **per-device bond timeout from
     `BondDeviceTimeoutProviderEntryPoint`** (server/config-driven, not hardcoded)
  3. `bondControlResource.enable(addr, timeout)` → `PUT bond/control {operationTimeout:N}`
  4. `PeripheralBondCreator` → Android `BluetoothDevice.createBond()`
- Observed wire values: 2-byte payload = protobuf `08 06` → `operationTimeout=6`;
  CoAP option 27 (uint) = 6 (likely Block1 or a custom option echoing the timeout —
  exact option semantics UNKNOWN, value consistent with timeout).

## R3.2 `pair/display` decoded — VERIFIED

`commands/PairCommandsHandler.java` + `PairDisplayRequestBuilder.java` + `PairCommandsHandlerKt.java`:
- `PUT pair/display`, body = protobuf `PairDisplay.Display{ command: enum }`
- Commands: `SHOW_CODE` (show pairing code on tracker display) and `CLEAR_CODE`
- The two observed PUTs (17:41:46, 17:41:54, ~8s apart, 2-byte payloads) map to
  **SHOW_CODE then CLEAR_CODE** — consistent with displaying a pairing code during setup.
- Errors surface as `DisplayPairCodeException` / `ClearPairCodeException`.

## R3.3 `sync/dump?t=pair` decoded — VERIFIED

`GoldenGateCommandHandler.getPairDump()` → `DumpCommandsHandler.getPairDump()` —
the `t=pair` query selects the **pairing dump** variant (vs. normal sync dump).

## R3.4 `md/3d02` decoded — VERIFIED (replaces R1/R2 INFERENCE)

`GoldenGateCommandHandler.registerResourceHandlers()` line ~285:
`"md/" + Integer.toHexString(15618)` = **`md/3d02`** → `appLifecycleResourceHandler`
(an `UnsolicitedDataResourceHandler`).
- `md/<hex>` is Fitbit's **mobile-data mailbox**: phone POSTs small protobuf blobs
  to channel IDs; tracker consumes them.
- `md/3d02` (15618) = **app lifecycle events** channel — the 32-byte POSTs at session
  start are app-state notifications (foreground/background etc.), NOT key material.
- Sibling: `md/1802` (6146) = `interactiveMessagesResourceHandler`;
  `nfc/command` for ID 330240 (`CoapRequestUtils.java:17`).

## R3.5 Backend API client identified — VERIFIED

- Mobile-data key sync: `defpackage/pdk.java` `d(skx, deviceId)` →
  `bjbv.t("user/-/devices/device/" + id, "keys", JSONObject)` →
  `data.attributes.{primaryKey,secondaryKey}` each `{key: base64, keyId: long}`
  → AES `SecretKeySpec` → **AndroidKeyStore** under `String.valueOf(keyId)`.
- Transport: `defpackage/bjbv.java` → `defpackage/sxc.java` `a()` builds URL as
  `FitbitHttpConfig.getServerConfig().getApiUri()` + path + `.json` + query.
- **apiUri = `https://android-cdn-api.fitbit.com/1`** (captured live via Frida hook).
- Separate Retrofit client `com/fitbit/bowie/network/BowieApi.java` exists for
  scale-device endpoints (`.../keys.json`, `checkfwup.json`) — likely not the
  Inspire 3 path.
- R3 instrumentation: Frida hook on `sxc.a()` logs method+URL path only (no bodies/
  tokens); `pdk.d()` entry/exit timestamps key-sync events. Hook live on PID 10268.

## R3.6 HTTPS capture status — PARTIALLY VERIFIED

Instrumentation live on PID 10268 (Frida 16.7.19, attach mode):
- `sxc.a()` (httpcore JSON client executor) — logs method+URL for the
  mobile-data/bowie API family; apiUri confirmed `https://android-cdn-api.fitbit.com/1`
- `pdk.d()` — timestamps `SyncMobileDataKeysOperation` key fetches
- `org.chromium.net.impl.CronetUrlRequest.start()` via the **GMS classloader**
  (engine classes live outside the app dex — `cbcw`/`cbec` names collide with
  unrelated app classes; the real impl is `org.chromium.net.impl.CronetUrlRequest`)

No HTTPS requests were generated during the capture window — the app was foregrounded
but idle (no sync triggered). URL-level pairing-window correlation remains pending a
user-driven sync (pull-to-refresh) or fresh-pairing capture with these hooks attached.

## R3.7 HTTPS capture — BREAKTHROUGH (2025-11-10 21:37 UTC)

Hook point that worked: `org.chromium.net.impl.CronetUrlRequestContext.
newBidirectionalStreamBuilder(String url, Callback, Executor)` and
`newUrlRequestBuilder(...)` — inside the **GMS Cronet classloader** (app dex does not
contain the impl; `cbcw`/`cbec` decompiled names collide with unrelated app classes).

**Captured live during a normal sync:**

```
POST https://fitbit-pa.googleapis.com:443/
  google.internal.fitbit.api.differentialdownload.v4.DifferentialDownloadServiceV4/
  ListDataChanges        (×2 — gRPC over HTTP/2 via Cronet BidirectionalStream)
```

### Architectural conclusions (VERIFIED)

1. **Fitbit's primary app↔backend API is gRPC**, not REST/JSON: service paths of the
   form `google.internal.fitbit.api.<domain>.v<N>.<Service>/<Method>` on host
   `fitbit-pa.googleapis.com` (Google API infrastructure — Fitbit runs on GCP).
2. Transport = **Cronet BidirectionalStream** (HTTP/2 streaming), in-process via the
   GMS Cronet provider — explains why OkHttp/Retrofit hooks saw nothing and why
   `cr_CronetUrlRequestContext` logcat spam appears under the app PID.
3. **Two API families coexist**:
   - gRPC `fitbit-pa.googleapis.com` — account/sync/differential-download traffic
   - REST JSON `android-cdn-api.fitbit.com/1` — mobile-data/bowie client (`sxc`/`bjbv`),
     including `user/-/devices/device/{id}/keys` (DTLS key provisioning)
4. Sync observed: `DifferentialDownloadServiceV4/ListDataChanges` — the app pulls
   device data changes over gRPC; payloads are protobuf (not captured — metadata only).
5. No device-registration or key-fetch calls observed during a routine sync — those
   are event-driven (pairing, key rotation, `okk` sync op), consistent with lazy
   provisioning model.

### Still UNKNOWN

- Exact gRPC service/method used during pairing for device registration
  (needs capture during fresh pairing with this hook armed)
- Whether `keys` REST call fires during first-ever pairing or only on rotation
- `md/3d02` protobuf field semantics (app-lifecycle event types)

---

# R4 Addendum — FACTORY-FRESH Pairing Capture (2025-11-11 16:15 UTC)

Tracker factory-reset, re-paired in official app. Captures: `/tmp/gg_r3.txt`
(GG verbose), `/tmp/full_r3.txt`, `/g/tmp/r3_api_capture.log` (Cronet URLs).
BLE via Bumble bridge → real Intel adapter (working config:
`bumble-hci-bridge android-netsim:_:8877,mode=controller usb:8087:0aa7`,
emulator `-packet-streamer-endpoint localhost:8877`).

## R4.1 Pairing CoAP sequence (VERIFIED, factory-fresh)

```
16:15:30.960  StackBuilder: stack is secure, 169.254.0.2↔.3
16:15:31.680  DTLS ResolvePsk: identity size=20 → ResolveKey returned 0 (SUCCESS)
16:15:31.705  DTLS handshake completed, TLS-PSK-WITH-AES-128-CCM
16:15:31.743  PUT pair/display (opt27=6, 2B protobuf) → 2.04   [SHOW_CODE]
16:15:31.8-32  POST events(6B); GET sync/config → 2.04/2.05(9B)
16:15:32.7-33  POST md/3d02 ×2 (32B app-lifecycle)
16:15:38.384  GET sync/dump?t=pair → blockwise 165B + multi-1024B blocks
16:15:41.769  PUT pair/display (opt27=6, 2B) → 2.04           [CLEAR_CODE]
16:15:41.8+   GET sync/dump (untagged) → blockwise stream
16:15:53.199  PUT bond/control (opt27=6, 2B {operationTimeout}) → CON
16:15:53.9    Android BOND_BONDING → 16:16:03.8 BOND_BONDED (~10s)
16:16:04+     liveactivity ~1Hz steady state
```

## R4.2 Critical findings

1. **DTLS-PSK succeeded on a factory-reset tracker** — `MD-` identity (size=20)
   resolved from the PHONE's cached AndroidKeyStore key. The tracker accepted the
   existing credential after factory reset → **PSK is not invalidated by tracker
   reset** (device-unique secret likely survives reset, or key is derived from
   factory-provisioned material). VERIFIED behavior; mechanism INFERRED.
2. **`pdk.d` / key-sync NEVER fired during pairing** — zero `[KEYS]`/`[API]` hits.
   No `keys.json` REST call, no `BOOTSTRAP`-identity fallback observed. The phone's
   previously-provisioned keys sufficed for the entire pairing. VERIFIED.
3. **No `pair/attestation`, `pair/registration`, `pair/affiliation` CoAP paths** —
   grep across full GG log: zero matches for attestation/registration/cert.
   Device linking is NOT a CoAP exchange; it happens at the account/backend layer.
   VERIFIED for this flow.
4. **CoAP option 27 (uint)=6 appears on BOTH `pair/display` and `bond/control`** —
   it is a generic request option, not bond-specific. Likely a session/priority or
   custom Fitbit option; exact semantics UNKNOWN.
5. **Backend traffic during pairing window** (from Cronet URL hooks, armed too
   late for the first ~30s but covering most of it):
   `GaiaToFitbitAuthProxyService/HTTPRequest` ×16,
   `PremiumServiceV4/DetermineUpsell` ×6,
   `GoalsServiceV4/ListGoalRevisions`, `FamilyServiceV4/GetGoogleFamilyForUser`,
   `CapabilitiesServiceV4/CheckCapabilities`,
   `DifferentialDownloadServiceV4/ListDataChanges`.
   No device-registration-specific gRPC method observed at URL level — registration
   semantics likely ride inside auth-proxy/differential-download payloads or a
   service not yet identified. PARTIALLY VERIFIED.
6. Pairing sequence shape is **identical to account-repair** (R2) — same endpoints,
   same ordering, same payload sizes. The only difference: this run had a
   factory-reset tracker and still completed with cached phone-side keys.

## R4.3 Revised architecture conclusions

- **First pairing does NOT require inline backend key provisioning** — as long as
  the phone already holds `MD-` keys for that device/account, the full local
  pairing (DTLS→CoAP→bond) completes with zero backend dependency during the
  GoldenGate session itself.
- Whether a *never-before-seen* device (no cached keys anywhere) can pair is still
  UNKNOWN — this test reused the phone's existing key material. A truly clean test
  would require signing into a fresh Fitbit account or wiping app data.
- Backend role confirmed as **account-layer device linking + key lifecycle
  management**, executed via gRPC (`fitbit-pa.googleapis.com`) and the auth-proxy
  shim — orthogonal to the local GoldenGate session bootstrap.
- Android bonding remains CoAP-triggered (`bond/control` → `createBond()`),
  ~22s after stack build this run.
