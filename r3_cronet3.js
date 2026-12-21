Java.perform(function () {
    function safeUrl(u) {
        try {
            var s = String(u);
            var q = s.indexOf('?'); if (q >= 0) s = s.substring(0, q);
            var h = s.indexOf('#'); if (h >= 0) s = s.substring(0, h);
            return s;
        } catch (e) { return '<unprintable>'; }
    }
    function hook(Cls, tag) {
        try {
            var C = Java.use(Cls);
            C.newUrlRequestBuilder.overload('java.lang.String', 'org.chromium.net.UrlRequest$Callback', 'java.util.concurrent.Executor').implementation = function (u, cb, ex) {
                send('[CRONET-' + tag + '] ' + new Date().toISOString() + ' ' + safeUrl(u));
                return this.newUrlRequestBuilder(u, cb, ex);
            };
            send('[R3] ' + Cls + ' hooked');
        } catch (e) { send('[R3] ' + Cls + ' failed: ' + e); }
    }
    hook('org.chromium.net.CronetEngine', 'BASE');
    hook('org.chromium.net.ExperimentalCronetEngine', 'EXP');
});
