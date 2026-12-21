function ts(){return new Date().toISOString().slice(11,23);}
function log(t,m){console.log(ts()+" ["+t+"] "+m);}
Java.perform(function(){
var target="org.chromium.net.impl.CronetUrlRequest";
var loaders=Java.enumerateClassLoaders();
var found=null;
for(var i=0;i<loaders.length;i++){
  try{
    var cls=loaders[i].loadClass(target);
    if(cls){found=loaders[i];log("HOOK","found loader "+loaders[i].toString().slice(0,80));break;}
  }catch(e){}
}
if(!found){log("HOOK-FAIL","no loader for "+target);return;}
var F=Java.ClassFactory.get(found);
try{
var C=F.use(target);
C.start.implementation=function(){
  try{
    var u="";
    try{u=this.getUrl();}catch(e){try{u=this.mUrl.value;}catch(e2){try{u=this.url.value;}catch(e3){}}}
    if(u&&u.length){var p=u.indexOf("://");var r=p>=0?u.substring(p+3):u;var s=r.indexOf("/");log("HTTPS-GMS",(s>=0?r.substring(0,s):r)+(s>=0?r.substring(s).split("?")[0]:""));}
    else log("HTTPS-GMS","start url=n/a");
  }catch(e){log("HTTPS-GMS","err "+e);}
  return this.start();
};
log("HOOK","CronetUrlRequest(start) ok");
}catch(e){log("HOOK-FAIL","use "+e);}
log("READY","cronet3 loaded");
});
