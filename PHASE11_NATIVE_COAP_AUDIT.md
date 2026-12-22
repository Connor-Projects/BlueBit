# BlueBit Phase 11 — Native CoAP Resource Handler Audit

**Date:** 2026-12-21  
**Scope:** Read-only inspection of the shipped `libxp.so`, decompiled official Fitbit bindings, and the adjacent GoldenGate bindings/native source checkout referenced by BlueBit reports. No production Kotlin or native code was modified.

## Provenance and Source Inventory

- **BlueBit repository native artifacts:** `libxp.so` exists only as a stripped AArch64 ELF shared object at `G:/Dev/BlueBit/libxp.so` and `G:/Dev/BlueBit/BlueBitApp/app/src/androidMain/jniLibs/arm64-v8a/libxp.so` (identical SHA-256 `e7314a58127c1da8fec7d586f46e0f293d5ff5faff85038149bbf7f780528620`; BuildID `9fb1339c485da322abc2dc5b1b6a6492`; NDK r29). BlueBit contains **no native C/C++ source, headers, or CMake/Makefile for `libxp.so`** in the repository tree; glob/find for `*.c`, `*.cc`, `*.cpp`, `*.h`, `*.hpp`, `CMakeLists.txt` under the BlueBit tree found none.
- **BlueBit native analysis report:** `Reports/inspire3-gattlink-native-analysis.md:33-45` identifies `libxp.so` as the stripped GoldenGate library and records the build path string `//third_party/goldengate/platform/android/goldengate/GoldenGateBindings:libxp.so`; lines `99-120` list JNI exports including `CoapEndpoint_addResourceHandler` and `removeResourceHandler`.
- **Reference native source located outside BlueBit:** `G:/Dev/fitbit-air-notification-bridge/platform/android/goldengate/GoldenGateBindings` (JNI C++ and Kotlin binding source) and `G:/Dev/fitbit-air-notification-bridge/xp` (GoldenGate `GG_CoapEndpoint` C implementation). This checkout is the source path referenced by BlueBit's own report `Reports/dtls/dtls_error_minus_10601_investigation.md:156-170` (`.../GoldenGateBindings/src/main/cpp/stackbuilder/jni_gg_stackbuilder.cpp`). It is **not** inside the BlueBit repository.
- **Decompiled official Fitbit app source (in workspace):** `Decoded/Fitbit-base/sources/com/fitbit/goldengate/bindings/coap/**` and `Decoded/Fitbit-base/sources/com/fitbit/goldengate/coap/**` / `commands/GoldenGateCommandHandler.java`. This provides the exact official Kotlin/Java contract and official handler registrations.
- **Source/binary correspondence:** `nm -D libxp.so` exposes `Java_com_fitbit_goldengate_bindings_coap_CoapEndpoint_addResourceHandler` (the 540-byte function at `0x263c4`) and `removeResourceHandler` (`0x26604`, 136 bytes); strings include `com/fitbit/goldengate/bindings/coap/handler/ResourceHandlerInvoker`, its constructor signature `(Lcom/fitbit/goldengate/bindings/coap/handler/ResourceHandler;)V`, and `invoke` signature `(Lcom/fitbit/goldengate/bindings/coap/data/RawRequestMessage;)Lcom/fitbit/goldengate/bindings/coap/data/OutgoingResponse;`. Disassembly of the add/remove functions and the inbound dispatch routine matches the adjacent source's class lookups, `NewGlobalRef`/`DeleteGlobalRef`, `ResourceHandlerInvoker` construction, and `invoke` call. The exact source commit used to build BlueBit's `libxp.so` is not recorded in the workspace; treat that as an unverified difference risk.

## Executive Answers (Required Questions)

