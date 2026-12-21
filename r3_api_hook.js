// R3: API path-level capture via sxc.a() (Fitbit httpcore request executor)
// Logs method + URL path ONLY. No bodies, headers, tokens, or credentials.
Java.perform(function () {
    var apiUri = null;
    try {
        var FitbitHttpConfig = Java.use('com.fitbit.httpcore.impl.FitbitHttpConfig');
        var cfg = FitbitHttpConfig.getServerConfig();
        apiUri = cfg.getApiUri();
        send('[R3] apiUri=' + apiUri);
    } catch (e) {
        send('[R3] apiUri lookup failed: ' + e);
    }

    try {
        var sxc = Java.use('sxc');
        sxc.a.implementation = function () {
            var method = '?', url = '?';
            try {
                var c = this.c.value;   // full URL override
                var d = this.d.value;   // path prefix e.g. "user/-/devices/device/X"
                var e = this.e.value;   // path suffix e.g. "keys"
                var k = this.k.value;   // http method code
                var f = this.f.value;   // query map
                method = 'm' + k;
                if (c != null) {
                    url = String(c);
                } else {
                    var base = apiUri || '<apiUri?>';
                    var p = (d != null) ? (base + '/' + d + '/' + e + '.json')
                                        : (base + '/' + e + '.json');
                    if (f != null) p += '?' + f.toString();
                    url = p;
                }
            } catch (err) {
                url = '<field-read-failed:' + err + '>';
            }
            send('[API] ' + new Date().toISOString() + ' ' + method + ' ' + url);
            return this.a();
        };
        send('[R3] sxc.a hooked');
    } catch (e) {
        send('[R3] sxc hook failed: ' + e);
    }

    try {
        var pdk = Java.use('pdk');
        pdk.d.implementation = function (skx, str) {
            send('[KEYS] MobileDataKeyManager.d() sync START device=' + str + ' ' + new Date().toISOString());
            var r = this.d(skx, str);
            send('[KEYS] MobileDataKeyManager.d() sync DONE device=' + str + ' ' + new Date().toISOString());
            return r;
        };
        send('[R3] pdk.d hooked');
    } catch (e) {
        send('[R3] pdk.d hook failed: ' + e);
    }
});
