package org.hotwordtest

import android.content.res.AssetManager
import org.hotwordtest.AcousticEvidenceIndex.Event
import org.hotwordtest.AcousticEvidenceIndex.Span
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.sqrt

/** Read-only final attribution review for the original file's already confirmed identities. */
internal object KnownIdentityRecovery {
 private const val MINIMUM=24000L
 private const val MAXIMUM=48000L
 private const val MIN_SPEECH_FRACTION=.55
 private const val MODEL_BUDGET=96
 private val models=listOf(SpeakerModels.CAM,SpeakerModels.ERES)

 private data class Activity(val span:Span,val track:String)
 private data class Query(val index:Int,val speech:List<Span>,val core:Span,val family:Span,val track:String,
                          val allSpeech:Boolean)
 private data class Reference(val event:Event,val crop:Span)
 private data class Score(val owner:String,val strongest:Double,val independent:Double,val center:Double)
 private data class Match(val owner:String,val proof:JSONObject)
 data class Result(val rows:JSONArray,val diagnostics:JSONObject)

 private fun rows(input:JSONArray?)=(0 until (input?.length()?:0)).mapNotNull{input?.optJSONObject(it)}
 private fun span(row:JSONObject,start:String="start_sample",end:String="end_sample"):Span? {
  val a=row.optLong(start,-1);val b=row.optLong(end,-1)
  return if(a>=0&&b>a)Span(a,b) else null
 }
 private fun Span.intersection(other:Span):Span? = if(intersects(other))Span(maxOf(start,other.start),minOf(end,other.end)) else null
 private fun Span.size()=end-start
 private fun Span.json()=JSONObject().put("start_sample",start).put("end_sample",end)

 private fun subtract(source:Span,guard:List<Span>):List<Span> {
  var begin=source.start
  val result=mutableListOf<Span>()
  for(hit in guard.mapNotNull{source.intersection(it)}.sortedBy{it.start}){
   if(hit.start>begin)result.add(Span(begin,hit.start))
   begin=maxOf(begin,hit.end)
  }
  if(begin<source.end)result.add(Span(begin,source.end))
  return result
 }

 private fun plan(input:JSONArray,activity:JSONObject,vad:JSONArray?,limit:Int,notes:MutableMap<Int,JSONObject>):List<Query> {
  val speech=rows(vad).mapNotNull{span(it,"vad_start_sample","vad_end_sample")}
  val raw=rows(activity.optJSONArray("activities")).mapNotNull{row->span(row)?.let{Activity(it,row.optString("local_track"))}}
   .filter{it.track.isNotBlank()&&it.span.end<=limit}.distinct()
  val overlaps=rows(activity.optJSONArray("predicted_overlap")).mapNotNull{span(it)}
  val protection=rows(activity.optJSONArray("protected_intervals")).mapNotNull{span(it)}
  return rows(input).mapIndexedNotNull{index,row->
   if(!row.isNull("stable_speaker_id")||row.optString("speaker_display")!="说话人未识别"||row.optString("text").isBlank())return@mapIndexedNotNull null
   val note=JSONObject().put("row_index",index).put("reason","no_supported_speech")
   notes[index]=note
   val range=span(row)?.takeIf{it.end<=limit}?:return@mapIndexedNotNull null
   note.put("row",range.json())
   if(overlaps.any{it.intersects(range)}||row.optJSONObject("speaker_identity_provenance")?.optString("method")=="conflicting_voice_evidence"){
    note.put("reason","known_overlap_or_conflict");return@mapIndexedNotNull null
   }
   val voiced=speech.mapNotNull{range.intersection(it)}
   if(voiced.isEmpty())return@mapIndexedNotNull null
   val active=raw.filter{it.span.intersects(range)}
   val candidate=active.flatMap{family->
    val rivals=active.filter{it.track!=family.track}.map{it.span}
    voiced.mapNotNull{family.span.intersection(it)}.flatMap{subtract(it,protection+rivals)}.map{family to it}
   }.maxByOrNull{it.second.size()}?:return@mapIndexedNotNull null
   val (family,best)=candidate
   if(best.size()<MINIMUM){note.put("reason","short_protected_or_competing");return@mapIndexedNotNull null}
   val envelope=Span(voiced.minOf{it.start},voiced.maxOf{it.end})
   val full=family.span.contains(envelope)&&protection.none{it.intersects(envelope)}&&
    active.none{it.track!=family.track}
   val core=if(full)envelope else best
   note.put("core",core.json()).put("covers_all_vad_speech",full).put("reason","eligible_acoustic_core")
   Query(index,voiced,core,family.span,family.track,full)
  }.sortedWith(compareByDescending<Query>{it.allSpeech}.thenByDescending{it.core.size()}.thenBy{it.index})
 }