| # | Question | Answer | Evidence |
|---|---|---|---|
| 1 | Is `addResourceHandler` implemented in native code? | **Yes.** The exported JNI function allocates a `RequestHandler`, stores a global ref to the Kotlin handler, registers it with the native CoAP endpoint, and returns `CoapEndpoint$AddResourceHandlerResult(resultCode, handlerNativeReference)`. | `G:/Dev/fitbit-air-notification-bridge/platform/android/goldengate/GoldenGateBindings/src/main/cpp/coap/jni_gg_coap_server.cpp:274-331`; `xp/coap/gg_coap_endpoint.c:1458-1495`; `nm -D libxp.so` symbol `Java_..._CoapEndpoint_addResourceHandler` |
| 2 | Is it currently called anywhere in BlueBit? | **No.** BlueBit only declares the private `external` method and an unused data class; no caller or `ResourceHandler` implementation exists in `BlueBitApp/app/src`. | `BlueBitApp/app/src/androidMain/kotlin/com/fitbit/goldengate/bindings/coap/CoapEndpoint.kt:33,54,61`; `handler/ResourceHandler.kt:3`; grep found no callers |
| 3 | Are inbound CoAP requests dispatched separately from responses? | **Yes.** Native `GG_CoapEndpoint_PutData` parses each datagram, checks CoAP code class: request class → `GG_CoapEndpoint_OnRequest`; otherwise → `GG_CoapEndpoint_OnResponse` (token-matched to pending client requests). | `xp/coap/gg_coap_endpoint.c:913-951` |
| 4 | Does the native stack support resource registration? | **Yes.** Path + flags + `GG_CoapRequestHandler` are appended to the endpoint handler list; path matching, method flags, filters, first-match dispatch, unregister and `GG_CoapEndpoint_Destroy` are implemented. | `xp/coap/gg_coap_endpoint.c:597-810,1430-1526,1179-1221`; `jni_gg_coap_server.cpp:37-66` |
| 5 | Does a handler receive method, URI path, payload, options and source context? | **Method, options and payload: yes. URI path: only as URI-Path options, not a dedicated field. Source context: no.** JNI builds `RawRequestMessage(Method, LinkedList<Option>, ByteArray)`; `ResourceHandlerInvoker` exposes `IncomingRequest` with `method`, `options`, `body.asData(): Single<ByteArray>`, empty `progressObserver`. `transport_metadata` is explicitly unused in the JNI request handler. | `jni_gg_coap_common.cpp:681-705,597-627`; `ResourceHandlerInvoker.kt:24-62`; `jni_gg_coap_server.cpp:125-155` (`transport_metadata` unused at `133-134`); `RawRequestMessage.kt:11-15`; `IncomingRequest.kt:11`; `IncomingBody.kt:12-20` |
| 6 | Must the handler return synchronously or asynchronously? | **Interface returns RxJava `Single<OutgoingResponse>`, but native registration does not enable async responders; `ResourceHandlerInvoker.invoke` calls `blockingGet()`**, so the native GG loop thread blocks until the Single emits. The return must complete promptly; >1 s is logged as an error by the reference binding. | `ResourceHandler.kt:51-98`; `ResourceHandlerInvoker.kt:55-62`; `jni_gg_coap_server.cpp:45-50` (`ALLOW_ALL | GROUP(group)`, no `ENABLE_ASYNC`); `gg_coap_endpoint.c:729-772` (responder only when `FLAG_ENABLE_ASYNC`) |
| 7 | How does native code represent CoAP response codes? | Kotlin `ResponseCode(responseClass: Byte, detail: Byte)`. JNI reads `getResponseClass()`/`getDetail()`, computes `class * 100 + detail`, then encodes with `GG_COAP_MESSAGE_CODE` (`(code/100)<<5 | code%100`) and creates an ACK response via `GG_CoapMessage_Create`. | `jni_gg_coap_common.cpp:733-777`; `jni_gg_coap_server.cpp:193-223`; `gg_coap.h:425-433`; `ResponseCode.kt` |
| 8 | How are handler lifetime and ownership managed? | Native allocates a `RequestHandler` via `GG_AllocateZeroMemory`, stores `env->NewGlobalRef(_handler)` in `response_handler`, registers it; `removeResourceHandler(handlerNativeReference)` unregisters and on success deletes the global ref and frees the wrapper. Kotlin `CoapEndpoint` keeps `path -> handlerNativeReference` in `resourceHandlerMap`. **Caveat:** upstream `CoapEndpoint.close()` clears the map without calling `removeResourceHandler` per path, and `GG_CoapEndpoint_Destroy` frees native handler nodes without invoking JNI cleanup; wrappers/global refs can leak if handlers are not explicitly removed before endpoint destruction. | `jni_gg_coap_server.cpp:23-30,295-330,338-355`; `CoapEndpoint.kt:51,107-150,195-197`; `gg_coap_endpoint.c:1204-1210`; `jni_gg_coap_server_block.cpp:262-266` |
| 9 | Can callbacks arrive on native worker threads? | **Yes.** `CoapEndpoint_OnRequest` uses `Loop_GetJNIEnv()`; that JNIEnv is saved by `RunLoop` startLoopJNI and used from the GG Loop thread. This is not the Android main thread. Exact OS thread name is not assigned by `RunLoop` and is UNKNOWN. | `jni_gg_loop.cpp:13-38,77-93`; `jni_gg_coap_server.cpp:148-155`; `gg_coap_endpoint.c:939-942` |
| 10 | Are JNI refs retained, released, and protected against use-after-free? | Retained: global ref to handler (`response_handler`), plus global refs for client request/listeners (`SingleCoapResponseListener`). Released: handler cleanup deletes `response_handler`; client request/listener cleanup deletes both globals; local request/response/invoker refs are deleted after dispatch. Risks: cleanup does not delete `block_source` global ref; `destroy` does not run JNI cleanup for handler wrappers; duplicate `removeResourceHandler`/double-remove safety depends on Kotlin map; source `GG_ASSERT(outgoing_response_object)` is not a graceful handler-error path (compiled binary has an `ExceptionCheck/Describe/Clear` sequence, but resulting response is UNKNOWN). | `jni_gg_coap_server.cpp:23-30,71-110,230-231,295-330,338-355`; `jni_gg_coap_server_block.cpp:262-266`; `jni_gg_coap_client.cpp:115-127,218-254,264-278`; `gg_coap_endpoint.c:1179-1221`; `gg_port.h:109-145`; `libxp.so` disassembly around dispatch function `0x2669c` (ExceptionCheck at `0x267f0-0x26820`) |

## 1. Native Source and Build Configuration

### 1.1 Build configuration

