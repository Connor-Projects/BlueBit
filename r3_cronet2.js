Java.perform(function () {
    function safeUrl(u) {
        try {
            var s = String(u);
            var q = s.indexOf('?'); if (q >= 0) s = s.substring(0, q);
            var h = s.indexOf('#'); if (h >= 0) s = s.substring(0, h);
            return s;
        } catch (e) { return '<unprintable>'; }
    }
    try {
        var CE = Java.use('org.chromium.net.CronetEngine');
        CE.newUrlRequestBuilder.overload('java.lang.String', 'org.chromium.net.UrlRequest$Callback', 'java.util.concurrent.Executor').implementation = function (u, cb, ex) {
            send('[CRONET] ' + new Date().toISOString() + ' ' + safeUrl(u));
            return this.newUrlRequestBuilder(u, cb, ex);
        };
        send('[R3] CronetEngine.newUrlRequestBuilder hooked');
    } catch (e) { send('[R3] cronet2 hook failed: ' + e); }
});
