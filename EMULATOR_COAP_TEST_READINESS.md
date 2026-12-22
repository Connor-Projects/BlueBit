# BlueBit Phase 12 — Emulator CoAP Integration Test Readiness

**Date:** 2026-12-21  
**Scope:** Emulator-only synthetic inbound CoAP test using the shipped `libxp.so` and production BlueBit CoAP bindings. No physical Inspire 3 was connected or modified. No pairing, authentication, DTLS, GATT ownership, or device-operation code was changed. No commit or push was made.

## 1. Readiness Verdict

**READY for an emulator-only synthetic inbound CoAP integration test with test-only binding shims.**

- The shipped ARM64 `libxp.so` loads and runs inside the Android emulator through the system ARM native bridge (`libndk_translation.so`).
- The actual native CoAP parser/endpoint dispatch path can be exercised end-to-end: synthetic request bytes → `GG_CoapEndpoint_PutData` → `GG_CoapEndpoint_OnRequest` → JNI `ResourceHandlerInvoker.invoke` → Kotlin test handler → native ACK response.
- **NOT READY as a production resource-handler implementation.** Production BlueBit still lacks the server-side binding classes, public handler registration/lifecycle API, duplicate guard, safe exception handling, and safe attached-endpoint close behavior. These gaps are isolated and documented; the integration test proves native feasibility, not production readiness or physical Inspire 3 compatibility.

## 2. Emulator and Native Environment

| Item | Verified value |
|---|---|
| Emulator serial | `emulator-5554` |
| AVD | `Pixel_10_Pro_XL` |
| System image | `system-images;android-37.0;google_apis_playstore_ps16k;x86_64` |
| CPU ABI list | `x86_64,arm64-v8a` |
| Native bridge | `ro.dalvik.vm.native.bridge=libndk_translation.so` |
| App package | `bluebit.app` |
| Test APK package | `bluebit.app.test` |
| Install ABI selection | `adb install -r --abi arm64-v8a ...` |
| Installed `primaryCpuAbi` | `arm64-v8a` (verified via `dumpsys package bluebit.app`) |
| Installed `libxp.so` | `/data/app/.../bluebit.app-.../lib/arm64/libxp.so`, 426,528 bytes |
| `libxp.so` SHA-256 | `e7314a58127c1da8fec7d586f46e0f293d5ff5faff85038149bbf7f780528620` |
| Native load proof | `nativeloader: Load .../lib/arm64/libxp.so using class loader ... caller=...bluebit.app.test...`: `ok` |
| Java VM version observed by test | `2.1.0` |
| GoldenGate version observed via JNI | `0.1.0-0-` |

**ABI note:** A default install on this x86_64 AVD selects `primaryCpuAbi=x86_64` and extracts only x86_64 native libraries. Because BlueBit bundles `libxp.so` only under `arm64-v8a`, the default install does not install `libxp.so` into the app's native library directory. Installing with `--abi arm64-v8a` forces `primaryCpuAbi=arm64-v8a` and extracts the ARM64 `libxp.so`; the emulator runs it through `libndk_translation.so`. This ABI-selection step is required for emulator readiness.

## 3. Test-Only Harness and Isolation

No production Kotlin/native source files were modified. The only build configuration change is the test instrumentation runner name in `BlueBitApp/app/build.gradle.kts`:

```kotlin
testInstrumentationRunner = "bluebit.coaptest.CoapIntegrationRunner"
```

All test implementation is isolated under `BlueBitApp/app/src/androidInstrumentedTest/kotlin/`:

| File | Purpose |
|---|---|
| `bluebit/coaptest/CoapIntegrationRunner.kt` | Test-only `android.app.Instrumentation` runner. No JUnit/androidx.test dependencies were added. Modes: `full` (safe 13-case suite), `exception-raw` (raw handler-exception failure reproduction), `close-unsafe` (production close-without-detach failure reproduction). |
| `bluebit/coaptest/IntegrationResourceHandler.kt` | Kotlin test-only handler implementing `EmulatorResourceHandler`. Records method, URI path, payload bytes, option count, callback thread id/name, and main-thread flag. Returns deterministic 2.04 Changed for POST and 4.05 Method Not Allowed for GET/PUT/DELETE. Can throw on demand for the exception negative test. Does not interpret or process payload bytes. |
| `com/fitbit/goldengate/bindings/coap/handler/TestResourceHandlerInvoker.kt` | Provides the exact native-required `ResourceHandlerInvoker` FQCN and descriptors, the test handler interface, and `EmulatorInvokerConfig`. Safe suite catches handler exceptions and returns 5.00; `exception-raw` disables the catch to observe native behavior. |
| `com/fitbit/goldengate/bindings/coap/data/TestServerMessages.kt` | Provides missing test-only `RawRequestMessage`, `OutgoingResponse`, and `OutgoingResponseBuilder` classes with the getters/constructors native JNI looks up. |