- `G:/Dev/fitbit-air-notification-bridge/platform/android/goldengate/GoldenGateBindings/CMakeLists.txt:39-44` declares shared library target **`xp`**; `:77-107` imports/links **`libgg`** and Android `log`; `:109` includes `src/main/cpp/CMakeLists.txt`.
- `src/main/cpp/CMakeLists.txt:17-43` lists the JNI sources including:
  - `coap/jni_gg_coap_setup.cpp`
  - `coap/jni_gg_coap_filters.cpp`
  - `coap/jni_gg_coap_common.cpp`
  - `coap/jni_gg_coap_client.cpp`
  - `coap/jni_gg_coap_server.cpp`
  - `coap/jni_gg_coap_server_block.cpp`
  - `coap/jni_gg_coap_client_block.cpp`
  - `jni_gg_loop.cpp`, `util/jni_gg_utils.cpp`, etc.
- The native C endpoint implementation is in `G:/Dev/fitbit-air-notification-bridge/xp/coap/gg_coap_endpoint.c`, `gg_coap_filters.c`, `gg_coap_message.c`, and headers under `xp/coap/`.
- BlueBit's shipped `libxp.so` is the stripped compiled artifact; actual BlueBit native source/headers/build files are **absent** from the BlueBit repo, so the adjacent checkout plus binary disassembly is the available native evidence. `Reports/inspire3-gattlink-native-analysis.md:33-45,120-180` documents the stripped status and `.rodata` build path.

### 1.2 Native JNI contract declarations

`GG_BINDINGS/src/main/cpp/coap/jni_gg_coap_common.h` defines required JVM class names and method signatures:

- `COAP_RESPONSE_HANDLER_CLASS_NAME` = `com/fitbit/goldengate/bindings/coap/handler/ResourceHandler` (`:31`).
- `COAP_RESPONSE_HANDLER_INVOKER_CLASS_NAME` = `com/fitbit/goldengate/bindings/coap/handler/ResourceHandlerInvoker` (`:32`).
- `COAP_RAW_REQUEST_MESSAGE_CLASS_NAME` = `com/fitbit/goldengate/bindings/coap/data/RawRequestMessage` (`:29`).
- `COAP_OUTGOING_RESPONSE_CLASS_NAME` = `com/fitbit/goldengate/bindings/coap/data/OutgoingResponse` (`:20`).
- `COAP_RESPONSE_HANDLER_INVOKER_CONSTRUCTOR_SIG` = `(Lcom/fitbit/goldengate/bindings/coap/handler/ResourceHandler;)V` (`:99`).
- `COAP_RESPONSE_HANDLER_INVOKER_INVOKE_SIG` = `(Lcom/fitbit/goldengate/bindings/coap/data/RawRequestMessage;)Lcom/fitbit/goldengate/bindings/coap/data/OutgoingResponse;` (`:100-101`).
- `COAP_RAW_REQUEST_MESSAGE_CONSTRUCTOR_SIG` = `(Lcom/fitbit/goldengate/bindings/coap/data/Method;Ljava/util/LinkedList;[B)V` (`:92-93`).
- `COAP_ADD_RESOURCE_HANDLER_RESULT_CONSTRUCTOR_SIG` = `(IJ)V` (`:102`).
- Native method descriptors in the compiled symbol/strings: `addResourceHandler(JNIEnv*, jobject, jlong, jstring, jobject, jbyte)` returns `jobject`; `removeResourceHandler(JNIEnv*, jobject, jlong)` returns `jint`.

**Important:** native code does **not** invoke `ResourceHandler.onGet/onPost/onPut/onDelete` directly. It looks up and instantiates `ResourceHandlerInvoker` via JNI and calls `invoke(RawRequestMessage)`. Therefore BlueBit must provide a class with that exact fully-qualified name and those exact constructor/invoke descriptors, not just a `ResourceHandler` implementation. BlueBit currently has **no** `ResourceHandlerInvoker` class (glob under `BlueBitApp/app/src` finds only `handler/ResourceHandler.kt`).

## 2. Native Inbound Dispatch Flow

### 2.1 JNI add/remove flow

`Java_com_fitbit_goldengate_bindings_coap_CoapEndpoint_addResourceHandler` (`jni_gg_coap_server.cpp:274-331`):

1. Asserts endpoint wrapper, path, handler, and `_group` in `0..GG_COAP_GROUP_REQUEST_FILTER_MAX_GROUP` (`4`) (`284-288`).
2. Resolves native `GG_CoapEndpoint` from the endpoint `NativeReferenceWrapper` (`290-293`).
3. Allocates `RequestHandler` with `GG_AllocateZeroMemory` (`295-302`).
4. Gets UTF path chars (`304-305`), stores `endpoint`, `path`, `response_handler = env->NewGlobalRef(_handler)`, and `request_filter_group` (`307-310`).
5. Registers via `Loop_InvokeSync(CoapEndpoint_AddResourceHandler, ...)` (`319-320`).
6. Calls `CoapEndpoint_AddResourceHandler` which invokes `GG_CoapEndpoint_RegisterRequestHandler(endpoint, path, GG_COAP_REQUEST_HANDLER_FLAGS_ALLOW_ALL | GG_COAP_REQUEST_HANDLER_FLAG_GROUP(group), handler)` (`jni_gg_coap_server.cpp:37-50`; registration implementation `gg_coap_endpoint.c:1458-1495`).
7. Releases UTF path chars (`322`); on failure calls `CoapEndpoint_ResourceHandler_Cleanup` (`323-325`) which deletes `response_handler` global ref and frees the wrapper (`23-30`).
8. Returns `AddResourceHandlerResult(resultCode, handlerNativeReference = wrapper pointer)` (`241-268,327-330`).

