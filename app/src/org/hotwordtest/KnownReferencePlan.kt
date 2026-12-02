package org.hotwordtest

import org.hotwordtest.AcousticEvidenceIndex.Event
import org.hotwordtest.AcousticEvidenceIndex.Original
import org.hotwordtest.AcousticEvidenceIndex.Span
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs

/** Plans read-only comparisons. None of the alternatives represent an extra consumed support. */
internal class KnownReferencePlan private constructor(
 private val source:String,
 private val confirmed:Map<String,Options>,
 private val tentative:Map<String,Options>,
 private val registeredCompetition:Boolean
) {
 data class Reference(val event:Event,val crop:Span)
 data class Comparison(
  val confirmed:Map<String,List<Reference>>,
  val tentative:Map<String,Reference>,
  val missingTentative:Set<String>
 )
 data class OwnerAvailability(
  val required:Int,
  val inventory:Int,
  val availableFamilies:Int,
  val availableLengths:List<Long>,
  val referencePlan:String?,
  val references:List<Reference>,
  val reasons:Map<String,Int>,
  private val source:String
 ) {
  fun json():JSONObject=JSONObject().put("required",required).put("inventory",inventory)
   .put("available_families",availableFamilies).put("available_lengths",JSONArray(availableLengths))
   .put("reference_plan",referencePlan?:JSONObject.NULL).put("reasons",JSONObject(reasons))
   .put("references",JSONArray(references.map{reference->
    JSONObject().put("event",reference.event.id).put("source",source).put("view",reference.event.viewId)
     .put("start_sample",reference.crop.start).put("end_sample",reference.crop.end)
     .put("family_start_sample",reference.event.family.start).put("family_end_sample",reference.event.family.end)
   }))
 }
 data class Assessment(
  val length:Long,
  val comparison:Comparison?,
  val owners:Map<String,OwnerAvailability>,
  val missingConfirmed:Set<String>,
  val missingTentative:Set<String>,
  val registeredCompetition:Boolean
 ) {
  fun json():JSONObject=JSONObject().put("length_samples",length).put("registered_competition",registeredCompetition)
   .put("missing_confirmed",JSONArray(missingConfirmed.toList())).put("missing_tentative",JSONArray(missingTentative.toList()))
   .put("owners",JSONObject(owners.mapValues{it.value.json()}))
 }

 private data class Options(
  val legacy:List<Event>,
  val candidates:List<Event>,
  val inventory:Int,
  val excluded:Map<String,Int>
 )

 fun atLength(length:Long,alternatives:Boolean):Assessment {
  require(length in MINIMUM_LENGTH..MAXIMUM_LENGTH)
  val owners=linkedMapOf<String,OwnerAvailability>()
  val chosen=linkedMapOf<String,List<Reference>>()
  val veto=linkedMapOf<String,Reference>()
  val missing=linkedSetOf<String>()
  val missingTentative=linkedSetOf<String>()
  for((id,options) in confirmed){
   val availability=select(options,length,2,alternatives)
   owners[id]=availability
   if(availability.references.size==2)chosen[id]=availability.references else missing.add(id)
  }
  for((id,options) in tentative){
   val availability=select(options,length,1,alternatives)
   owners[id]=availability
   val single=availability.references.singleOrNull()
   if(single==null)missingTentative.add(id) else veto[id]=single
  }
  val comparison=if(!registeredCompetition&&confirmed.size>=2&&missing.isEmpty())
   Comparison(chosen,veto,missingTentative) else null
  return Assessment(length,comparison,owners,missing,missingTentative,registeredCompetition)
 }

 private fun select(options:Options,length:Long,required:Int,alternatives:Boolean):OwnerAvailability {
  val old=options.legacy.filter{it.span.end-it.span.start>=length}
  val greedy=old.firstOrNull()?.let{nearest->
   if(required==1)listOf(nearest) else old.firstOrNull{it!=nearest&&independent(nearest,it)}?.let{listOf(nearest,it)}
  }
  val inventory=if(alternatives)options.candidates else options.legacy
  val eligible=inventory.filter{it.span.end-it.span.start>=length}
  val pair=greedy?:if(alternatives){
   if(required==1)eligible.firstOrNull()?.let(::listOf) else independentPair(eligible)
  }else null
  val reasons=options.excluded.toMutableMap()
  fun reason(key:String,count:Int=1){if(count>0)reasons[key]=(reasons[key]?:0)+count}
  reason("reference_too_short",inventory.size-eligible.size)
  if(greedy==null&&eligible.size>old.size)reason("family_representative_unavailable",eligible.size-old.size)
  if(pair==null){
   if(required==2)reason("insufficient_independent_families")
   reason("missing_competitor_reference")
  }
  val selected=pair.orEmpty().map{event->
   val start=event.span.start+(event.span.end-event.span.start-length)/2
   Reference(event,Span(start,start+length))
  }
  val selection=when{
   greedy!=null->"legacy"
   pair!=null->"independent_alternative"
   else->null
  }
  return OwnerAvailability(required,options.inventory,eligible.map{it.track to it.original?.family}.distinct().size,
   inventory.map{it.span.end-it.span.start}.distinct().sortedDescending(),selection,selected,reasons,source)
 }

 companion object {
  const val MINIMUM_LENGTH=24_000L
  const val MAXIMUM_LENGTH=48_000L

  fun prepare(pool:KnownIdentityReferences,core:Span,family:Span,track:String):KnownReferencePlan? {
   val original=pool.coordinates.map(core,family)?:return null
   val order=compareBy<Event>{abs(it.span.start+it.span.end-core.start-core.end)}.thenBy{it.id}
   fun filters(event:Event):String? {
    val candidate=event.original?:return "missing_provenance"
    if(event.viewId!=pool.viewId||candidate.recordingId!=original.recordingId||event.track==null)
     return "missing_provenance"
    if(event.track.localId==track||candidate.family.intersects(original.family))return "query_family_or_track_conflict"
    return null
   }
   fun option(id:String,legacy:List<Event>):Options {
    val catalog=pool.comparisonInventory.getValue(id)
    val exclusions=catalog.excluded.toMutableMap()
    val candidates=catalog.candidates.sortedWith(order).filter{event->
     val reason=filters(event)
     if(reason!=null)exclusions[reason]=(exclusions[reason]?:0)+1
     reason==null
    }
    val legacyIds=legacy.mapTo(hashSetOf()){it.id}
    return Options(candidates.filter{it.id in legacyIds},candidates,catalog.candidates.size+catalog.excluded.values.sum(),exclusions)
   }
   return KnownReferencePlan(pool.coordinates.source,pool.byIdentity.mapValues{(id,old)->option(id,old)},
    pool.tentativeByIdentity.mapValues{(id,old)->option(id,old)},pool.registeredCompetition)
  }

  private fun independent(a:Event,b:Event):Boolean {
   val left=a.original?:return false
   val right=b.original?:return false
   return a.track!=null&&b.track!=null&&a.track!=b.track&&independent(left,right)
  }

  private fun independent(a:Original,b:Original)=a.recordingId==b.recordingId&&!a.family.intersects(b.family)

  private fun independentPair(eligible:List<Event>):List<Event>? {
   for(i in eligible.indices)for(j in i+1 until eligible.size){
    val a=eligible[i];val b=eligible[j]
    if(independent(a,b))return listOf(a,b)
   }
   return null
  }

  fun naturalLengths(core:Span):List<Long> = listOf(MAXIMUM_LENGTH,40_000L,32_000L,MINIMUM_LENGTH)
   .filter{it<=core.end-core.start}

  /** Natural adjacent windows with a shared tail only when needed to avoid dropping speech. */
  fun cover(core:Span,length:Long):List<Span> {
   if(length !in MINIMUM_LENGTH..MAXIMUM_LENGTH||length>core.end-core.start)return emptyList()
   val result=mutableListOf<Span>()
   val lastStart=core.end-length
   var start=core.start
   while(start<lastStart){
    result.add(Span(start,start+length))
    start+=length
   }
   result.add(Span(lastStart,core.end))
   return result
  }
 }
}