Production classes used by the harness:

- `CoapEndpoint` — real production native endpoint. Because `addResourceHandler`/`removeResourceHandler`/`asDataSource`/`asDataSink` are `private external` in production (`CoapEndpoint.kt:54,55,56,61`), the harness invokes them by reflection. No production public API was added.
- `DataSinkDataSource` — test-only wrapper linking two real `CoapEndpoint`s via their native `GG_DataSource`/`GG_DataSink` pointers.
- `RxSource` / `TxSink` — production IO bindings used by the raw-wire test to inject an exact captured CoAP frame and capture the native response frame without BLE/DTLS.
- `GoldenGate.init()` — real native module/logger/RunLoop initialization; no native mocks.

### Native dispatch path exercised

Client-endpoint path:

```text
client CoapEndpoint.sendRequest()
  -> native client request encoding
  -> server CoapEndpoint native GG_DataSink PutData
  -> GG_CoapEndpoint_PutData -> GG_CoapEndpoint_OnRequest
  -> native handler lookup/filter chain
  -> JNI FindClass ResourceHandlerInvoker; NewObject(handler)
  -> ResourceHandlerInvoker.invoke(RawRequestMessage)
  -> Kotlin IntegrationResourceHandler
  -> OutgoingResponse -> native ACK response -> client IncomingResponse
```

Raw-wire path (valid captured frame and malformed datagrams):

```text
RxSource.receiveData(bytes)
  -> native RxSource -> server CoapEndpoint GG_DataSink
  -> GG_CoapEndpoint_PutData -> GG_CoapEndpoint_OnRequest (valid frame)
  -> JNI ResourceHandlerInvoker -> Kotlin handler
  -> native response written to TxSink callback (captured frame)
```

## 4. Binding Contract Verification

Verified against the shipped stripped `libxp.so` (not only the adjacent source checkout):

- Exported JNI symbols include `Java_com_fitbit_goldengate_bindings_coap_CoapEndpoint_addResourceHandler` and `..._removeResourceHandler`.
- Native strings/descriptors require:
  - `com.fitbit.goldengate.bindings.coap.handler.ResourceHandlerInvoker`
  - constructor `(Lcom/fitbit/goldengate/bindings/coap/handler/ResourceHandler;)V`
  - `invoke(Lcom/fitbit/goldengate/bindings/coap/data/RawRequestMessage;)Lcom/fitbit/goldengate/bindings/coap/data/OutgoingResponse;`
  - `RawRequestMessage` class in `com.fitbit.goldengate.bindings.coap.data`
  - `OutgoingResponse` class/interface and `getAutogenerateBlockwiseConfig()Z`, `getBody()`, `getOptions()`, `getResponseCode()` getters.
- Class-loader visibility was proven by execution: the native GG Loop thread successfully found and instantiated the test-only `ResourceHandlerInvoker` from the instrumentation test APK; the Kotlin handler callback fired.
- Handler registration returned `AddResourceHandlerResult(resultCode=0, handlerNativeReference!=0)`. Unregistration returned `0` and subsequent requests returned native 4.04.

**Binary/source discrepancy note:** The shipped `libxp.so` returns `NativeReferenceCreationResult` objects from `CoapEndpoint_create`, `CoapGroupRequestFilter_create`, `RxSource_create`, and `TxSink_create` (matching BlueBit Kotlin declarations). The adjacent `G:/Dev/fitbit-air-notification-bridge` source checkout inspected earlier returns raw `jlong`/void for several of these functions. Treat the shipped binary plus BlueBit Kotlin declarations as authoritative; do not copy adjacent JNI signatures blindly.

## 5. Production Gaps Required Before Real Handler Work

These are not fixed by this test (test-only isolation restriction). See `EMULATOR_COAP_FAILURES.md` for observed failures.