`removeResourceHandler` (`338-355`):

- Calls `Loop_InvokeSync(CoapEndpoint_RemoveResourceHandler, ...)`; native unregister removes the matching handler node (`gg_coap_endpoint.c:1512-1526`); only if `GG_SUCCEEDED(result)` does JNI cleanup delete the global ref/free the wrapper (`350-352`).

### 2.2 Request versus response classification

`GG_CoapEndpoint_PutData` (`gg_coap_endpoint.c:913-951`):

- Parses datagram with `GG_CoapMessage_CreateFromDatagram` (`918-921`). Invalid datagrams are logged and dropped with `return GG_SUCCESS`; comment notes no RST is sent (`921-925`).
- Checks `GG_COAP_MESSAGE_CODE_CLASS(message_code) == GG_COAP_MESSAGE_CODE_CLASS_REQUEST` (`931-933`):
  - Request → `GG_CoapEndpoint_OnRequest` (`939-942`); if it returns `false` (async not fully handled), message ownership is retained (`940-941`).
  - Otherwise → `GG_CoapEndpoint_OnResponse` (`943-946`), which matches token against pending `requests` list (`814-910`).
- Malformed datagrams therefore never reach a Kotlin handler; the endpoint drops them safely (no crash; no RST).

### 2.3 Resource lookup, method filter, and handler invocation

`GG_CoapEndpoint_OnRequest` (`gg_coap_endpoint.c:597-810`):

- Determines response metadata from socket address and uses it for the response (`603-619`); the metadata is not exposed to Kotlin.
- If no default handler exists, starts with `handler = NULL` (`621-633`), otherwise creates default node with `ALLOW_ALL` (`624-630`).
- Iterates registered handler nodes in registration order, compares URI_PATH option components segment by segment; **prefix/partial matches are allowed** and first matching handler wins (`635-685`). `GG_CoapEndpoint_RegisterRequestHandler` strips leading `/` (`1471-1474`) and copies path into native node storage (`1476-1493`).
- If handler found, maps method code to `ALLOW_*` flag and checks `handler->flags & method_flag` (`687-711`). JNI registration uses `FLAGS_ALLOW_ALL`, so all four standard methods pass at native level; unknown method code gives `method_flag = 0`, producing 4.05 during method denial (`708-710,774-777`).
- Runs registered request filters; `GG_CoapGroupRequestFilter` rejects with `GG_COAP_MESSAGE_CODE_UNAUTHORIZED` (4.01) when current group != 0 and handler lacks group flag (`gg_coap_filters.c:44-63`; flags in `gg_coap.h:411-415`). Note the header comment says "FORBIDDEN" but the implementation returns UNAUTHORIZED (4.01) — source code is authoritative.
- Creates responder only if `GG_COAP_REQUEST_HANDLER_FLAG_ENABLE_ASYNC` is set; JNI addResourceHandler does **not** set it (`jni_gg_coap_server.cpp:45-50`), so JNI handler receives `responder == NULL` (`gg_coap_endpoint.c:729-747`).
- Calls `GG_CoapRequestHandler_OnRequest`, which reaches `CoapEndpoint_OnRequest` JNI callback (`jni_gg_coap_server.cpp:125-235`).

### 2.4 JNI callback and handler invocation

`CoapEndpoint_OnRequest` (`jni_gg_coap_server.cpp:125-235`):

1. Marks `responder` and `transport_metadata` unused (`133-134`) — **source context is not passed to Kotlin**.
2. Builds `RawRequestMessage` via `CoapEndpoint_RawRequestMessage_Object_From_GG_CoapMessage` (`140-141,150-151`). That function:
   - converts CoAP method code using `Method.fromValue(B)` (`jni_gg_coap_common.cpp:479-504,681-705`);
   - builds options via `OptionsBuilder` from all options (`jni_gg_coap_common.cpp:779-898`);
   - copies payload bytes into a `jbyteArray` (`668-679,681-705`);
   - inserts them into the `RawRequestMessage` constructor `(Method, LinkedList, byte[])` (`597-627`).
3. Calls `OutgoingResponse_Object_From_Values(self->response_handler, raw_request_object)` (`152-155`), which:
   - `FindClass` for `ResourceHandlerInvoker`, `RawRequestMessage`, `OutgoingResponse` (`76-81`);
   - `GetMethodID` for `<init>` `(ResourceHandler)V` and `invoke` `(RawRequestMessage)OutgoingResponse` (`83-92`);
   - `NewObject(ResourceHandlerInvoker, response_handler)` (`94-98`);
   - `CallObjectMethod(invoke, raw_request_object)` (`99-103`);
   - deletes local class/invoker refs (`105-108`).
4. Reads `getAutogenerateBlockwiseConfig()` (`160`).
5. Response construction:
   - POST/PUT with autogenerate = true → blockwise Block1 helper (`162-174`);
   - GET with autogenerate = true → blockwise Block2 `BlockDataSource` path (`176-191`);
   - default path → reads response options, response code, payload, creates ACK `GG_CoapMessage` with the request message ID and token (`193-223`).
