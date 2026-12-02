package org.hotwordtest

import android.content.Context
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/** Replays PCM in a fresh task registry. Only patched display labels leave this code. */
internal object LiveDeferredSpeakerReplay {
 data class Label(val key:String,val text:String)
 data class Result(val labels:Map<Int,Label>,val analyzed:Int)

 fun replay(context:Context,dir:File,snapshot:LiveDeferredRecovery.Snapshot,
            canContinue:()->Boolean):Result {
  if(!canContinue())return Result(emptyMap(),0)
  val config=JSONObject(snapshot.config)
  val speakerKey=config.getString("speaker_model")
  val saved=config.getJSONObject("speaker_decision")
  val decision=SpeakerDecisionConfig(saved.getDouble("strong_match"),saved.getDouble("weak_match"),
   saved.getDouble("new_speaker_max_similarity"),saved.getDouble("ambiguity_margin"),saved.getDouble("anonymous_cluster_threshold"))
  val analyzed=mutableListOf<LiveDeferredRecovery.Segment>()
  val rows=JSONArray()
  LiveSpeakerLabeler(context.assets,context,speakerKey,decision.clusterThreshold,decision).use{registry->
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
   if(!canContinue())return Result(emptyMap(),analyzed.size)
   val resolved=registry.resolve(rows,snapshot.source,final=true)
   val labels=buildMap<Int,Label>{
    for(i in analyzed.indices){
     val row=resolved.getJSONObject(i)
     verifiedLabel(row,row.getLong("start_sample"),row.getLong("end_sample"))?.let{put(analyzed[i].index,it)}
    }
   }
   return Result(labels,analyzed.size)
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
