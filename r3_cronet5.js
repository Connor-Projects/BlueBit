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
        var C = Java.use('cbec');
        var inits = C.$init.overloads;
        send('[R3] cbec overloads: ' + inits.length);
        inits.forEach(function (ov) {
            var types = ov.argumentTypes.map(function(t){return t.className;}).join(',');
            send('[R3] cbec.<init>(' + types + ')');
            ov.implementation = function () {
                try { send('[CRONET] ' + new Date().toISOString() + ' ' + safeUrl(arguments[0])); } catch(e){}
                return ov.apply(this, arguments);
            };
        });
        send('[R3] cbec constructors hooked');
    } catch (e) { send('[R3] cbec hook failed: ' + e); }
});
