// R3b: OkHttp chokepoint — log host+path only (no query/body/headers)
Java.perform(function () {
    try {
        var OkHttpClient = Java.use('okhttp3.OkHttpClient');
        OkHttpClient.newCall.implementation = function (req) {
            try {
                var u = req.url();
                send('[OKHTTP] ' + new Date().toISOString() + ' ' + u.host() + u.encodedPath());
            } catch (e) { send('[OKHTTP] err ' + e); }
            return this.newCall(req);
        };
        send('[R3] okhttp3.OkHttpClient.newCall hooked');
    } catch (e) { send('[R3] okhttp hook failed: ' + e); }

    // also try Cronet UrlRequest.Builder.url()
    try {
        var B = Java.use('org.chromium.net.UrlRequest$Builder');
        B.build.implementation = function () {
            try {
                var r = this.build();
                send('[CRONET] request built');
                return r;
            } catch (e) { return this.build(); }
        };
        send('[R3] cronet builder hooked');
    } catch (e) { send('[R3] cronet hook failed: ' + e); }
});