 private fun windows(core:Span):List<Span> {
  val number=((core.size()+MAXIMUM-1)/MAXIMUM).toInt()
  return List(number){index->
   Span(core.start+core.size()*index/number,core.start+core.size()*(index+1)/number)
  }
 }

 private fun references(query:Query,length:Long,pool:KnownIdentityReferences,
                        events:List<Event>,maximum:Int):List<Reference> {
  val original=pool.coordinates.map(query.core,query.family)?:return emptyList()
  val chosen=mutableListOf<Reference>()
  for(event in events.sortedWith(compareBy<Event>{abs(it.span.start+it.span.end-query.core.start-query.core.end)}.thenBy{it.id})){
   val candidate=event.original?:continue
   if(event.viewId!=pool.viewId||event.span.size()<length||candidate.recordingId!=original.recordingId||
      event.track?.localId==query.track||candidate.family.intersects(original.family)||chosen.any{
       it.event.track==event.track||checkNotNull(it.event.original).family.intersects(candidate.family)
      })continue
   val start=event.span.start+(event.span.size()-length)/2
   chosen.add(Reference(event,Span(start,start+length)))
   if(chosen.size==maximum)break
  }
  return chosen
 }

 private fun score(a:FloatArray,b:FloatArray)=a.indices.sumOf{a[it].toDouble()*b[it]}

 private fun match(vector:FloatArray,refs:Map<String,List<FloatArray>>,rivals:List<FloatArray>,
                   config:SpeakerDecisionConfig):Score? {
  val scores=refs.map{(id,references)->
   val (x,y)=references.map{score(vector,it) to it}.sortedByDescending{it.first}
   val sum=DoubleArray(vector.size){x.second[it].toDouble()+y.second[it]}
   val norm=sqrt(sum.sumOf{it*it})
   if(norm<=1e-8)return null
   Score(id,x.first,y.first,sum.indices.sumOf{sum[it]*vector[it]}/norm)
  }
  val best=scores.maxByOrNull{it.independent}?:return null
  val others=scores.filter{it.owner!=best.owner}
  val pending=rivals.maxOfOrNull{score(vector,it)}?:-1.0
  val strongest=maxOf(pending,others.maxOfOrNull{it.strongest}?:-1.0)
  val centerCompetitor=maxOf(strongest,others.maxOfOrNull{it.center}?:-1.0)
  val minimum=maxOf(config.strongMatch,config.clusterThreshold)
  if(best.independent<minimum||best.center<maxOf(minimum,ShortAnswerDisplayReview.SHORT_VERIFICATION_MINIMUM)||
     best.independent-strongest<config.ambiguityMargin||best.center-centerCompetitor<config.ambiguityMargin)return null
  return best
 }

