function ts(){return new Date().toISOString().slice(11,23);}
function log(t,m){console.log(ts()+" ["+t+"] "+m);}
var COAP_DATA="com.fitbit.goldengate.bindings.coap.data.";
var COAP="com.fitbit.goldengate.bindings.coap.";
function untilLoaded(n,f){var t=0;(function k(){try{f();log("HOOK",n+" ok");}catch(e){if(++t<90)setTimeout(k,2000);}})();}
Java.perform(function(){
untilLoaded("ORB",function(){var O=Java.use(COAP_DATA+"OutgoingRequestBuilder");O.$init.overload("java.lang.String",COAP_DATA+"Method").implementation=function(p,m){log("COAP-OUT",m.toString()+" "+p);return this.$init(p,m);};});
untilLoaded("HttpEngine",function(){var H=Java.use("com.android.okhttp.internal.http.HttpEngine");H.sendRequest.overloads.forEach(function(ov){ov.implementation=function(){try{var r=this.request.value;var u=r.url();log("HTTPS-OKHTTP",r.method()+" "+u.host()+u.encodedPath());}catch(e){}return ov.apply(this,arguments);};});});
untilLoaded("Cronet",function(){var C=Java.use("android.net.connectivity.org.chromium.net.impl.CronetUrlRequest");C.start.implementation=function(){try{var u="";try{u=this.getUrl();}catch(e){try{u=this.mUrl.value;}catch(e2){}}if(u){var p=u.indexOf("://");var r=p>=0?u.substring(p+3):u;var s=r.indexOf("/");log("HTTPS-CRONET",(s>=0?r.substring(0,s):r)+(s>=0?r.substring(s).split("?")[0]:""));}else log("HTTPS-CRONET","start");}catch(e){}return this.start();};});
log("READY","minimal loaded");
});
