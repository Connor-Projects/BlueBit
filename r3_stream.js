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
                loader.loadClass('org.chromium.net.impl.CronetBidirectionalStream');
                Java.classFactory.loader = loader;
                var S = Java.use('org.chromium.net.impl.CronetBidirectionalStream');
                // dump string fields once
                var fs = S.class.getDeclaredFields();
                var strs = [];
                for (var j = 0; j < fs.length; j++) {
                    if (fs[j].getType().getName() === 'java.lang.String') strs.push(fs[j].getName());
                }
                send('[R3] stream String fields: ' + strs.join(','));
                var ms = S.class.getDeclaredMethods();
                var hasStart = false;
                for (var i = 0; i < ms.length; i++) if (ms[i].getName() === 'start') hasStart = true;
                if (hasStart) {
                    S.start.implementation = function () {
                        try {
                            var vals = [];
                            for (var k = 0; k < strs.length; k++) {
                                try { vals.push(strs[k] + '=' + safeUrl(this[strs[k]].value)); } catch (e) {}
                            }
                            send('[STREAM] ' + new Date().toISOString() + ' ' + vals.join(' | '));
                        } catch (e) { send('[STREAM] err ' + e); }
                        return this.start();
                    };
                    send('[R3] CronetBidirectionalStream.start hooked');
                }
            } catch (e) {}
        },
        onComplete: function () { send('[R3] stream scan done'); }
    });
});
