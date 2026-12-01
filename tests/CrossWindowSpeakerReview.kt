package org.hotwordtest

import android.content.res.AssetManager
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.ceil
import kotlin.math.floor
import org.hotwordtest.CrossWindowTracks.Span
import org.hotwordtest.CrossWindowTracks.Track

/** Shadow evaluation of existing anonymous IDs. Never supplies learning input or rewrites rows. */
internal object CrossWindowSpeakerReview {
 private const val RATE=16000
 private const val WINDOW=10*RATE
 private const val STEP=5*RATE
 private const val GUARD=RATE/10
 private const val MAX_VIEWS=32
 private const val MAX_GROUPS=8
 private const val MIN_ANCHOR_CONTACT=RATE/2
 private val anonymousId=Regex("anonymous:S[1-9][0-9]*")
 private val models=listOf(SpeakerModels.CAM,SpeakerModels.ERES)

 private data class Anchor(val id:String,val track:Track,val span:Span)
 private data class Target(val index:Int,val span:Span,val original:List<Track>,val views:List<Int>)
 private data class View(val tracks:List<Track>,val links:Map<Track,Track>)
 private data class Support(val track:Track,val anchors:List<Anchor>)

 private fun objects(array:JSONArray?)=List(array?.length()?:0){array!!.getJSONObject(it)}
 private fun span(row:JSONObject,count:Int,startKey:String="start_sample",endKey:String="end_sample"):Span? {
  val start=row.optLong(startKey,-1);val end=row.optLong(endKey,-1)
  return if(start>=0&&end>start&&end<=count)Span(start.toInt(),end.toInt()) else null
 }
 private fun Span.json()=JSONObject().put("start_sample",start).put("end_sample",end)
 private fun id(row:JSONObject)=(row.opt("stable_speaker_id") as? String)?.takeIf{it.isNotBlank()}