 fun apply(assets:AssetManager,config:SpeakerDecisionConfig,samples:FloatArray,activity:JSONObject,
           vad:JSONArray?,input:JSONArray,pool:KnownIdentityReferences?,cancelled:()->Boolean):Result {
  fun active(){if(cancelled()||Thread.currentThread().isInterrupted)throw InterruptedException("已停止")}
  val notes=linkedMapOf<Int,JSONObject>()
  val queries=plan(input,activity,vad,samples.size,notes)
  val counters=linkedMapOf<String,Int>();var vadCalls=0;var activityCalls=0;var applied=0
  var output:JSONArray?=null
  fun result()=Result(output?:input,JSONObject().put("recognition_only",true).put("learning_allowed",false)
   .put("unknown_rows",notes.size).put("acoustic_core_candidates",queries.size).put("applied_rows",applied)
   .put("quality_vad_calls",vadCalls).put("context_activity_calls",activityCalls).put("embedding_calls",JSONObject(counters))
   .put("confirmed_references",JSONObject(pool?.byIdentity?.mapValues{it.value.size}.orEmpty()))
   .put("tentative_references",JSONObject(pool?.tentativeByIdentity?.mapValues{it.value.size}.orEmpty()))
   .put("rows",JSONArray(notes.values.toList())))
  if(queries.isEmpty())return result()
  if(pool==null||pool.registeredCompetition||pool.byIdentity.size<2){
   queries.forEach{notes.getValue(it.index).put("reason","competition_not_resolved")};return result()
  }
  val extractors=mutableMapOf<String,LocalSpeakerTracker>()
  val cached=mutableMapOf<Pair<String,Span>,FloatArray?>()
  fun embedding(model:String,range:Span):FloatArray? {
   active()
   val key=model to range
   if(cached.containsKey(key))return cached[key]
   if((counters[model]?:0)>=MODEL_BUDGET)return null
   if(!ShortAnswerDisplayReview.usableSpeechWindow(samples,range.start.toInt(),range.end.toInt()))return null
   val extractor=extractors.getOrPut(model){LocalSpeakerTracker(assets,model)}
   counters[model]=(counters[model]?:0)+1
   return extractor.embedding(samples.copyOfRange(range.start.toInt(),range.end.toInt())).also{cached[key]=it}
  }
  fun checkWindow(query:Query,window:Span):Match? {
   val refs=pool.byIdentity.mapValues{(_,items)->references(query,window.size(),pool,items,2)}
   if(refs.values.any{it.size<2})return null
   val pending=pool.tentativeByIdentity.values.flatMap{references(query,window.size(),pool,it,1)}
   val proof=JSONObject()
   var owner:String?=null
   for(model in models){
    val current=embedding(model,window)?:return null
    val referenceVectors=refs.mapValues{(_,items)->items.map{embedding(model,it.crop)?:return null}}
    val veto=pending.map{embedding(model,it.crop)?:return null}
    val ideal=match(current,referenceVectors,veto,config)?:return null
    if(owner!=null&&owner!=ideal.owner)return null
    owner=ideal.owner
    proof.put(model,JSONObject().put("independent",ideal.independent).put("center",ideal.center))
   }
   val id=checkNotNull(owner)
   proof.put("query",window.json()).put("references",JSONArray(refs.getValue(id).map{
    it.crop.json().put("event",it.event.id).put("family",it.event.family.json())
   }))
   return Match(id,proof)
  }
  try{
   QualityVadSession(assets).use{vadSession->
    for(query in queries){
     active()
     val note=notes.getValue(query.index)
     val wave=samples.copyOfRange(query.core.start.toInt(),query.core.end.toInt())
     vadCalls++
     val effective=vadSession.speechSamples(wave,::active)
     note.put("effective_speech_samples",effective)
     if(effective<MINIMUM||effective.toDouble()/wave.size<MIN_SPEECH_FRACTION){note.put("reason","insufficient_effective_voice");continue}
     val ranges=windows(query.core)
     if(ranges.any{range->query.speech.sumOf{it.intersection(range)?.size()?:0L}<MINIMUM}){
      note.put("reason","insufficient_window_voice");continue
     }
     val matches=ranges.mapNotNull{checkWindow(query,it)}
     val speaker=matches.map{it.owner}.distinct().singleOrNull()
     if(matches.size!=ranges.size||speaker==null){note.put("reason","no_two_model_margin_or_references");continue}
     note.put("matches",JSONArray(matches.map{it.proof})).put("suggested_identity",speaker)
     if(!query.allSpeech){note.put("reason","partial_coverage_only");continue}
     activityCalls++
     if(!ShortAnswerDisplayReview.confirmKnownIdentityActivity(assets,config,samples,query.core.start.toInt(),query.core.end.toInt(),::active)){
      note.put("reason","context_activity_not_single");continue
     }
     val changed=output?:JSONArray(input.toString()).also{output=it}
     changed.getJSONObject(query.index).put("stable_speaker_id",speaker)
      .put("speaker_display",SpeakerTranscript.groupName(speaker.substringAfter(':')))
      .put("speaker_identity_provenance",JSONObject().put("method","independent_known_file_identity")
       .put("recognition_only",true).put("learning_allowed",false).put("supported_range",query.core.json()))
     applied++;note.put("reason","applied")
    }
   }
  }finally{extractors.values.forEach{it.close()}}
  return result()
 }
}
