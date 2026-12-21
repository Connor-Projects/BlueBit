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
                var ms = CTX.class.getDeclaredMethods();
                var names = [];
                for (var i = 0; i < ms.length; i++) names.push(ms[i].getName());
                send('[R3] ctx methods: ' + names.join(','));
                // find destroyNativeStreamLocked overloads
                CTX.destroyNativeStreamLocked.overloads.forEach(function (ov) {
                    var types = ov.argumentTypes.map(function(t){return t.className;}).join(',');
                    send('[R3] destroyNativeStreamLocked(' + types + ')');
                    ov.implementation = function () {
                        try {
                            var stream = arguments[0];
                            var vals = [];
                            ['b','k','o','r'].forEach(function (f) {
                                try { var v = stream[f].value; if (v) vals.push(f + '=' + safeUrl(v)); } catch (e) {}
                            });
                            send('[STREAM-DONE] ' + new Date().toISOString() + ' ' + vals.join(' | '));
                        } catch (e) { send('[STREAM-DONE] err ' + e); }
                        return ov.apply(this, arguments);
                    };
                });
                send('[R3] destroyNativeStreamLocked hooked');
            } catch (e) {}
        },
        onComplete: function () { send('[R3] ctx scan done'); }
    });
});
