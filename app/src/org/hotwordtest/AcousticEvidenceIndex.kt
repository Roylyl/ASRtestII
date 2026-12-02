package org.hotwordtest

import org.json.JSONArray
import org.json.JSONObject

/** Untruncated task-scoped support claims. A claim is evidence, not a speaker verdict. */
internal class AcousticEvidenceIndex(initial: Iterable<Event> = emptyList()) {
 data class Span(val start: Long, val end: Long) {
  init { require(start >= 0 && end > start) }
  fun intersects(other: Span) = start < other.end && other.start < end
  fun contains(other: Span) = start <= other.start && other.end <= end
 }

 /** An original span is supplied only when the raw source and coordinate mapping are verified. */
 data class Original(val recordingId: String, val family: Span, val span:Span=family) {
  init { require(recordingId.isNotBlank()&&family.contains(span)) }
 }

 data class Track(val viewId: String, val window: Span, val localId: String) {
  init { require(viewId.isNotBlank() && localId.isNotBlank()) }
 }

 enum class OwnerKind { LONG_CANDIDATE, SHORT_CANDIDATE, IDENTITY }
 data class Owner(val id: String, val kind: OwnerKind) {
  init { require(id.isNotBlank()) }
 }

 enum class Stage { COMPARE_ONLY, TENTATIVE, CONFIRMED }
 enum class Use { COMPARISON, RESERVED, INDEPENDENT, REPLAY, CONTESTED }

 data class Event(
  val id: String,
  val owner: Owner,
  val viewId: String,
  val span: Span,
  val family: Span,
  val track: Track?,
  val stage: Stage,
  val original: Original? = null
 ) {
  init {
   require(id.isNotBlank() && viewId.isNotBlank() && family.contains(span))
   require(track == null || (track.viewId == viewId && track.window.contains(span)))
   require(stage != Stage.CONFIRMED || owner.kind == OwnerKind.IDENTITY)
   require(stage != Stage.TENTATIVE || owner.kind != OwnerKind.IDENTITY)
  }
 }

 data class Conflict(val left: Event, val right: Event) {
  val actualSampleOverlap:Boolean get() {
   if(left.viewId==right.viewId&&left.span.intersects(right.span))return true
   val a=left.original?:return false
   val b=right.original?:return false
   return a.recordingId==b.recordingId&&a.span.intersects(b.span)
  }
 }
 data class Audit(val use: Map<String, Use>, val conflicts: List<Conflict>)
 private val records = linkedMapOf<String, Event>()

 init { initial.forEach(::record) }

 fun record(event: Event) {
  val previous = records[event.id]
  require(previous == null || previous == event) { "声学事件ID与已记录证据冲突" }
  if (previous == null) records[event.id] = event
 }

 fun promote(candidate: Owner, identity: Owner) {
  require(candidate.kind != OwnerKind.IDENTITY && identity.kind == OwnerKind.IDENTITY)
  records.replaceAll { _, event ->
   if (event.owner == candidate && event.stage == Stage.TENTATIVE)
    event.copy(owner = identity, stage = Stage.CONFIRMED)
   else event
  }
 }

 fun cancel(candidate: Owner) {
  require(candidate.kind != OwnerKind.IDENTITY)
  records.values.removeAll { it.owner == candidate && it.stage == Stage.TENTATIVE }
 }

 fun snapshot(): List<Event> = records.values.toList()

