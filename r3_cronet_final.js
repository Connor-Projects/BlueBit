Java.perform(function () {
    function safeUrl(u) {
        try {
            var s = String(u);
            var q = s.indexOf('?'); if (q >= 0) s = s.substring(0, q);
            var h = s.indexOf('#'); if (h >= 0) s = s.substring(0, h);
            return s;
        } catch (e) { return '<unprintable>'; }
    }
    Java.enumerateClassLoaders({
        onMatch: function (loader) {
            try {
                loader.loadClass('org.chromium.net.impl.CronetUrlRequest');
                Java.classFactory.loader = loader;
                var CR = Java.use('org.chromium.net.impl.CronetUrlRequest');
                CR.start.implementation = function () {
                    try {
                        var o = this.o.value, r = this.r.value;
                        send('[CRONET] ' + new Date().toISOString() + ' o=' + safeUrl(o) + ' | r=' + safeUrl(r));
                    } catch (e) { send('[CRONET] field err ' + e); }
                    return this.start();
                };
                send('[R3] CronetUrlRequest.start hooked via GMS loader');
            } catch (e) {}
        },
        onComplete: function () { send('[R3] classloader scan done'); }
    });
});
