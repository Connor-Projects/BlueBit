function ts(){return new Date().toISOString().slice(11,23);}
function log(t,m){console.log(ts()+" ["+t+"] "+m);}
Java.perform(function(){
try{
var C=Java.use("org.chromium.net.impl.CronetUrlRequest");
C.start.implementation=function(){
  try{
    var u="";
    try{u=this.getUrl();}catch(e){try{u=this.mUrl.value;}catch(e2){try{u=this.url.value;}catch(e3){}}}
    if(u&&u.length){var p=u.indexOf("://");var r=p>=0?u.substring(p+3):u;var s=r.indexOf("/");log("HTTPS-GMS",(s>=0?r.substring(0,s):r)+(s>=0?r.substring(s).split("?")[0]:""));}
    else log("HTTPS-GMS","start url=n/a");
  }catch(e){log("HTTPS-GMS","err "+e);}
  return this.start();
};
log("HOOK","org.chromium.net CronetUrlRequest ok");
}catch(e){log("HOOK-FAIL","cronet2 "+e);}
log("READY","cronet2 loaded");
});