 fun audit(): Audit {
  val claims = records.values.filter { it.stage != Stage.COMPARE_ONLY }
  val neighbours = claims.associate { it.id to sortedSetOf<String>() }
  fun index(groups: Collection<List<Event>>, range: (Event) -> Span) {
   for (events in groups) {
    val active = mutableListOf<Event>()
    for (event in events.sortedWith(compareBy({ range(it).start }, { it.id }))) {
     val start = range(event).start
     active.removeAll { range(it).end <= start }
     for (past in active) {
      neighbours.getValue(event.id).add(past.id)
      neighbours.getValue(past.id).add(event.id)
     }
     active.add(event)
    }
   }
  }
  index(claims.groupBy { it.viewId }.values) { it.family }
  index(claims.filter { it.original != null }.groupBy { checkNotNull(it.original).recordingId }.values) {
   checkNotNull(it.original).family
  }
  val conflicts = mutableListOf<Conflict>()
  val contested = hashSetOf<String>()
  for (event in claims.sortedBy { it.id }) {
   for (otherId in neighbours.getValue(event.id).filter { it > event.id }) {
    val other = records.getValue(otherId)
    if (event.owner == other.owner) continue
    conflicts.add(Conflict(event, other))
    contested.add(event.id)
    contested.add(otherId)
   }
  }
  val selected = hashSetOf<String>()
  val use = linkedMapOf<String, Use>()
  // Prefer confirmed supports over pending reservations, independently of capture order.
  val stableOrder = compareByDescending<Event> { it.stage.ordinal }.thenBy { it.span.start }.thenBy { it.id }
  for (event in records.values.sortedWith(stableOrder)) {
   use[event.id] = when {
    event.stage == Stage.COMPARE_ONLY -> Use.COMPARISON
    event.id in contested -> Use.CONTESTED
    neighbours.getValue(event.id).any { it in selected } -> Use.REPLAY
    else -> {
     selected.add(event.id)
     if (event.stage == Stage.CONFIRMED) Use.INDEPENDENT else Use.RESERVED
    }
   }
  }
  return Audit(use, conflicts)
 }
}