 fun shadow(assets:AssetManager,config:SpeakerDecisionConfig,samples:FloatArray,activity:JSONObject,rows:JSONArray,
            referenceCache:ShortAnswerDisplayReview.ReferenceCache?=null,cancelled:()->Boolean={false}):JSONObject {
  fun active(){if(cancelled()||Thread.currentThread().isInterrupted)throw InterruptedException("已停止")}
  active()
  val started=System.nanoTime()
  val patches=JSONArray();val rejected=JSONObject();val rejections=JSONArray()
  val anchorAvailability=JSONObject()
  var eligible=0;var attempted=0;var extracted=0;var reused=0;var windows=0;var viewsReused=0
  fun finish(reason:String?=null)=JSONObject().put("mode","shadow").put("status",if(reason==null)"completed" else "skipped")
   .put("reason",reason?:JSONObject.NULL).put("eligible",eligible).put("attempted",attempted)
   .put("accepted_acoustic",patches.length()).put("projected_visible",0)
   .put("accepted_acoustic_samples",objects(patches).sumOf{it.getLong("end_sample")-it.getLong("start_sample")})
   .put("rejected_by_reason",rejected).put("rejections",rejections).put("patches",patches)
   .put("original_anchor_availability",anchorAvailability)
   .put("activity_windows",windows).put("activity_cache_hits",viewsReused)
   .put("embedding_extractions",extracted).put("embedding_cache_hits",reused)
   .put("elapsed_ms",(System.nanoTime()-started)/1000000.0)
  fun reject(index:Int,reason:String){
   rejected.put(reason,rejected.optInt(reason)+1)
   rejections.put(JSONObject().put("row_index",index).put("reason",reason))
  }
  val diagnostics=activity.optJSONObject("refinement_diagnostics")?:return finish("missing_original_diagnostics")
  if(diagnostics.optInt("probes_dropped")>0||diagnostics.optInt("stable_windows_dropped")>0)return finish("truncated_original_diagnostics")
  if(samples.size<WINDOW+RATE)return finish("insufficient_audio_for_two_views")
  val source=activity.optString("source").takeIf{it.isNotBlank()}?:return finish("missing_source")
  val size=samples.size
  val original=objects(activity.optJSONArray("activities")).mapNotNull{row->
   val range=span(row,size)?:return@mapNotNull null
   val window=span(row,size,"analysis_window_start","analysis_window_end")?:return@mapNotNull null
   val local=row.optString("local_track").takeIf{it.isNotBlank()}?:return@mapNotNull null
   if(!window.contains(range)||row.optString("window_id")!=source+"@"+window.start)return@mapNotNull null
   (window to local) to range
  }.groupBy({it.first},{it.second}).map{(key,spans)->Track(key.first,key.second,CrossWindowTracks.union(spans))}
  if(original.isEmpty())return finish("missing_original_activity")
  val trackByName=original.associateBy{it.id}
  val sourceOverlap=objects(activity.optJSONArray("predicted_overlap")).mapNotNull{span(it,size)}
  val guards=objects(activity.optJSONArray("protected_intervals")).mapNotNull{span(it,size)}
  fun around(s:Span)=Span((s.start-GUARD).coerceAtLeast(0),(s.end+GUARD).coerceAtMost(size))
  // Reconstruct the change guards before allowing any window-edge guard to be bridged.
  val actualChanges=original.groupBy{it.window}.values.flatMap{tracks->
   tracks.flatMap{left->tracks.filter{it!=left}.flatMap{right->
    left.activity.flatMap{a->right.activity.filter{b->b.start-a.end in 0..RATE}.flatMap{b->
     listOf(around(Span(a.end,a.end)),around(Span(b.start,b.start)))
    }}
   }}
  }
  val soundGuards=CrossWindowTracks.union(actualChanges+sourceOverlap.map(::around))
  val internalEdges=original.map{it.window}.distinct().let{bounds->
   val starts=bounds.map{it.start}.toSet()
   bounds.map{it.end}.filter{it in starts&&it in 1 until size}.map{around(Span(it,it))}
  }
  val stable=objects(diagnostics.optJSONArray("stable_windows")).filter{it.optString("source")==source}
  val aliases=stable.mapNotNull{row->
   val key=row.optJSONObject("grouping")?.optString("pending_key")?.takeIf{it.isNotBlank()}?:return@mapNotNull null
   id(row)?.let{key to it}
  }.groupBy({it.first},{it.second}).mapValues{it.value.distinct().singleOrNull()}
  val knownByTrack=mutableMapOf<Track,MutableSet<String>>()
  for(row in stable){
   val person=id(row)?:continue
   val track=trackByName[row.optString("local_track")]?:continue
   knownByTrack.getOrPut(track){linkedSetOf()}.add(person)
  }
  val anchors=objects(diagnostics.optJSONArray("observe_probes")).mapNotNull{probe->
   if(probe.optString("source")!=source||probe.optString("kind")!="identity_probe_3s"||!probe.optBoolean("independent_support"))return@mapNotNull null
   val group=probe.optJSONObject("grouping")?:return@mapNotNull null
   if(!group.optBoolean("support_consumed"))return@mapNotNull null
   val proof=group.optJSONObject("activity_evidence")?:return@mapNotNull null
   val range=span(probe,size)?.takeIf{it.length==3*RATE}?:return@mapNotNull null
   val track=trackByName[probe.optString("local_track")]?:return@mapNotNull null
   if(proof.optString("source")!=source||proof.optString("kind")!="predicted_exclusive_local_activity"||
    proof.optString("local_track")!=track.id||span(proof,size)!=range||
    span(proof,size,"analysis_window_start","analysis_window_end")!=track.window||
    !CrossWindowTracks.covers(track.activity,range)||guards.any{it.overlaps(range)}||sourceOverlap.any{it.overlaps(range)})return@mapNotNull null
   val person=(group.opt("speaker_id") as? String)?.let{"anonymous:"+it}?:aliases[group.optString("pending_key")]?:return@mapNotNull null
   if(!anonymousId.matches(person))return@mapNotNull null
   knownByTrack.getOrPut(track){linkedSetOf()}.add(person)
   Anchor(person,track,range)
  }.distinct().sortedBy{it.span.start}
  val groups=anchors.filter{knownByTrack[it.track]?.size==1}.groupBy{it.id}
  val knownIds=knownByTrack.values.flatten().filter{anonymousId.matches(it)}.toSet()
  if(knownIds.size !in 2..MAX_GROUPS)return finish("insufficient_or_excess_competing_ids")
  fun pair(refs:List<Anchor>):List<Anchor>? {
   for((i,first) in refs.withIndex())for(j in i+1 until refs.size){
    val next=refs[j]
    if(first.track.window!=next.track.window&&!first.span.overlaps(next.span))return listOf(first,next)
   }
   return null
  }
  for(person in knownIds.sorted()){
   val refs=groups[person].orEmpty()
   anchorAvailability.put(person,JSONObject().put("eligible_anchors",refs.size)
    .put("original_windows",refs.map{it.track.window}.distinct().size).put("has_independent_pair",pair(refs)!=null))
  }
  if(knownIds.any{!anchorAvailability.getJSONObject(it).getBoolean("has_independent_pair")})return finish("insufficient_independent_anchors")
  val turns=objects(rows)
  val targets=turns.mapIndexedNotNull{index,row->
   if(id(row)!=null||row.optString("speaker_display")!="说话人未识别")return@mapIndexedNotNull null
   val target=span(row,size)?.takeIf{it.length in 5600..40000}?:return@mapIndexedNotNull null
   val protected=around(target)
   if(row.optString("association_status")=="conflicting_speaker_evidence"||
    row.optJSONObject("speaker_identity_provenance")?.optString("method")=="conflicting_voice_evidence"){
    reject(index,"original_identity_conflict");return@mapIndexedNotNull null
   }
   if(sourceOverlap.any{it.overlaps(protected)}){reject(index,"original_overlap");return@mapIndexedNotNull null}
   if(soundGuards.any{it.overlaps(target)}||guards.any{it.overlaps(target)&&internalEdges.none{edge->edge.contains(it)}}){
    reject(index,"original_change_or_unexplained_guard");return@mapIndexedNotNull null
   }
   val raw=original.filter{track->track.activity.any{it.overlaps(target)}}
   val coverage=CrossWindowTracks.union(raw.flatMap{it.activity}.mapNotNull{it.intersect(target)})
   if(raw.isEmpty()||raw.groupBy{it.window}.values.any{it.size!=1}||coverage.sumOf{it.length}<0.8*target.length){
    reject(index,"insufficient_original_single_activity");return@mapIndexedNotNull null
   }
   // Prioritize the nearest inter-window seam; alternate offsets are fixed before scoring.
   val center=(target.start+target.end)/2
   val seam=((center+STEP)/WINDOW)*WINDOW
   val starts=listOf(seam-STEP,seam-STEP+RATE).filter{start->
    start>=0&&start+WINDOW<=size&&Span(start+GUARD,start+WINDOW-GUARD).contains(protected)
   }
   if(starts.size!=2){reject(index,"missing_two_real_shifted_views");return@mapIndexedNotNull null}
   Target(index,target,raw,starts)
  }
  eligible=targets.size
  if(targets.isEmpty())return finish()
  val selected=targets.flatMap{it.views}.groupingBy{it}.eachCount().entries
   .sortedWith(compareByDescending<Map.Entry<Int,Int>>{it.value}.thenBy{it.key}).take(MAX_VIEWS).map{it.key}.toSet()
  val evaluated=targets.filter{target->
   target.views.all{it in selected}.also{if(!it)reject(target.index,"view_budget")}
  }
  if(evaluated.isEmpty())return finish()
  val views=linkedMapOf<Int,View>()
  DiarizationTest.ActivitySession(assets).use{session->
   for(origin in evaluated.flatMap{it.views}.distinct()){
    active()
    val window=Span(origin,origin+WINDOW)
    val data=session.process(samples.copyOfRange(window.start,window.end)).getJSONObject("unsmoothed")
    windows++
    val tracks=objects(data.optJSONArray("segments")).mapNotNull{row->
     val from=row.getDouble("start_seconds");val to=row.getDouble("end_seconds")
     require(from.isFinite()&&to.isFinite()){"错窗活动时标无效"}
     val range=Span(origin+ceil(from*RATE).toInt().coerceIn(0,WINDOW),origin+floor(to*RATE).toInt().coerceIn(0,WINDOW))
     val local=row.optInt("speaker_id",-1)
     if(range.length>0&&local>=0)local.toString() to range else null
    }.groupBy({it.first},{it.second}).map{(track,spans)->Track(window,track,CrossWindowTracks.union(spans))}
    views[origin]=View(tracks,CrossWindowTracks.connect(original.filter{it.window.overlaps(window)},tracks))
   }
  }
  viewsReused=(evaluated.sumOf{it.views.size}-windows).coerceAtLeast(0)
  val vectors=mutableMapOf<Pair<String,Span>,FloatArray?>()
  val extractors=mutableMapOf<String,LocalSpeakerTracker>()
  fun vector(model:String,reference:Anchor):FloatArray? {
   val key=model to reference.span
   if(key in vectors){reused++;return vectors[key]}
   val range=reference.span
   val cached=referenceCache?.get(model,range.start,range.end)
   val value=if(cached!=null){reused++;cached}else{
    active();extracted++
    extractors.getOrPut(model){LocalSpeakerTracker(assets,model)}.embedding(samples.copyOfRange(range.start,range.end))
   }
   vectors[key]=value
   return value
  }
  try{
   for(target in evaluated){
    active();attempted++
    val checkRegion=around(target.span)
    val supports=mutableListOf<Support>()
    var failure="ambiguous_track_association"
    for(origin in target.views){
     val view=views.getValue(origin)
     val track=target.original.map{view.links[it]}.distinct().singleOrNull()?:break
     if(view.tracks.any{it!=track&&it.activity.any{it.overlaps(checkRegion)}}){failure="shifted_competing_activity";break}
     if(track.activity.sumOf{it.intersect(target.span)?.length?:0}<0.8*target.span.length){failure="insufficient_shifted_activity";break}
     val linked=view.links.filterValues{it==track}.keys
     val owner=linked.flatMap{knownByTrack[it].orEmpty()}.toSet().singleOrNull()?.takeIf{anonymousId.matches(it)}
     if(owner==null){failure="unanchored_or_conflicting_id";break}
     val contact=groups[owner].orEmpty().filter{anchor->
      anchor.track in linked&&target.original.any{it.window!=anchor.track.window}&&!anchor.span.overlaps(target.span)&&
       track.activity.sumOf{it.intersect(anchor.span)?.length?:0}>=MIN_ANCHOR_CONTACT
     }
     if(contact.isEmpty()){failure="no_direct_cross_window_anchor";break}
     supports.add(Support(track,contact))
    }
    if(supports.size!=2){reject(target.index,failure);continue}
    val person=supports.map{it.anchors.first().id}.distinct().singleOrNull()
    if(person==null){reject(target.index,"shifted_identity_disagreement");continue}
    val bridge=supports.flatMap{it.anchors}.distinct()
    val own=pair(bridge+groups.getValue(person).filter{it !in bridge})
    if(own==null){reject(target.index,"missing_second_independent_anchor");continue}
    val rivals=(knownIds-person).flatMap{pair(groups.getValue(it)).orEmpty()}
    val scores=JSONObject()
    val threshold=maxOf(config.strongMatch,config.clusterThreshold,RecurringSpeakerPolicy.MATCH_THRESHOLD)
    val margin=maxOf(config.ambiguityMargin,RecurringSpeakerPolicy.AMBIGUITY_MARGIN)
    val verified=models.all{model->
     val first=vector(model,own[0])?:return@all false
     val second=vector(model,own[1])?:return@all false
     val same=RecurringSpeakerPolicy.cosine(first,second)?:return@all false
     var strongest=-1.0
     for(reference in rivals){
      val other=vector(model,reference)?:return@all false
      strongest=maxOf(strongest,RecurringSpeakerPolicy.cosine(first,other)?:return@all false,
       RecurringSpeakerPolicy.cosine(second,other)?:return@all false)
     }
     scores.put(model,JSONObject().put("same",same).put("strongest_competitor",strongest))
     same>=threshold&&same-strongest>=margin
    }
    if(!verified){reject(target.index,"dual_model_anchor_verification");continue}
    var core=CrossWindowTracks.union(target.original.flatMap{it.activity}.mapNotNull{it.intersect(target.span)})
    for(support in supports)core=core.flatMap{area->support.track.activity.mapNotNull{it.intersect(area)}}
    val supported=CrossWindowTracks.union(core)
    val interval=supported.singleOrNull()?.takeIf{it.length>=0.8*target.span.length}
    if(interval==null){reject(target.index,"fragmented_common_support");continue}
    patches.put(interval.json().put("row_index",target.index).put("stable_speaker_id",person)
     .put("method","cross_window_independent_activity_anchors").put("source",source)
     .put("recognition_only",true).put("learning_allowed",false).put("whole_row_supported",interval==target.span)
     .put("target_range",target.span.json()).put("scores",scores)
     .put("anchor_ranges",JSONArray(own.map{it.span.json().put("local_track",it.track.id)}))
     .put("views",JSONArray(supports.map{it.track.window.json().put("local_track",it.track.id)
      .put("bridged_original_tracks",JSONArray(it.anchors.map{anchor->anchor.track.id}.distinct()))})))
   }
  }finally{extractors.values.forEach{it.close()}}
  return finish()
 }
}