6. Deletes local refs to raw request and outgoing response (`230-231`), returns `GG_Result` (`234`).

### 2.5 Handler return semantics, errors, and missing handlers

- `ResourceHandler` (upstream binding) exact Kotlin contract (`GG_BINDINGS/src/main/kotlin/.../ResourceHandler.kt:51-98`):
  - `onGet(request: IncomingRequest, responseBuilder: OutgoingResponseBuilder): Single<OutgoingResponse>`
  - `onPost(...)`
  - `onPut(...)`
  - `onDelete(...)`
- `ResourceHandlerInvoker` (`ResourceHandlerInvoker.kt:24-64`):
  - constructs an `IncomingRequest` from `RawRequestMessage`: `method`, `options`, `body.asData(): Single<Data>` (returns `Single.just(rawRequestMessage.data)`), empty `progressObserver` (`32-46`);
  - dispatches on `Method` to the matching `ResourceHandler` method with a fresh `OutgoingResponseBuilder()` (`48-53`);
  - **blocks with `responseSingle.blockingGet()`** (`55-57`); logs an error if blocked > 1 s (`58-61`);
  - returns `OutgoingResponse` (`62`).
- Default response builder code is `ResponseCode.created` (2.01); `autogenerateBlockwiseConfig = false` (`OutgoingResponseBuilder.kt:9-13`). `BaseResourceHandler` returns `ResponseCode.methodNotAllowed` (4.05) for every method (`BaseResourceHandler.kt:16-36`).
- If **no handler matches** any registered path, native creates a response with `GG_COAP_MESSAGE_CODE_NOT_FOUND` (4.04) and empty body (`gg_coap_endpoint.c:781-794`). If a handler is registered with `ALLOW_ALL` (JNI always does), the native method flag check passes for GET/POST/PUT/DELETE; an unknown method code can produce 4.05 (`gg_coap_endpoint.c:687-711,774-777`).
- If a handler returns a `Single` error or throws:
  - `blockingGet()` throws in `ResourceHandlerInvoker.invoke`;
  - native source does `GG_ASSERT(outgoing_response_object)` (`jni_gg_coap_server.cpp:103,155`); `GG_ASSERT` expands to `assert(x)` where `GG_CONFIG_HAVE_ASSERT_H` is used (`xp/common/gg_port.h:143-145`), which may abort; source does not synthesize a CoAP error response;
  - the shipped `libxp.so` disassembly around the dispatch routine includes `ExceptionCheck`/`ExceptionDescribe`/`ExceptionClear` immediately after the `invoke` call (`0x267f0-0x26820`), suggesting a guards path in the compiled binary, but the exact returned CoAP code/outcome after an exception is **UNKNOWN** without runtime testing. Treat throwing/erroring handlers as unsafe.
- Duplicate path registration: upstream Kotlin `CoapEndpoint.addResourceHandler` checks `resourceHandlerMap[path]` and errors with `CoapEndpointException("Cannot register Handler for $path as it is already registered")` before calling native (`CoapEndpoint.kt:107-140`). Native `GG_CoapEndpoint_RegisterRequestHandler` itself does not reject duplicates; it appends, and first matching node wins (`gg_coap_endpoint.c:635-685`). BlueBit must reproduce the Kotlin map guard.
- Handler method argument source: `IncomingRequest` is `IncomingMessage` + `BaseRequest` (`IncomingRequest.kt:11`, `BaseRequest.kt:11-22`), exposing `method`, `options`, `body` (`IncomingBody.asData(): Single<Data>`, `IncomingBody.kt:12-20`), `progressObserver`. There is **no source socket address, DTLS identity, peer ID, or transport metadata field**. URI path is present only as `URI_PATH` `Option` entries in `options`.

## 3. Contract Required for a Kotlin Implementation

The following is the source-established JNI/application contract. Items marked **UNKNOWN** cannot be established from available source and must not be guessed.