/** Geometry only. Re-extracting a reference can never reserve or consume a support. */
internal class KnownIdentityReferences private constructor(
 val viewId:String,
 val coordinates:FileSourceIdentity.OriginalCoordinates,
 val byIdentity:Map<String,List<AcousticEvidenceIndex.Event>>,
 val tentativeByIdentity:Map<String,List<AcousticEvidenceIndex.Event>>,
 val comparisonInventory:Map<String,ComparisonInventory>,
 val registeredCompetition:Boolean
) {
 data class ComparisonInventory(val candidates:List<AcousticEvidenceIndex.Event>,val excluded:Map<String,Int>)

 companion object {
  private data class Activity(val span:AcousticEvidenceIndex.Span,val track:AcousticEvidenceIndex.Track)

  /** Use the full raw activity and evidence snapshots. The diagnostic probe arrays are truncated. */
  fun from(index:AcousticEvidenceIndex,coordinates:FileSourceIdentity.OriginalCoordinates,
           activity:JSONObject,registeredCompetition:Boolean=false):KnownIdentityReferences? {
   val view=FileSourceIdentity.diagnosticId(coordinates.source)?:return null
   if(activity.optString("source")!=coordinates.source)return null
   val rows=activity.optJSONArray("activities")?:return null
   val overlaps=activity.optJSONArray("predicted_overlap")?:return null
   val protection=activity.optJSONArray("protected_intervals")?:return null
   fun span(row:JSONObject,start:String="start_sample",end:String="end_sample"):AcousticEvidenceIndex.Span? {
    val a=row.optLong(start,-1);val b=row.optLong(end,-1)
    return if(a<0||b<=a||b>coordinates.pcmSamples)null else AcousticEvidenceIndex.Span(a,b)
   }
   fun spans(input:JSONArray):List<AcousticEvidenceIndex.Span>? {
    return List(input.length()){i->span(input.optJSONObject(i)?:return null)?:return null}
   }
   val forbidden=(spans(overlaps)?:return null)+(spans(protection)?:return null)
   val activityRows=List(rows.length()){i->
    val row=rows.optJSONObject(i)?:return null
    val area=span(row)?:return null
    val window=span(row,"analysis_window_start","analysis_window_end")?:return null
    val local=row.optString("local_track")
    if(local.isBlank()||!window.contains(area))return null
    Activity(area,AcousticEvidenceIndex.Track(view,window,local))
   }
   val families=activityRows.groupBy{it.track}.mapValues{(track,rows)->
    val blocked=(forbidden+activityRows.filter{it.track!=track}.map{it.span})
     .filter{it.intersects(track.window)}.sortedBy{it.start}
    val clean=mutableListOf<AcousticEvidenceIndex.Span>()
    for(row in rows){
     var start=row.span.start
     for(wall in blocked){
      if(wall.start>=row.span.end)break
      if(wall.end<=start)continue
      if(start<wall.start)clean.add(AcousticEvidenceIndex.Span(start,wall.start))
      start=maxOf(start,wall.end)
     }
     if(start<row.span.end)clean.add(AcousticEvidenceIndex.Span(start,row.span.end))
    }
    // A run may bridge the analyzer's existing same-track silence gap, never a blocked gap.
    val runs=mutableListOf<AcousticEvidenceIndex.Span>()
    for(part in clean.sortedBy{it.start}){
     val previous=runs.lastOrNull()
     if(previous!=null&&part.start-previous.end<=SpeechEvidence.RATE&&
        blocked.none{it.start<part.start&&previous.end<it.end}){
      runs[runs.lastIndex]=AcousticEvidenceIndex.Span(previous.start,maxOf(previous.end,part.end))
     }else runs.add(part)
    }
    runs
   }
   fun recoveryEvent(event:AcousticEvidenceIndex.Event):AcousticEvidenceIndex.Event? {
    val track=event.track?:return null
    val original=event.original?:return null
    if(event.viewId!=view||coordinates.map(event.span,event.family)!=original)return null
    val run=families[track]?.firstOrNull{it.contains(event.span)}?:return null
    // Long supports originally stored only their own window. Merge the actual activity run
    // into the comparison family so neighbouring crops of one turn cannot cast separate votes.
    val family=AcousticEvidenceIndex.Span(minOf(event.family.start,run.start),maxOf(event.family.end,run.end))
    return event.copy(family=family,original=coordinates.map(event.span,family)?:return null)
   }
   val events=index.snapshot()
   val usable=events.mapNotNull(::recoveryEvent).associateBy{it.id}
   val audit=AcousticEvidenceIndex(events.map{usable[it.id]?:it}).audit()
   val conflictReasons=mutableMapOf<String,String>()
   for(conflict in audit.conflicts){
    val reason=if(conflict.actualSampleOverlap)"cross_owner_sample_conflict" else "family_only_conflict"
    for(event in listOf(conflict.left,conflict.right)){
     if(conflictReasons[event.id]!="cross_owner_sample_conflict")conflictReasons[event.id]=reason
    }
   }
   val order=compareBy<AcousticEvidenceIndex.Event>({it.span.start},{it.span.end},{it.id})
   val confirmed=linkedMapOf<String,MutableList<AcousticEvidenceIndex.Event>>()
   val tentative=linkedMapOf<String,MutableList<AcousticEvidenceIndex.Event>>()
   val alternatives=linkedMapOf<String,MutableList<AcousticEvidenceIndex.Event>>()
   val exclusions=linkedMapOf<String,MutableMap<String,Int>>()
   for(event in events){
    val (id,legacy,admitted)=when(event.stage){
     AcousticEvidenceIndex.Stage.CONFIRMED->Triple("anonymous:"+event.owner.id,confirmed,AcousticEvidenceIndex.Use.INDEPENDENT)
     AcousticEvidenceIndex.Stage.TENTATIVE->Triple(event.owner.kind.name+":"+event.owner.id,tentative,AcousticEvidenceIndex.Use.RESERVED)
     AcousticEvidenceIndex.Stage.COMPARE_ONLY->continue
    }
    val refs=legacy.getOrPut(id,::mutableListOf)
    val comparisons=alternatives.getOrPut(id,::mutableListOf)
    val candidate=usable[event.id]
    val use=audit.use[event.id]
    if(use==admitted)candidate?.let(refs::add)
    // REPLAY never changes the consumption audit. Its conflicting neighbours are already
    // quarantined, and the query planner can select only a disjoint pair from this inventory.
    val reason=conflictReasons[event.id]?:when{
     candidate==null->"missing_provenance"
     use==admitted||use==AcousticEvidenceIndex.Use.REPLAY->null
     else->"missing_provenance"
    }
    if(reason==null)comparisons.add(checkNotNull(candidate))
    else exclusions.getOrPut(id,::linkedMapOf).let{it[reason]=(it[reason]?:0)+1}
   }
   return KnownIdentityReferences(view,coordinates,confirmed.mapValues{it.value.sortedWith(order)},
    tentative.mapValues{it.value.sortedWith(order)},alternatives.mapValues{(id,candidates)->
     ComparisonInventory(candidates.sortedWith(order),exclusions[id]?.toMap().orEmpty())
    },registeredCompetition)
  }
 }
}
