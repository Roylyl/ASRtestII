package org.hotwordtest

import android.content.res.AssetManager
import org.hotwordtest.AcousticEvidenceIndex.Span
import org.json.JSONArray
import org.json.JSONObject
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
 private data class Score(val owner:String,val strongest:Double,val independent:Double,val center:Double)
 private data class Match(val owner:String,val proof:JSONObject)
 private data class PlannedWindow(val span:Span,val comparison:KnownReferencePlan.Comparison)
 private data class Plan(val windows:List<PlannedWindow>,val naturalLength:Long?=null)
 private data class Ready(val query:Query,val speaker:String)
 data class Result(val rows:JSONArray,val diagnostics:JSONObject)
 enum class Mode { B0,P1,P1A,P1B,P1C,P1D,R1,R2;
  val reuseActivity get()=this!=B0
  val deduplicateContexts get()=reuseActivity&&this!=P1A
  val reuseWaveform get()=this!=B0&&this!=P1A&&this!=P1B
  val earlyRelease get()=this==P1D
  val alternatives get()=this==R1||this==R2
  companion object { fun read(value:String?)=entries.firstOrNull{it.name==value}?:B0 }
 }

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

 private fun score(a:FloatArray,b:FloatArray)=a.indices.sumOf{a[it].toDouble()*b[it]}

 private fun match(vector:FloatArray,refs:Map<String,List<FloatArray>>,rivals:List<FloatArray>,
                   config:SpeakerDecisionConfig,reject:(String)->Unit):Score? {
  val scores=refs.map{(id,references)->
   val (x,y)=references.map{score(vector,it) to it}.sortedByDescending{it.first}
   val sum=DoubleArray(vector.size){x.second[it].toDouble()+y.second[it]}
   val norm=sqrt(sum.sumOf{it*it})
   if(norm<=1e-8){reject("audio_quality");return null}
   Score(id,x.first,y.first,sum.indices.sumOf{sum[it]*vector[it]}/norm)
  }
  val best=scores.maxByOrNull{it.independent}?:return null
  val others=scores.filter{it.owner!=best.owner}
  val pending=rivals.maxOfOrNull{score(vector,it)}?:-1.0
  val strongest=maxOf(pending,others.maxOfOrNull{it.strongest}?:-1.0)
  val centerCompetitor=maxOf(strongest,others.maxOfOrNull{it.center}?:-1.0)
  val minimum=maxOf(config.strongMatch,config.clusterThreshold)
  if(best.independent<minimum||best.center<maxOf(minimum,ShortAnswerDisplayReview.SHORT_VERIFICATION_MINIMUM)){
   reject("score_below_gate");return null
  }
  if(best.independent-strongest<config.ambiguityMargin||best.center-centerCompetitor<config.ambiguityMargin){
   reject("ambiguous");return null
  }
  return best
 }

 fun apply(assets:AssetManager,config:SpeakerDecisionConfig,samples:FloatArray,activity:JSONObject,
           vad:JSONArray?,input:JSONArray,pool:KnownIdentityReferences?,cancelled:()->Boolean,
           mode:Mode=Mode.B0):Result {
  fun active(){if(cancelled()||Thread.currentThread().isInterrupted)throw InterruptedException("已停止")}
  val begin=System.nanoTime()
  val stages=linkedMapOf<String,Long>()
  fun <T> timed(stage:String,block:()->T):T {
   val started=System.nanoTime()
   try{return block()}finally{stages[stage]=(stages[stage]?:0L)+System.nanoTime()-started}
  }
  val notes=linkedMapOf<Int,JSONObject>()
  val queries=timed("query_geometry"){plan(input,activity,vad,samples.size,notes)}
  val counters=linkedMapOf<String,Int>()
  val hits=linkedMapOf<String,Int>()
  val scored=mutableSetOf<Int>()
  val compared=mutableSetOf<Int>()
  val ready=mutableListOf<Ready>()
  var vadCalls=0
  var applied=0
  var output:JSONArray?=null
  var activityDiagnostics:JSONObject?=null
  var releasedBeforeActivity=false
  var releaseFailures=0
  fun result()=Result(output?:input,JSONObject().put("mode",mode.name)
   .put("recognition_only",true).put("learning_allowed",false)
   .put("unknown_rows",notes.size).put("acoustic_core_candidates",queries.size).put("applied_rows",applied)
   .put("reference_ready_rows",compared.size).put("scored_rows",scored.size)
   .put("quality_vad_calls",vadCalls).put("context_activity_calls",ready.size)
   .put("embedding_calls",JSONObject(counters)).put("embedding_cache_hits",JSONObject(hits))
   .put("per_model_budget",MODEL_BUDGET)
   .put("stage_ms",JSONObject(stages.mapValues{it.value/1e6})).put("total_ms",(System.nanoTime()-begin)/1e6)
   .put("activity_review",activityDiagnostics?:JSONObject.NULL)
   .put("features_closed_before_activity",releasedBeforeActivity).put("feature_release_failures",releaseFailures)
   .put("confirmed_references",JSONObject(pool?.byIdentity?.mapValues{it.value.size}.orEmpty()))
   .put("tentative_references",JSONObject(pool?.tentativeByIdentity?.mapValues{it.value.size}.orEmpty()))
   .put("reference_inventory_exclusions",JSONObject(pool?.comparisonInventory?.mapValues{JSONObject(it.value.excluded)}.orEmpty()))
   .put("rows",JSONArray(notes.values.toList())))
  if(queries.isEmpty())return result()
  if(pool==null||pool.registeredCompetition||pool.byIdentity.size<2){
   val why=when {
    pool==null -> "missing_provenance"
    pool.registeredCompetition -> "registered_competition"
    else -> "missing_competitor_reference"
   }
   queries.forEach{notes.getValue(it.index).put("reason",why)}
   return result()
  }
  val extractors=mutableMapOf<String,LocalSpeakerTracker>()
  val cached=mutableMapOf<Pair<String,Span>,FloatArray?>()
  val quality=mutableMapOf<Span,Boolean>()
  fun releaseFeatures(){
   val opened=extractors.values.toList()
   extractors.clear()
   for(tracker in opened){
    try{tracker.close()}catch(_:Exception){releaseFailures++}
   }
   cached.clear()
   quality.clear()
  }
  fun embedding(model:String,range:Span,note:JSONObject):FloatArray? {
   active()
   val key=model to range
   if(cached.containsKey(key)){
    hits[model]=(hits[model]?:0)+1
    return cached[key].also{if(it==null)note.put("reason","audio_quality")}
   }
   if((counters[model]?:0)>=MODEL_BUDGET){note.put("reason","model_budget");return null}
   fun usable()=timed("waveform_quality"){ShortAnswerDisplayReview.usableSpeechWindow(samples,range.start.toInt(),range.end.toInt())}
   if(!(if(mode.reuseWaveform)quality.getOrPut(range,::usable)else usable())){
    note.put("reason","audio_quality");return null
   }
   val extractor=extractors.getOrPut(model){timed(model+"_init"){LocalSpeakerTracker(assets,model)}}
   counters[model]=(counters[model]?:0)+1
   return timed(model+"_feature"){extractor.embedding(samples.copyOfRange(range.start.toInt(),range.end.toInt()))}
    .also{cached[key]=it;if(it==null)note.put("reason","audio_quality")}
  }
  val prepared=mutableMapOf<Int,KnownReferencePlan?>()
  fun referencePlan(query:Query,alternatives:Boolean,note:JSONObject):Plan? = timed("reference_plan"){
   val planner=if(mode.reuseWaveform)prepared.getOrPut(query.index){
    KnownReferencePlan.prepare(pool,query.core,query.family,query.track)
   }else KnownReferencePlan.prepare(pool,query.core,query.family,query.track)
   if(planner==null){note.put("reason","missing_provenance");return@timed null}
   val diagnostic=JSONArray()
   fun voiced(range:Span)=query.speech.sumOf{it.intersection(range)?.size()?:0L}>=MINIMUM
   fun attempt(ranges:List<Span>,label:String):List<PlannedWindow>? {
    if(ranges.isEmpty()||ranges.any{!voiced(it)})return null
    val windows=ranges.map{range->
     val possible=planner.atLength(range.size(),alternatives)
     diagnostic.put(JSONObject().put("window",range.json()).put("attempt",label)
      .put("owners",JSONObject(possible.owners.mapValues{it.value.json()})))
     possible.comparison?.let{PlannedWindow(range,it)}
    }
    return if(windows.any{it==null})null else windows.filterNotNull()
   }
   val original=windows(query.core)
   var selected=attempt(original,if(alternatives)"independent_pair" else "original")
   var adapted:Long?=null
   if(selected==null&&alternatives&&mode==Mode.R2){
    for(length in KnownReferencePlan.naturalLengths(query.core)){
     if(length>=original.minOf{it.size()})continue
     val proposal=attempt(KnownReferencePlan.cover(query.core,length),"common_natural_length")
     if(proposal!=null){selected=proposal;adapted=length;break}
    }
   }
   note.put(if(alternatives)"alternative_reference_attempts" else "original_reference_attempts",diagnostic)
   if(selected==null){note.put("reason","missing_competitor_reference");return@timed null}
   note.put("comparison_windows",JSONArray(selected.map{window->
    val comparison=window.comparison
    JSONObject().put("window",window.span.json())
     .put("selected_references",JSONObject(comparison.confirmed.mapValues{(_,refs)->
      JSONArray(refs.map{ref->ref.crop.json().put("event",ref.event.id).put("family",ref.event.family.json())})
     }))
     .put("tentative_vetoes",JSONArray(comparison.tentative.keys.toList()))
     .put("unresolved_tentative_owners",JSONArray(comparison.missingTentative.toList()))
   }))
   note.put("open_set_status","unrepresented_people_not_excluded_by_roster")
   Plan(selected,adapted)
  }
  fun checkWindow(index:Int,window:PlannedWindow,note:JSONObject):Match? {
   val refs=window.comparison.confirmed
   val proof=JSONObject()
   var owner:String?=null
   for(model in models){
    val current=embedding(model,window.span,note)?:return null
    val referenceVectors=refs.mapValues{(_,items)->items.map{embedding(model,it.crop,note)?:return null}}
    val veto=window.comparison.tentative.values.map{embedding(model,it.crop,note)?:return null}
    scored.add(index)
    val ideal=timed("score"){match(current,referenceVectors,veto,config){note.put("reason",it)}}?:return null
    if(owner!=null&&owner!=ideal.owner){note.put("reason","disagreement");return null}
    owner=ideal.owner
    proof.put(model,JSONObject().put("independent",ideal.independent).put("center",ideal.center))
   }
   val id=checkNotNull(owner)
   proof.put("query",window.span.json()).put("references",JSONArray(refs.getValue(id).map{
    it.crop.json().put("event",it.event.id).put("family",it.event.family.json())
   }))
   return Match(id,proof)
  }
  val pending=mutableListOf<Query>()
  try{
   QualityVadSession(assets).use{vadSession->
    fun measure(range:Span):Pair<Int,Int> {
     val wave=samples.copyOfRange(range.start.toInt(),range.end.toInt())
     vadCalls++
     return timed("quality_vad"){vadSession.speechSamples(wave,::active)} to wave.size
    }
    fun verify(query:Query,initial:Plan?){
     active()
     val note=notes.getValue(query.index)
     val (effective,length)=measure(query.core)
     note.put("effective_speech_samples",effective)
     if(effective<MINIMUM||effective.toDouble()/length<MIN_SPEECH_FRACTION){
      note.put("reason","insufficient_effective_voice");return
     }
     val ranges=windows(query.core)
     if(initial==null&&ranges.any{range->query.speech.sumOf{it.intersection(range)?.size()?:0L}<MINIMUM}){
      note.put("reason","insufficient_window_voice");return
     }
     val chosen=initial?:referencePlan(query,false,note)?:return
     compared.add(query.index)
     if(chosen.naturalLength!=null){
      note.put("common_comparison_samples",chosen.naturalLength)
      val effectiveWindows=chosen.windows.map{window->measure(window.span)}
      note.put("window_effective_samples",JSONArray(effectiveWindows.map{it.first}))
      if(effectiveWindows.any{(voiced,length)->voiced.toDouble()/length<MIN_SPEECH_FRACTION}){
       note.put("reason","insufficient_window_voice");return
      }
     }
     val matches=chosen.windows.mapNotNull{checkWindow(query.index,it,note)}
     val speaker=matches.map{it.owner}.distinct().singleOrNull()
     if(matches.size!=chosen.windows.size)return
     if(speaker==null){note.put("reason","disagreement");return}
     note.put("matches",JSONArray(matches.map{it.proof})).put("suggested_identity",speaker)
     if(!query.allSpeech){note.put("reason","partial_coverage_only");return}
     ready.add(Ready(query,speaker))
    }
    for(query in queries){
     if(!mode.alternatives){verify(query,null);continue}
     val old=referencePlan(query,false,notes.getValue(query.index))
     if(old!=null)verify(query,old) else pending.add(query)
    }
    for(query in pending){
     active()
     val note=notes.getValue(query.index)
     if(!query.allSpeech){note.put("reason","partial_coverage_only");continue}
     val alternative=referencePlan(query,true,note)?:continue
     verify(query,alternative)
    }
   }
   if(mode.earlyRelease){
    timed("feature_release"){releaseFeatures();prepared.clear()}
    releasedBeforeActivity=releaseFailures==0
    if(!releasedBeforeActivity)return result()
   }
   val windows=ready.map{KnownActivityReview.Window(it.query.index,it.query.core.start.toInt(),it.query.core.end.toInt())}
   val checked=timed("context_activity"){
    ShortAnswerDisplayReview.confirmKnownIdentityActivities(assets,config,samples,windows,mode.reuseActivity,mode.deduplicateContexts,::active)
   }
   activityDiagnostics=checked.diagnostics()
   for((query,speaker) in ready){
    active()
    val note=notes.getValue(query.index)
    if(query.index !in checked.verified){note.put("reason","context_activity_not_single");continue}
    val changed=output?:JSONArray(input.toString()).also{output=it}
    changed.getJSONObject(query.index).put("stable_speaker_id",speaker)
     .put("speaker_display",SpeakerTranscript.groupName(speaker.substringAfter(':')))
     .put("speaker_identity_provenance",JSONObject().put("method","independent_known_file_identity")
      .put("recognition_only",true).put("learning_allowed",false).put("supported_range",query.core.json()))
    applied++;note.put("reason","applied")
   }
  }finally{timed("feature_release"){releaseFeatures()}}
  return result()
 }
}