| Requirement | Contract / evidence | BlueBit current status |
|---|---|---|
| Native JNI method `CoapEndpoint.addResourceHandler` | Private external signature `(long, String, ResourceHandler, byte): AddResourceHandlerResult`; JNI symbol returns `AddResourceHandlerResult(resultCode: Int, handlerNativeReference: Long)` (`CoapEndpoint.kt:54`; `jni_gg_coap_server.cpp:274-331`; `CoapEndpoint.kt:199-208`) | Declaration exists (`CoapEndpoint.kt:33,54`), **not public API and never called** |
| Native JNI method `removeResourceHandler` | `(long): Int`, takes handlerNativeReference; returns native `GG_Result`; JNI cleanup only on success (`CoapEndpoint.kt:61`; `jni_gg_coap_server.cpp:338-355`) | Declaration exists, never called; no map/lifecycle |
| Native-required class `ResourceHandlerInvoker` | Class name `com.fitbit.goldengate.bindings.coap.handler.ResourceHandlerInvoker`; constructor `(ResourceHandler)V`; method `invoke(RawRequestMessage)OutgoingResponse` (`jni_gg_coap_common.h:32,99-101`; `jni_gg_coap_server.cpp:71-110`) | **Missing** from BlueBit source |
| Native-required data class `RawRequestMessage` | Class name `...coap.data.RawRequestMessage`; constructor `(Method, LinkedList, byte[])V`; fields method/options/data (`jni_gg_coap_common.h:29,92-93`; `RawRequestMessage.kt:11-15`) | **Missing** from BlueBit source |
| Native-required `OutgoingResponse` | Class name `...coap.data.OutgoingResponse`; native calls `getAutogenerateBlockwiseConfig()Z`, `getBody()OutgoingBody`, `getOptions()LinkedList`, `getResponseCode()ResponseCode` (`jni_gg_coap_common.h:20,58,64; jni_gg_coap_common.cpp:900-921,733-777`) | **Missing** from BlueBit source (only `IncomingResponse`, `OutgoingRequest` exist) |
| Native-required `OutgoingResponseBuilder` / outgoing body classes | Upstream builder `responseCode(ResponseCode): OutgoingResponseBuilder`, `autogenerateBlockwiseConfig(Boolean)`, `body(ByteArray)`, `build(): OutgoingResponse`; native checks `EmptyOutgoingBody` and `BytesArrayOutgoingBody` (`OutgoingResponseBuilder.kt:9-55`; `jni_gg_coap_common.cpp:79-143`) | **Missing** from BlueBit source |
| `ResourceHandler` interface methods | `onGet`, `onPost`, `onPut`, `onDelete` each `(IncomingRequest, OutgoingResponseBuilder) -> Single<OutgoingResponse>` (upstream RxJava2 `io.reactivex.Single`) (`ResourceHandler.kt:51-98`) | BlueBit `ResourceHandler.kt:3` is empty |
| `IncomingRequest` / `IncomingBody` / `BaseRequest` | `IncomingRequest : IncomingMessage, BaseRequest`; `BaseRequest.method: Method`, `progressObserver: Observer<Int>`; `IncomingBody.asData(): Single<Data>` (`IncomingRequest.kt:11`; `BaseRequest.kt:11-22`; `IncomingBody.kt:12-20`) | `IncomingRequest` missing; BlueBit `IncomingBody.kt:3-5` returns `ByteArray`, incompatible with upstream invoker |
| `Method` mapping | `Method` values GET=1, POST=2, PUT=3, DELETE=4; native calls static `fromValue(B)`, which throws `NoSuchElementException` for unknown value (`Method.kt:13-45`; `jni_gg_coap_common.cpp:479-504`) | BlueBit `Method.kt` matches standard values but its own file should be checked for `fromValue` semantics; no server invoker |
| Response code representation | `ResponseCode(responseClass: Byte, detail: Byte)` with constants; JNI maps decimal class/detail to wire code; default builder = 2.01 created; `BaseResourceHandler` default = 4.05 methodNotAllowed (`ResponseCode.kt`; `jni_gg_coap_common.cpp:733-777`; `OutgoingResponseBuilder.kt:11`; `BaseResourceHandler.kt:30-35`) | BlueBit `ResponseCode.kt` has class/detail and constants; compatible shape, but no response builder |
| Registration lifecycle / ownership | Upstream `CoapEndpoint.resourceHandlerMap` guards duplicates and stores `handlerNativeReference`; `removeResourceHandler(path)` calls native remove and removes map entry; add failure emits error with result code, last stack event, last DTLS state (`CoapEndpoint.kt:51,107-150,200-208`); native global ref deleted on cleanup (`jni_gg_coap_server.cpp:23-30,323-325,350-352`) | BlueBit lacks map/public add/remove, and its `close()` does not unregister handlers; adding handler without explicit cleanup leaks |
| Threading | Callback runs on GG Loop thread; `Loop_GetJNIEnv` returns env saved by `RunLoop.startLoopJNI`; `ResourceHandlerInvoker` blocks the loop with `blockingGet` (`jni_gg_loop.cpp:13-38,77-93`; `ResourceHandlerInvoker.kt:55-61`) | Must not block Android main; future handler must return immediately; exact thread name UNKNOWN |
| Async responder flag | JNI addResourceHandler sets `ALLOW_ALL | GROUP(group)` only; `ENABLE_ASYNC` never set, so native has no responder for JNI handlers (`jni_gg_coap_server.cpp:45-50`; `gg_coap_endpoint.c:729-772`) | Async `OutgoingResponse` is not supported by native registration path; `Single` completion still blocks loop |
| Handler exception/error | Source `GG_ASSERT(outgoing_response_object)`; `blockingGet()` propagates; compiled binary has an `ExceptionCheck`/clear path; exact response code/error mapping is **UNKNOWN** | Future implementation must avoid throwing; define safe fallback and test on device |
| Missing-handler / method-not-allowed behavior | No matching handler → native 4.04 NOT_FOUND empty body (`gg_coap_endpoint.c:781-794`); method flag fail → 4.05 (`774-777`); `BaseResourceHandler` returns 4.05 from Kotlin for unsupported methods (`BaseResourceHandler.kt:16-36`) | BlueBit has no handler registration; inbound requests currently get native behavior only |
| Filter groups | Native enum values `GROUP_0..GROUP_4`; filter current group 0 = pass all; group 1..4 require matching handler flag (`gg_coap_filters.c:56-62`; `gg_coap.h:411-415`). Upstream `CoapGroupRequestFilter` initializes to `GROUP_1` (`CoapGroupRequestFilter.kt:27-30`); handler config default `GROUP_0` (`CoapEndpointHandlerConfiguration.kt:9`); official app registers `events` / `sync/request` with `GROUP_1`, `eventsSecure` with `GROUP_0` (`GoldenGateCommandHandler.java:357,375,394`). | BlueBit enum is `NONE(0)/GROUP_1(1)/ALL(2)` (`CoapGroupRequestFilterMode.kt:3-7`) and initializes filter to `NONE(0)` (`CoapGroupRequestFilter.kt:18-25`) — names/values differ from upstream; `ALL(2)` is not upstream group 2 semantics. Fix before any handler registration. |
| RxJava type | Upstream binding uses RxJava2 `io.reactivex.Single` / `Observer`; BlueBit androidMain has RxJava3 (`io.reactivex.rxjava3`) (`app/build.gradle.kts:45-49`; `GoldenGateBindings/build.gradle` dependencies). Native JNI only requires `ResourceHandlerInvoker` descriptors above; BlueBit can either port upstream classes with RxJava2 or adapt invoker to available types, but must not assume upstream `Single` types compile under RxJava3. | No `ResourceHandlerInvoker`; dependency decision required |

