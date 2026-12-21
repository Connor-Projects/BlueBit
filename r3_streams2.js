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
                loader.loadClass('org.chromium.net.impl.CronetUrlRequestContext');
                Java.classFactory.loader = loader;
                var CTX = Java.use('org.chromium.net.impl.CronetUrlRequestContext');
                CTX.newBidirectionalStreamBuilder.overloads.forEach(function (ov) {
                    var types = ov.argumentTypes.map(function(t){return t.className;}).join(',');
                    send('[R3] newBidi(' + types + ')');
                    ov.implementation = function () {
                        try { send('[STREAM-NEW] ' + new Date().toISOString() + ' ' + safeUrl(arguments[0])); } catch (e) {}
                        return ov.apply(this, arguments);
                    };
                });
                CTX.newUrlRequestBuilder.overloads.forEach(function (ov) {
                    var types = ov.argumentTypes.map(function(t){return t.className;}).join(',');
                    send('[R3] newUrlReq(' + types + ')');
                    ov.implementation = function () {
                        try { send('[URLREQ-NEW] ' + new Date().toISOString() + ' ' + safeUrl(arguments[0])); } catch (e) {}
                        return ov.apply(this, arguments);
                    };
                });
                send('[R3] context builders hooked');
            } catch (e) {}
        },
        onComplete: function () { send('[R3] ctx2 scan done'); }
    });
});
