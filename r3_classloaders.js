Java.perform(function () {
    var found = [];
    Java.enumerateClassLoaders({
        onMatch: function (loader) {
            try {
                var cls = loader.loadClass('org.chromium.net.impl.CronetUrlRequest');
                if (cls) found.push(loader);
            } catch (e) {}
        },
        onComplete: function () {
            send('[R3] loaders-with-CronetUrlRequest: ' + found.length);
            if (found.length) {
                Java.classFactory.loader = found[0];
                try {
                    var CR = Java.use('org.chromium.net.impl.CronetUrlRequest');
                    var ms = CR.class.getDeclaredMethods();
                    var names = [];
                    for (var i = 0; i < ms.length; i++) names.push(ms[i].getName());
                    send('[R3] CronetUrlRequest methods: ' + names.join(','));
                    var fs = CR.class.getDeclaredFields();
                    var fn = [];
                    for (var j = 0; j < fs.length; j++) fn.push(fs[j].getName() + ':' + fs[j].getType().getName());
                    send('[R3] CronetUrlRequest fields: ' + fn.join(' | '));
                } catch (e) { send('[R3] impl hook err: ' + e); }
            }
        }
    });
});