### UNKNOWN items (must not be invented)

1. Exact native behavior/response code when a Kotlin handler throws or returns a failing `Single` (source asserts; compiled disassembly has exception handling; runtime result untested).
2. Exact callback OS thread name / scheduling details beyond "GG Loop thread" (`RunLoop` thread with saved JNIEnv); whether `Libxp` version in BlueBit differs in timing from adjacent source.
3. Whether the shipped stripped `libxp.so` was built from the exact adjacent source commit (symbol/disassembly match only; no build hash source commit recorded).
4. Whether `CoapEndpoint.destroy` releases `RequestHandler` global refs in every path; source `GG_CoapEndpoint_Destroy` only frees native handler nodes, while upstream `close()` clears `resourceHandlerMap` without calling `removeResourceHandler` per entry — potential leak/cleanup gap needs confirmation.
5. Exact handling of malformed options / unknown CoAP method values across JNI (native parser drops invalid datagrams, but unknown method inside request classification is not exercised; `Method.fromValue` throws).
6. `/eventsSecure` / wrist-state / background-sync semantics on Inspire 3; only prior Fitbit Air research documents these. See §5.

## 4. Confirmed Native Capabilities and Limitations

- **Supported:** registering handlers by path with group flags; per-request dispatch on method; options/payload extraction; synchronous response return; native CoAP response creation with ACK; no-handler 4.04 and method-not-allowed 4.05; unregister by native reference; blockwise helper paths when `autogenerateBlockwiseConfig` is true.
- **Not supported by JNI contract:** application-level `ResourceHandler` callback without `ResourceHandlerInvoker`; async response handoff from JNI handler (native responder not enabled); source/peer address passed to Kotlin; direct access to a separate request/response "event" channel (dispatch is inside CoapEndpoint request handling); automatic JNI cleanup of handler on endpoint destroy (per source); native resource handler registration in BlueBit's current code (none).
- **Current BlueBit production code is still request/response-only:** no `addResourceHandler` call in `BlueBitApp/app/src`; `ResourceHandler` is empty; `CoapEndpoint` has no resource map/public registration methods; `Inspire3CoapSession.getForBootstrap` only permits GET `/sync/dump` and remains `AuthUnavailable` because `authPrerequisitesMet=false` (`Inspire3CoapSession.kt:273-281,330-349`).

## 5. Inspire 3 Evidence for Tracker-Initiated `/events`

### 5.1 Capture facts (repository)

- `prototype_analysis/PROTOCOL_PROTOTYPE_REPORT.md:4` identifies the capture as an Inspire 3 BLE → IPv4/UDP/DTLS/CoAP session; `:69` states `/events` is tracker POST/subscribe with phone `2.04 Changed`.
- `inspire3_decryption_analysis/DECRYPTION_REPORT.md:152` reports 74 valid AES-CCM/CoAP records under BOOTSTRAP; `:177-183` lists observed URI paths including `/events` once; `:204-206` defines bootstrap window frames 9-204; `:215` notes payload formats inside `/sync/dump`, `/md/3d02`, and `/events` were not yet parsed.
- `prototype_analysis/phase17/E1_E2_RESULTS.md:48-53` reports 37 transactions / 7 resources: `/events` = tracker→phone `0.02 POST`, phone `2.04 Changed`, count 1; `/md/3d02` = tracker→phone `0.02 POST`, phone `4.01 Unauthorized`, count 2. `:74-79` confirms phone-as-server view; `:93` lists exact observed paths (`/events`, `/md/3d02`, `/pair/display`, `/sync/config`, `/sync/dump`, `/sync/response`); `:107` confirms all 74 messages are in BOOTSTRAP session window.
- Frame-level: `prototype_analysis/phase17/out/e1_message_table.csv:3` frame 10 is `tracker->phone`, CON, `0.02 POST`, path `/events`, token `00003c2f`, MID `0`, payload length 6; `:4` frame 11 is phone→tracker ACK `2.04 Changed` for same token. Frames 15-18 (`:8-11`) are tracker POST `/md/3d02` (32 bytes) answered `4.01` twice.
- `prototype_analysis/offline_poc/test_offline_poc.py:43-50` supplies the full frame-10 hex `4402000000003c2fb66576656e7473ff08f4cacd9307` and asserts `POST /events`, 6-byte payload, from `sample_frame10_client.bin`.

