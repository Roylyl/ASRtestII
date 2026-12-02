package org.hotwordtest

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
