package org.hotwordtest

import android.content.Context
import android.content.res.AssetManager
import android.os.Build
import android.os.Debug
import android.util.AtomicFile
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import org.json.JSONObject

/** Opt-in counters and model provenance for one debug file-task worker. */
internal class AndroidFileProbeEvidence private constructor(val freshQualityVad:Boolean,val reuseEmbeddings:Boolean) {
 private data class Model(val assets:AssetManager?,val path:String)
 private val loaded=linkedMapOf<String,Model>()
 private val calls=linkedMapOf<String,Long>()

 fun baseline():Map<String,Long> = calls.toMap()
 fun operations(since:Map<String,Long>)=JSONObject().apply{
  for((op,count) in calls)put(op,count-(since[op]?:0L))
 }

 fun buildEvidence(context:Context,manifest:String,run:JSONObject):JSONObject {
  val models=JSONObject()
  for((name,entry) in loaded) {
   val stream=entry.assets?.open(entry.path)?:File(entry.path).inputStream()
   models.put(name,stream.use(::sha256))
  }
  val pkg=context.packageManager.getPackageInfo(context.packageName,0)
  return JSONObject().put("run_id",run.getString("run_id")).put("source_revision",run.opt("commit")?:JSONObject.NULL)
   .put("source_worktree",run.opt("source_worktree")?:JSONObject.NULL)
   .put("execution_config",run.getJSONObject("run_config")).put("manifest_sha256",manifest)
   .put("model_sha256",models).put("version_name",pkg.versionName)
   .put("device",JSONObject().put("model",Build.MODEL).put("sdk",Build.VERSION.SDK_INT)
    .put("release",Build.VERSION.RELEASE).put("abi",Build.SUPPORTED_ABIS.firstOrNull())
    .put("pss_at_completion_kb",Debug.getPss()))
 }

 companion object {
  private val active=ThreadLocal<AndroidFileProbeEvidence>()
  fun begin(freshQualityVad:Boolean,reuseEmbeddings:Boolean)=AndroidFileProbeEvidence(freshQualityVad,reuseEmbeddings)
   .also{check(active.get()==null);active.set(it)}
  fun current():AndroidFileProbeEvidence?=active.get()
  fun end(){active.remove()}

  fun count(op:String){active.get()?.let{it.calls[op]=(it.calls[op]?:0L)+1L}}

  fun model(assets:AssetManager?,path:String){
   val audit=active.get()?:return
   if(path.isBlank())return
   val name=if(assets==null)File(path).name else path
   val model=Model(assets,path)
   val old=audit.loaded.putIfAbsent(name,model)
   check(old==null||old.path==model.path&&(old.assets==null)==(model.assets==null)){"探针加载的模型名称重复"}
  }

  fun write(path:File,value:JSONObject){
   val atomic=AtomicFile(path)
   val stream=atomic.startWrite()
   try{stream.write(value.toString().toByteArray(Charsets.UTF_8));atomic.finishWrite(stream)}
   catch(t:Throwable){atomic.failWrite(stream);throw t}
  }

  private fun sha256(input:InputStream):String {
   val digest=MessageDigest.getInstance("SHA-256");val buffer=ByteArray(64*1024)
   while(true){val n=input.read(buffer);if(n<0)break;digest.update(buffer,0,n)}
   return digest.digest().joinToString(""){(it.toInt() and 255).toString(16).padStart(2,'0')}
  }
 }
}
