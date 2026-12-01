package org.hotwordtest

import android.content.res.AssetManager
import org.json.JSONArray
import org.json.JSONObject

/** Conservative whole-file display review. Learning must consume the original speaker results. */
internal object FileGlobalSpeakerReview {
 private const val MAX_GROUPS=8
 private const val MAX_ANCHORS_PER_GROUP=3
 private const val MIN_ANCHORS_PER_GROUP=2
 private val models=listOf(SpeakerModels.CAM,SpeakerModels.ERES)
 private val anonymousGroup=Regex("anonymous:S[1-9][0-9]*")

 private data class Span(val start:Int,val end:Int) {
  fun overlaps(other:Span)=start<other.end&&other.start<end
  fun contains(other:Span)=start<=other.start&&other.end<=end
 }
 private data class Track(val analysisWindow:Span,val localId:String)
 private data class Activity(val span:Span,val track:Track)
 private data class Anchor(val span:Span,val track:Track)
 private data class Voices(val anchors:List<Anchor>,val vectors:Map<String,List<FloatArray>>)
 private data class GroupPair(val left:String,val right:String) {
  companion object {
   fun of(a:String,b:String)=if(a<=b)GroupPair(a,b) else GroupPair(b,a)
  }
 }

 private fun objects(array:JSONArray?)=if(array==null)emptyList() else
  List(array.length()){array.getJSONObject(it)}
 private fun span(row:JSONObject,count:Int,startKey:String="start_sample",endKey:String="end_sample"):Span? {
  val start=row.optLong(startKey,-1)
  val end=row.optLong(endKey,-1)
  return if(start>=0&&end>start&&end<=count)Span(start.toInt(),end.toInt()) else null
 }
 private fun track(row:JSONObject,count:Int,key:String="local_track"):Track? {
  val localId=row.optString(key).takeIf{it.isNotBlank()}?:return null
  val analysis=span(row,count,"analysis_window_start","analysis_window_end")?:return null
  return Track(analysis,localId)
 }
 private fun knownId(row:JSONObject)=(row.opt("stable_speaker_id") as? String)?.takeIf{anonymousGroup.matches(it)}

