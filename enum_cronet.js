Java.perform(function(){
  try {
    var B = Java.use('org.chromium.net.UrlRequest$Builder');
    var ms = B.class.getDeclaredMethods();
    var names = [];
    for (var i=0;i<ms.length;i++) names.push(ms[i].getName());
    send('BUILDER_METHODS: ' + names.join(','));
  } catch(e){ send('enum fail: '+e); }
});
