// R3c: Cronet URL capture — log scheme://host/path only (strip query/fragment)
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
        var B = Java.use('org.chromium.net.UrlRequest$Builder');
        B.url.overload('java.lang.String').implementation = function (u) {
            send('[CRONET] ' + new Date().toISOString() + ' ' + safeUrl(u));
            return this.url(u);
        };
        try {
            B.url.overload('java.net.URL').implementation = function (u) {
                send('[CRONET] ' + new Date().toISOString() + ' ' + safeUrl(u));
                return this.url(u);
            };
        } catch (e2) { send('[CRONET] url(URL) overload absent'); }
        send('[R3] cronet UrlRequest.Builder.url hooked');
    } catch (e) { send('[R3] cronet url hook failed: ' + e); }
});