| Gap | Evidence | Impact |
|---|---|---|
| Production `ResourceHandler` is empty | `coap/handler/ResourceHandler.kt:3` | No production handler contract; test-only `EmulatorResourceHandler` proves dispatch only. |
| Missing server bindings | BlueBit lacks `ResourceHandlerInvoker`, `RawRequestMessage`, `OutgoingResponse`, `OutgoingResponseBuilder`, `IncomingRequest` | Native inbound request dispatch cannot call a Kotlin handler without test-only classes. |
| Registration/removal private | `CoapEndpoint.kt:54,61`; no public API or `resourceHandlerMap` | Production cannot register handlers without adding a public lifecycle API and duplicate-path guard. |
| Duplicate registration accepted natively | `repeated_registration` test: second native add returned `resultCode=0` | Current reflection path bypasses upstream duplicate guard; production needs map/lifecycle guard. |
| Handler exception path unsafe | `exception-raw` mode aborts process with JNI fatal null-object error | Production `ResourceHandlerInvoker` must catch handler failures and return a safe response, or native must null-check. Test-only safe wrapper catches; see failures. |
| Attached endpoint close is unsafe | `CoapEndpoint.close()` (`CoapEndpoint.kt:135-144`) destroys without calling `detach()` | Closing attached endpoints aborts in `GG_GenericInterfaceTrapHandler`; harness explicitly calls `client.detach()` before close. |
| Group filter enum/init mismatch | BlueBit `CoapGroupRequestFilterMode.kt:3-7` = `NONE(0)`, `GROUP_1(1)`, `ALL(2)`; `CoapGroupRequestFilter.kt:24` sets `NONE`; upstream enum is `GROUP_0..GROUP_4`, initialized to `GROUP_1` | Current test passes because native filter group 0 passes all requests; future production group semantics must be reconciled. |
| Rx/Observable contract mismatch | BlueBit `IncomingBody.asData(): ByteArray` (`IncomingBody.kt:3-5`); upstream uses RxJava2 `Single<Data>`; BlueBit androidMain has RxJava3 | Test-only invoker bypasses upstream `IncomingRequest`/`Single` contract; production integration needs an explicit compatibility choice. |

## 6. Commands

Build app and test APK:

```bash
cd BlueBitApp
./gradlew.bat :app:assembleDebug :app:assembleDebugAndroidTest --console=plain
```

Install with forced ARM64 ABI selection and run the safe suite:

```bash
adb="$LOCALAPPDATA/Android/Sdk/platform-tools/adb.exe"
"$adb" install -r --abi arm64-v8a app/build/outputs/apk/debug/app-debug.apk
"$adb" install -r --abi arm64-v8a app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
"$adb" shell am instrument -w -e mode full bluebit.app.test/bluebit.coaptest.CoapIntegrationRunner
```

Failure reproduction modes (each intentionally crashes the app process; run separately):

```bash
"$adb" shell am instrument -w -e mode exception-raw bluebit.app.test/bluebit.coaptest.CoapIntegrationRunner
"$adb" shell am instrument -w -e mode close-unsafe bluebit.app.test/bluebit.coaptest.CoapIntegrationRunner
```

## 7. Readiness Checklist

- [x] Emulator booted and ARM64 native bridge available.
- [x] App installed with `primaryCpuAbi=arm64-v8a`; `libxp.so` extracted and loaded.
- [x] `GoldenGate.init()` succeeds; native RunLoop starts.
- [x] Two real `CoapEndpoint`s created and linked via native pointers.
- [x] Native `addResourceHandler` / `removeResourceHandler` invoked through production bindings (reflection).
- [x] Native inbound dispatch reaches Kotlin handler through exact JNI contract.
- [x] Synthetic POST `/events` payload preserved; deterministic 2.04 response observed.
- [x] Raw captured frame injection (`RxSource`) and native response capture (`TxSink`) work.
- [x] Malformed datagrams dropped without crash and without RST/response.
- [x] Safe exception wrapper and explicit detach+close lifecycle verified in isolation.
- [ ] Production `ResourceHandler`/server bindings implemented.
- [ ] Production public handler lifecycle API, duplicate guard, and close/detach safety implemented.
- [ ] Physical Inspire 3 validation (out of scope; not claimed).

**Bottom line:** Emulator test readiness is **confirmed** for synthetic native dispatch testing. Production readiness is **not** confirmed.
