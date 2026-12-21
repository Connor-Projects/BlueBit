function ts(){return new Date().toISOString().slice(11,23);}
function log(t,m){console.log(ts()+" ["+t+"] "+m);}
Java.perform(function(){
try{
var H=Java.use("com.android.okhttp.internal.http.HttpEngine");
H.sendRequest.overloads.forEach(function(ov){ov.implementation=function(){try{var r=this.request.value;var u=r.url();log("HTTPS-OKHTTP",r.method()+" "+u.host()+u.encodedPath());}catch(e){log("HTTPS-OKHTTP","err");}return ov.apply(this,arguments);};});
log("HOOK","HttpEngine ok");
}catch(e){log("HOOK-FAIL","HttpEngine "+e);}
try{
var C=Java.use("android.net.connectivity.org.chromium.net.impl.CronetUrlRequest");
C.start.implementation=function(){try{var u="";try{u=this.getUrl();}catch(e){try{u=this.mUrl.value;}catch(e2){}}if(u){var p=u.indexOf("://");var r=p>=0?u.substring(p+3):u;var s=r.indexOf("/");log("HTTPS-CRONET",(s>=0?r.substring(0,s):r)+(s>=0?r.substring(s).split("?")[0]:""));}else log("HTTPS-CRONET","start");}catch(e){}return this.start();};
log("HOOK","Cronet ok");
}catch(e){log("HOOK-FAIL","Cronet "+e);}
log("READY","https-only loaded");
});
