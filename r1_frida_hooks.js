// R1 instrumentation v2 — official Fitbit app, read-only observation.
// frida 16.x (Java bridge). Retries hooks until classes load (multidex/lazy).
// NEVER logs: key bytes, tokens, Authorization headers, bodies.

function ts() { return new Date().toISOString().slice(11, 23); }
function log(tag, msg) { console.log(ts() + " [" + tag + "] " + msg); }

var COAP_DATA = "com.fitbit.goldengate.bindings.coap.data.";
var COAP = "com.fitbit.goldengate.bindings.coap.";

function attempt(name, fn) {
    try { fn(); log("HOOK", name + " ok"); return true; }
    catch (e) { log("HOOK-FAIL", name + " " + ("" + e).slice(0, 120)); return false; }
}

// Retry wrapper: try now, then every 2s until success (max 90 tries)
function untilLoaded(name, fn) {
    var tries = 0;
    function tick() {
        if (attempt(name, fn)) return;
        if (++tries < 90) setTimeout(tick, 2000);
    }
    tick();
}

Java.perform(function () {

// ---- 1. Outgoing CoAP requests (phone -> tracker) ----
untilLoaded("OutgoingRequestBuilder", function () {
    var ORB = Java.use(COAP_DATA + "OutgoingRequestBuilder");
    ORB.$init.overload("java.lang.String", COAP_DATA + "Method").implementation = function (path, method) {
        log("COAP-OUT", method.toString() + " " + path);
        return this.$init(path, method);
    };
});

// ---- 2. Incoming CoAP requests (tracker -> phone) ----
// NOTE: hooking CoapEndpoint.addResourceHandler itself crashes ART during GG init
// (SIGSEGV in JNI trampoline). Instead, periodically scan loaded classes for
// *Handler*/*Resource* classes and hook their onGet/onPost/onPut/onDelete.
var hookedClasses = {};
function pathForClass(clsName) { return clsName; }
function hookHandlerClass(clsName) {
    if (hookedClasses[clsName]) return;
    hookedClasses[clsName] = true;
    try {
        var cls = Java.use(clsName);
        var hooked = 0;
        ["onGet", "onPost", "onPut", "onDelete"].forEach(function (m) {
            try {
                cls[m].overloads.forEach(function (ov) {
                    if (ov.argumentTypes.length !== 2) return;
                    hooked++;
                    ov.implementation = function (req, respBuilder) {
                        log("COAP-IN", m.toUpperCase().replace("ON", "") + " " +
                            this.getClass().getName());
                        return ov.call(this, req, respBuilder);
                    };
                });
            } catch (e2) {}
        });
        if (hooked > 0) log("HOOK", "handlerClass " + clsName + " (" + hooked + " methods)");
    } catch (e) { /* not a handler / not loadable */ }
}
function scanHandlers() {
    try {
        var classes = Java.enumerateLoadedClassesSync();
        classes.forEach(function (c) {
            if (c.indexOf("com.fitbit") === 0 &&
                (c.indexOf("Handler") >= 0 || c.indexOf("Resource") >= 0)) {
                hookHandlerClass(c);
            }
        });
    } catch (e) {}
    setTimeout(scanHandlers, 4000);
}
setTimeout(scanHandlers, 8000);

// ---- 3. DTLS status (ints only — byte[] may carry key material) ----
untilLoaded("Stack.onDtlsStatusChange", function () {
    var Stack = Java.use("com.fitbit.goldengate.bindings.stack.Stack");
    Stack.onDtlsStatusChange.overload("int", "int", "[B").implementation = function (a, b, bytes) {
        log("DTLS-STATUS", "arg1=" + a + " arg2=" + b + " bytesLen=" + (bytes ? bytes.length : 0));
        return this.onDtlsStatusChange(a, b, bytes);
    };
});

// ---- 4. DTLS PSK resolution chain (identity + hit/miss only; NEVER key bytes) ----
untilLoaded("TlsKeyResolver.resolve", function () {
    var TKR = Java.use("com.fitbit.goldengate.bindings.dtls.TlsKeyResolver");
    TKR.resolve.overloads.forEach(function (ov) {
        if (ov.argumentTypes.length !== 2) return;
        ov.implementation = function (nodeKey, identity) {
            var idStr = "";
            try {
                var sb = [];
                for (var i = 0; i < identity.length; i++) sb.push(String.fromCharCode(identity[i] & 0xff));
                idStr = sb.join("");
            } catch (e) {}
            var res = ov.call(this, nodeKey, identity);
            log("DTLS-PSK", "identity=" + idStr + " nodeKey=" + nodeKey.getClass().getName() +
                " resolver=" + this.getClass().getName() + " result=" + (res === null ? "NULL" : "len=" + res.length));
            return res;
        };
    });
});

// ---- 5. HTTPS metadata ----
// 5a. Platform OkHttp (com.android.okhttp) used by Retrofit — via HttpEngine
untilLoaded("HttpEngine.sendRequest", function () {
    var HE = Java.use("com.android.okhttp.internal.http.HttpEngine");
    HE.sendRequest.overloads.forEach(function (ov) {
        ov.implementation = function () {
            try {
                var req = this.request.value;
                var url = req.url();
                log("HTTPS-OKHTTP", req.method() + " " + url.host() + url.encodedPath());
            } catch (e) { log("HTTPS-OKHTTP", "err " + ("" + e).slice(0, 80)); }
            return ov.apply(this, arguments);
        };
    });
});

// 5b. Cronet (GMS-bundled, in-process)
untilLoaded("CronetUrlRequest.start", function () {
    var CR = Java.use("android.net.connectivity.org.chromium.net.impl.CronetUrlRequest");
    CR.start.implementation = function () {
        try {
            var u = "";
            try { u = this.getUrl(); } catch (e) {
                try { u = this.mUrl.value; } catch (e2) {}
            }
            if (u) {
                var p = u.indexOf("://");
                var rest = p >= 0 ? u.substring(p + 3) : u;
                var slash = rest.indexOf("/");
                log("HTTPS-CRONET", (slash >= 0 ? rest.substring(0, slash) : rest) + (slash >= 0 ? rest.substring(slash).split("?")[0] : ""));
            } else { log("HTTPS-CRONET", "start (url n/a)"); }
        } catch (e) { log("HTTPS-CRONET", "err " + e); }
        return this.start();
    };
});

// ---- 6. GG stack lifecycle markers ----
untilLoaded("Stack.create", function () {
    var GStack = Java.use("com.fitbit.goldengate.bindings.stack.Stack");
    GStack.create.overloads.forEach(function (ov) {
        ov.implementation = function () {
            log("GG-STACK", "Stack.create args=" + ov.argumentTypes.map(function(t){return t.className}).join(","));
            return ov.apply(this, arguments);
        };
    });
});

log("READY", "R1 instrumentation loaded");
});
