package org.hotwordtest

import android.content.Context
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject

/** Replays PCM in a fresh task registry. Only patched display labels leave this code. */
internal object LiveDeferredSpeakerReplay {
 data class Label(val key:String,val text:String)
 data class Result(val labels:Map<Int,Label>,val analyzed:Int,
                   val registeredStatus:String="unavailable",val bindingStatus:String="verified")

 private const val BINDING_VERSION=1
 private val recognizerFiles=listOf("encoder-1920ms.onnx","decoder-1920ms.onnx","joiner-1920ms.onnx","tokens.txt","bpe.vocab")

 fun bind(context:Context,config:String,speaker:LiveSpeakerLabeler?,recognizerDir:File):String {
  val json=JSONObject(config)
  val binding=JSONObject().put("version",BINDING_VERSION)
   .put("recognition_config_id",digest(config.byteInputStream()))
   .put("replay_models",replayModels(context,json.getString("speaker_model")))
   .put("registered_template_id",speaker?.recoveryTemplateId()?:JSONObject.NULL)
   .put("primary_vad",digest(context.assets.open(VadModelFactory.asset(json.getString("vad_model")))))
   .put("primary_asr",JSONObject().apply{for(name in recognizerFiles)put(name,digest(File(recognizerDir,name).inputStream()))})
  return json.apply{remove("hotwords");put("recovery_binding",binding)}.toString()
 }

 private fun digest(input:InputStream):String {
  val sha=MessageDigest.getInstance("SHA-256")
  input.use{
   val buffer=ByteArray(64*1024)
   while(true){
    if(Thread.currentThread().isInterrupted)throw InterruptedException("补分人已停止")
    val count=it.read(buffer)
    if(count<0)break
    sha.update(buffer,0,count)
   }
  }
  return sha.digest().joinToString(""){(it.toInt() and 255).toString(16).padStart(2,'0')}
 }

 private fun replayModels(context:Context,speakerKey:String):JSONObject=JSONObject().apply{
  val names=setOf(SpeakerModels.asset(speakerKey),"models/pyannote-segmentation.onnx",VadModelFactory.asset(VadModelFactory.SILERO))
  for(name in names)put(name,digest(context.assets.open(name)))
 }

 fun replay(context:Context,dir:File,snapshot:LiveDeferredRecovery.Snapshot,
            canContinue:()->Boolean):Result {
  if(!canContinue())return Result(emptyMap(),0)
  val config=JSONObject(snapshot.config)
  val speakerKey=config.getString("speaker_model")
  val binding=config.optJSONObject("recovery_binding")
  if(binding?.optInt("version")!=BINDING_VERSION)return Result(emptyMap(),0,bindingStatus="unverified_legacy_configuration")
  val savedModels=binding.optJSONObject("replay_models")
  val loadedModels=replayModels(context,speakerKey)
  if(savedModels==null||savedModels.length()!=loadedModels.length()||
   loadedModels.keys().asSequence().any{savedModels.optString(it)!=loadedModels.getString(it)})
   return Result(emptyMap(),0,bindingStatus="model_changed")
  val registeredId=binding.opt("registered_template_id") as? String
  val exactMatcher=WearerVoiceStore.Matcher.readOnly(context,speakerKey,registeredId)
  val matcher=exactMatcher?:WearerVoiceStore.Matcher.withoutRegisteredPeople(context,speakerKey)
  val registeredStatus=if(exactMatcher==null)"disabled_snapshot_unavailable" else "original_snapshot"
  val saved=config.getJSONObject("speaker_decision")
  val decision=SpeakerDecisionConfig(saved.getDouble("strong_match"),saved.getDouble("weak_match"),
   saved.getDouble("new_speaker_max_similarity"),saved.getDouble("ambiguity_margin"),saved.getDouble("anonymous_cluster_threshold"))
  val analyzed=mutableListOf<LiveDeferredRecovery.Segment>()
  val rows=JSONArray()
  LiveSpeakerLabeler(context.assets,context,speakerKey,decision,matcher).use{registry->
   for(entry in snapshot.entries){
    if(!canContinue())break
    val segment=entry.segment
    if(segment.text.isBlank())continue
    // If a missing PCM range breaks this prefix, don't infer from later isolated audio.
    val audio=LiveDeferredRecovery.readContext(dir,snapshot,segment)?:break
    registry.observe(audio,snapshot.source,segment.contextStart)
    registry.takeUnresolvedLearningCandidates(snapshot.source)
    val start=maxOf(segment.start,segment.vadStart)
    val end=minOf(segment.end,segment.vadEnd)
    if(end<=start)continue
    analyzed.add(segment)
    rows.put(JSONObject().put("start_sample",start).put("end_sample",end).put("text",segment.text))
   }
   if(!canContinue())return Result(emptyMap(),analyzed.size,registeredStatus)
   val resolved=registry.resolve(rows,snapshot.source,final=true)
   val stillExact=exactMatcher!=null&&WearerVoiceStore.Matcher.readOnly(context,speakerKey,registeredId)!=null
   val labels=buildMap<Int,Label>{
    for(i in analyzed.indices){
     val row=resolved.getJSONObject(i)
     verifiedLabel(row,row.getLong("start_sample"),row.getLong("end_sample"))?.let{
      if(stillExact||!it.key.startsWith("profile:"))put(analyzed[i].index,it)
     }
    }
   }
   return Result(labels,analyzed.size,if(exactMatcher!=null&&!stillExact)"disabled_snapshot_changed_during_replay" else registeredStatus)
  }
 }

 /** No neighbor guesses, partial evidence, overlaps, or recognition-only anchors. */
 internal fun verifiedLabel(row:JSONObject,start:Long,end:Long):Label?{
  if(end<=start||row.isNull("stable_speaker_id"))return null
  val key=row.optString("stable_speaker_id")
  val label=row.optString("speaker_display")
  if(key.isBlank()||label.isBlank()||label=="多人重叠"||label=="说话人未识别")return null
  val provenance=row.optJSONObject("speaker_identity_provenance")?:return null
  if(provenance.optString("method")!="pure_activity_voice_evidence")return null
  val supports=provenance.optJSONArray("supports")?:return null
  val ranges=(0 until supports.length()).mapNotNull{i->
   val support=supports.optJSONObject(i)?:return@mapNotNull null
   val a=maxOf(start,support.optLong("window_start_sample",Long.MAX_VALUE))
   val b=minOf(end,support.optLong("window_end_sample",Long.MIN_VALUE))
   (a to b).takeIf{b>a}
  }.sortedBy{it.first}
  var covered=start
  for((a,b) in ranges){
   if(a>covered)break
   covered=maxOf(covered,b)
  }
  return if(covered>=end)Label(key,label) else null
 }

 /** Map anonymous names across task registries only from at least two agreeing, distinct rows. */
 internal fun concordantLabels(anchors:List<Pair<Label,Label>>):Map<String,Label>{
  val mapping=mutableMapOf<String,Label>()
  val byFresh=anchors.groupBy{it.first.key}
  val byOld=anchors.groupBy{it.second.key}
  for((fresh,observed) in byFresh){
   val identities=observed.map{it.second.key}.distinct()
   if(observed.size<2||identities.size!=1)continue
   val old=observed.first().second
   if(byOld.getValue(old.key).any{it.first.key!=fresh})continue
   mapping[fresh]=old
  }
  return mapping
 }
}