### 5.2 Payload decode observation

The frame-10 payload after CoAP `0xFF` marker is `08 f4 ca cd 93 07`. Using the official decompiled schema `com.fitbit.goldengate.protobuf.EventSet.Set` (`Decoded/Fitbit-base/sources/com/fitbit/goldengate/protobuf/EventSet.java:67-70,183,205-212`; field 1 = repeated `int32 events`) and `Event` enum (`Decoded/Fitbit-base/sources/com/fitbit/goldengate/coap/Event.java:13-21,53-66`):

- `08` = field 1, wire type 0 (varint);
- `f4 ca cd 93 07` varint = **1,920,165,236** = `0x72736574` = ASCII `rset`;
- official `Event.RSET(1920165236)` matches exactly; official `Event.Companion.parseEvents` parses `EventSet.Set.parseFrom(...).getEventsList()` and maps to `Event.RSET`.

**Status:** this is a capture-derived wire decode using the official app schema, not a runtime BlueBit decode and not independently confirmed on a live device. The repository report's prior statement that `/events` payload semantics are not parsed remains true for the report itself; the raw capture bytes are consistent with a protobuf `EventSet` containing `RSET`. Do not generalize this to `/eventsSecure`, `BSNC`, `WRS_ON`, or `WRS_OFF` on Inspire 3.

### 5.3 What the capture proves and does not prove

**Proves:**

- The Inspire 3 sends device-initiated CoAP requests to the phone in the captured BOOTSTRAP session.
- One observed request is `POST /events` (frame 10, 6-byte payload) with an official-phone response `2.04 Changed` (frame 11).
- Two observed requests are `POST /md/3d02` (32 bytes each) rejected by the official phone with `4.01 Unauthorized`.
- The raw `/events` payload is structurally consistent with an `EventSet` containing official event ID `RSET` (`0x72736574`).

**Does not prove:**

- That BlueBit's current `libxp.so`/`CoapEndpoint`/Kotlin stack receives or dispatches `/events` (capture is from the official app session).
- That BlueBit's handler callback/thread/exception/lifecycle behavior works on Android hardware.
- That the same behavior reproduces on a physical device under BlueBit today (no such reproduction is recorded).
- That `/eventsSecure`, wrist-state (`WRS_ON`/`WRS_OFF`), `BSNC` (background sync), or any Inspire 3 event beyond this single `RSET` exchange exists or has a known format.
- That `/events` response should be `2.04` from BlueBit; observation-only behavior must not blindly imitate official app state changes without a decision.

### 5.4 Official app handler registrations (context only)

`Decoded/Fitbit-base/sources/com/fitbit/goldengate/commands/GoldenGateCommandHandler.java:283-407` shows official app registrations:

- `md/3d02` (`Integer.toHexString(15618)`), `md/1802` (`6146`), `sb/reply`, `sb/delete-records` via default config (`GROUP_0`) (`285,303,321,339`).
- `"events"` with `CoapEndpointHandlerConfiguration(CoapGroupRequestFilterMode.GROUP_1)` (`357`).
- `"sync/request"` with `GROUP_1` (`375`).
- `"eventsSecure"` with `GROUP_0` (`394`).

These are official app evidence (and show native resource registration usage), not proof of Inspire 3 `/eventsSecure` availability. The official app uses `EventResourceHandler` for both `events` and `eventsSecure`; its `Event` enum includes `RSET`, `BSNC`, `CGPS`, `PING`, `AOFL`, `WRS_ON`, `WRS_OFF`, `UNKNOWN` (`Event.java:13-21`), but no Inspire 3 capture in this repo shows those IDs beyond the decoded `RSET` frame.

## 6. Confirmed Limitations and Recommended Next Verification

1. **Native resource registration is real and supported**, but BlueBit's Kotlin binding layer is incomplete and structurally incompatible as-is (empty `ResourceHandler`, missing `ResourceHandlerInvoker` and server data classes, RxJava2/3 mismatch, filter enum mismatch, no handler map/public API).
2. **Do not call `CoapEndpoint.addResourceHandler` from current BlueBit code yet**: native would fail `FindClass(".../ResourceHandlerInvoker")`, and current `CoapEndpoint` lacks the cleanup lifecycle.
3. **Do not assume handler exceptions are safe**: source asserts on null response; compiled binary has exception-clear sequence but exact response is UNKNOWN.
4. **Missing evidence before production integration:** a passive physical-device run under BlueBit's existing single-GATT/BOOTSTRAP session confirming an inbound `/events` request reaches the Kotlin callback; a JNI/instrumented test of registration/removal and exception behavior against the shipped `libxp.so`; and explicit confirmation of response semantics.
5. **Next engineering step:** port/verify the missing server-side binding classes in a test/diagnostic-only seam (exact JNI class names/descriptors above), resolve RxJava2 vs RxJava3 adapter choice, add duplicate/lifecycle handling, then run a passive device observation before any application event decoding/response logic. See `PHASE11_DECISION_REPORT.md`.