 /** Pair only already-established, independently supported anonymous IDs. */
 @Throws(InterruptedException::class)
 fun apply(assets:AssetManager,config:SpeakerDecisionConfig,pcm:FloatArray,activity:JSONObject,
           input:JSONArray,cancelled:()->Boolean):JSONArray {
  fun active(){if(cancelled()||Thread.currentThread().isInterrupted)throw InterruptedException("已停止")}
  active()
  val source=activity.optString("source").takeIf{it.isNotBlank()}?:return input
  val diagnostics=activity.optJSONObject("refinement_diagnostics")?:return input
  if(diagnostics.optInt("probes_dropped")>0||diagnostics.optInt("stable_windows_dropped")>0)return input
  val count=pcm.size
  val rows=objects(input)
  // Keep the first visible ID as the display representative. Groups absent from the transcript are untouched.
  val ids=rows.filter{it.optString("text").isNotBlank()}.mapNotNull(::knownId).distinct()
  if(ids.size !in 2..MAX_GROUPS)return input
  val raw=objects(activity.optJSONArray("activities")).mapNotNull{row->
   val area=span(row,count)?:return@mapNotNull null
   val key=track(row,count)?:return@mapNotNull null
   Activity(area,key).takeIf{key.analysisWindow.contains(area)&&row.optString("window_id")==source+"@"+key.analysisWindow.start}
  }
  val guards=(objects(activity.optJSONArray("protected_intervals"))+
   objects(activity.optJSONArray("predicted_overlap"))).mapNotNull{span(it,count)}
  val rawByTrack=raw.groupBy{it.track}
  val identities=mutableMapOf<Track,MutableSet<String>>()
  val anchors=ids.associateWith{mutableListOf<Anchor>()}
  val aliases=objects(diagnostics.optJSONArray("stable_windows")).mapNotNull{row->
   val id=knownId(row)?:return@mapNotNull null
   val key=row.optJSONObject("grouping")?.optString("pending_key")?.takeIf{it.isNotBlank()}?:return@mapNotNull null
   key to id
  }.groupBy({it.first},{it.second}).mapValues{(_,values)->values.distinct().singleOrNull()}

  val probes=objects(diagnostics.optJSONArray("observe_probes")).sortedBy{it.optLong("start_sample",-1)}
  for(probe in probes){
   active()
   if(probe.optString("source")!=source||probe.optString("kind")!="identity_probe_3s"||
      !probe.optBoolean("independent_support"))continue
   val group=probe.optJSONObject("grouping")?:continue
   if(!group.optBoolean("support_consumed"))continue
   val area=span(probe,count)?:continue
   if(area.end-area.start!=RecurringSpeakerPolicy.MIN_INTERVAL_SAMPLES.toInt())continue
   val proof=group.optJSONObject("activity_evidence")?:continue
   if(proof.optString("source")!=source||proof.optString("kind")!="predicted_exclusive_local_activity"||
      span(proof,count)!=area)continue
   val local=track(proof,count)?:continue
   if(local.localId!=probe.optString("local_track")||!local.analysisWindow.contains(area))continue
   if(rawByTrack[local].orEmpty().none{it.span.contains(area)}||guards.any{it.overlaps(area)})continue
   val id=(group.opt("speaker_id") as? String)?.let{"anonymous:"+it}
    ?:aliases[group.optString("pending_key")]?:continue
   if(!anonymousGroup.matches(id))continue
   identities.getOrPut(local){mutableSetOf()}.add(id)
   val set=anchors[id]?:continue
   if(set.size<MAX_ANCHORS_PER_GROUP&&set.none{it.track.analysisWindow.overlaps(local.analysisWindow)})
    set.add(Anchor(area,local))
  }
  // Stable intervals provide additional evidence about who occupied the same window-local track.
  for(row in objects(activity.optJSONArray("refined_activities"))){
   val id=(row.opt("stable_speaker_id") as? String)?:continue
   val local=track(row,count,"raw_local_track")?:continue
   if(local in rawByTrack)identities.getOrPut(local){mutableSetOf()}.add(id)
  }
  val conflicted=identities.values.filter{it.size>1}.flatten().toMutableSet()
  val cannotLink=mutableSetOf<GroupPair>()
  for(activities in raw.groupBy{it.track.analysisWindow}.values){
   active()
   for((i,a) in activities.withIndex())for(j in i+1 until activities.size){
    val b=activities[j]
    if(a.track==b.track||!a.span.overlaps(b.span))continue
    for(left in identities[a.track].orEmpty())for(right in identities[b.track].orEmpty()){
     if(left==right)conflicted.add(left)
     else cannotLink.add(GroupPair.of(left,right))
    }
   }
  }
  // Incomplete rival references cannot establish a reliable margin.
  if(anchors.values.any{it.size<MIN_ANCHORS_PER_GROUP})return input
  if(ids.count{it !in conflicted}<2)return input

  val vectors=ids.associateWith{linkedMapOf<String,List<FloatArray>>()}
  val threshold=maxOf(config.strongMatch,config.clusterThreshold,RecurringSpeakerPolicy.MATCH_THRESHOLD)
  val margin=maxOf(config.ambiguityMargin,RecurringSpeakerPolicy.AMBIGUITY_MARGIN)
  try{
   for(model in models){
    val tracker=LocalSpeakerTracker(assets,model)
    try{
     for(id in ids){
      vectors.getValue(id)[model]=anchors.getValue(id).map{a->
       active()
       tracker.embedding(pcm.copyOfRange(a.span.start,a.span.end))?:return input
      }
     }
    }finally{tracker.close()}
   }
  }catch(e:InterruptedException){throw e}
  catch(e:Exception){active();return input}

  val groups=ids.associateWith{Voices(anchors.getValue(it),vectors.getValue(it))}
  val unreliable=ids.filter{id->
   val group=groups.getValue(id)
   models.any{model->
    val features=group.vectors.getValue(model)
    features.indices.any{i->(i+1 until features.size).any{j->
     (RecurringSpeakerPolicy.cosine(features[i],features[j])?:-1.0)<threshold
    }}
   }
  }.toSet()
  val pairs=linkedMapOf<GroupPair,Map<String,Pair<Double,Double>>>()
  for((i,left) in ids.withIndex())for(j in i+1 until ids.size){
   val right=ids[j]
   val a=groups.getValue(left);val b=groups.getValue(right)
   pairs[GroupPair.of(left,right)]=models.associateWith{model->
    val scores=a.vectors.getValue(model).flatMap{x->
     b.vectors.getValue(model).map{y->RecurringSpeakerPolicy.cosine(x,y)?:-1.0}
    }
    scores.min() to scores.max()
   }
  }
  val replacements=mutableMapOf<String,String>()
  for((i,left) in ids.withIndex())for(j in i+1 until ids.size){
   active()
   val right=ids[j]
   if(left in conflicted||right in conflicted||left in unreliable||right in unreliable)continue
   val pair=GroupPair.of(left,right)
   if(pair in cannotLink||
      groups.getValue(left).anchors.any{a->groups.getValue(right).anchors.any{a.span.overlaps(it.span)}})continue
   val scores=pairs.getValue(pair)
   val competitors=ids.filter{it!=left&&it!=right}
   if(models.any{model->
    val score=scores.getValue(model).first
    val rival=competitors.maxOfOrNull{id->
     maxOf(pairs.getValue(GroupPair.of(left,id)).getValue(model).second,
           pairs.getValue(GroupPair.of(right,id)).getValue(model).second)
    }?:-1.0
    score<threshold||score-rival<margin
   })continue
   // A pair cannot win a positive margin against another passing pair sharing its ID.
   replacements[right]=left
  }
  if(replacements.isEmpty())return input
  return JSONArray().apply{
   for(row in rows){
    active()
    val old=knownId(row)
    val next=replacements[old]
    if(next==null){put(row);continue}
    val provenance=JSONObject().put("method","global_dual_model_anonymous_display_review")
     .put("original_speaker_id",old).put("recognition_only",true).put("learning_allowed",false)
     .put("original_provenance",row.optJSONObject("speaker_identity_provenance")?:JSONObject.NULL)
    put(JSONObject(row.toString()).put("stable_speaker_id",next)
     .put("speaker_display",SpeakerTranscript.groupName(next.substringAfter(':')))
     .put("speaker_identity_provenance",provenance))
   }
  }
 }
}

