package org.hotwordtest

import org.hotwordtest.AcousticEvidenceIndex.Span
import org.hotwordtest.AcousticEvidenceIndex.Track
import kotlin.math.sqrt

/** Acoustic-only whole-recording prototype. Its labels have no relationship to existing S IDs. */
internal object AcousticConstraintGrouping {
 data class Activity(val track: Track, val span: Span) {
  init { require(track.window.contains(span)) }
 }
 data class Anchor(val eventId: String, val model: String, val embedding: List<Float>)
 enum class Status { NO_ACTIVITY, UNRESOLVED, SINGLE, OVERLAP }
 data class Slice(val span: Span, val status: Status, val identities: Set<Int>, val tracks: Set<Track>)
 data class Result(
  val timeline: List<Slice>,
  val independentAnchors: Int,
  val competingTrackPairs: Int,
  val joinedComponents: Int
 )
 private data class Pairing(val left: Int, val right: Int, val score: Double)

 fun group(
  viewId: String,
  samples: Long,
  activities: List<Activity>,
  supports: AcousticEvidenceIndex,
  anchors: List<Anchor>,
  strongMatch: Double,
  ambiguityMargin: Double,
  limitToAnchorCoverage:Boolean=false
 ): Result {
  require(viewId.isNotBlank() && samples > 0)
  require(strongMatch in 0.0..1.0 && ambiguityMargin in 0.0..1.0)
  require(activities.all { it.track.viewId == viewId && it.span.end <= samples })
  val tracks = activities.map { it.track }.distinct().sortedWith(
   compareBy<Track>({ it.window.start }, { it.window.end }, { it.localId }))
  val positions = tracks.withIndex().associate { it.value to it.index }
  val byTrack = activities.groupBy { it.track }
  val events = supports.snapshot().associateBy { it.id }
  val ownership = supports.audit().use
  require(anchors.map { it.eventId }.distinct().size == anchors.size)
  val accepted = anchors.filter { anchor ->
   val event = checkNotNull(events[anchor.eventId]) { "声纹锚点没有原音来源" }
   ownership[anchor.eventId] == AcousticEvidenceIndex.Use.INDEPENDENT &&
    event.viewId == viewId && event.track in positions &&
    byTrack[event.track].orEmpty().any { it.span.contains(event.span) }
  }
  val references = accepted.groupBy { checkNotNull(events.getValue(it.eventId).track) }
  val vectors = accepted.associateWith { anchor ->
   require(anchor.model.isNotBlank() && anchor.embedding.isNotEmpty() && anchor.embedding.all(Float::isFinite))
   val norm = sqrt(anchor.embedding.sumOf { it.toDouble() * it })
   require(norm > 0)
   anchor.embedding.map { it / norm }
  }
  fun similarity(a: Anchor, b: Anchor): Double {
   if (a.model != b.model || a.embedding.size != b.embedding.size) return -1.0
   val left = vectors.getValue(a)
   val right = vectors.getValue(b)
   return left.indices.sumOf { left[it] * right[it] }
  }
  val coherent = tracks.map { track ->
   val refs = references[track].orEmpty()
   refs.isNotEmpty() && refs.indices.all { i ->
    (i + 1 until refs.size).all { j -> similarity(refs[i], refs[j]) >= strongMatch }
   }
  }
  val cannotLink = Array(tracks.size) { hashSetOf<Int>() }
  var competing = 0
  for (viewTracks in tracks.groupBy { it.window }.values) {
   for ((i, a) in viewTracks.withIndex()) for (j in i + 1 until viewTracks.size) {
    val b = viewTracks[j]
    if (byTrack.getValue(a).any { left ->
      byTrack.getValue(b).any { left.span.intersects(it.span) }
     }) {
     val left = positions.getValue(a)
     val right = positions.getValue(b)
     cannotLink[left].add(right)
     cannotLink[right].add(left)
     competing++
    }
   }
  }
  val scores = Array(tracks.size) { mutableMapOf<Int, Double>() }
  val pairs = mutableListOf<Pairing>()
  val anchored = tracks.indices.filter { coherent[it] }
  for ((offset, i) in anchored.withIndex()) for (next in offset + 1 until anchored.size) {
   val j = anchored[next]
   if (j in cannotLink[i]) continue
   val score = references.getValue(tracks[i]).minOf { left ->
    references.getValue(tracks[j]).minOf { right -> similarity(left, right) }
   }
   if (score < strongMatch) continue
   scores[i][j] = score
   scores[j][i] = score
   pairs.add(Pairing(i, j, score))
  }

  fun hasCompetingMatch(first: Int, second: Int, score: Double) = scores[first].any { (other, rivalScore) ->
   other != second && other !in scores[second] && score - rivalScore < ambiguityMargin
  }
  val components = Array(tracks.size) { linkedSetOf(it) }
  val owners = IntArray(tracks.size) { it }
  var joined = 0
  for (pair in pairs.sortedWith(compareByDescending<Pairing> { it.score }.thenBy { it.left }.thenBy { it.right })) {
   val i = owners[pair.left]
   val j = owners[pair.right]
   if (i == j || hasCompetingMatch(pair.left, pair.right, pair.score) ||
    hasCompetingMatch(pair.right, pair.left, pair.score)) continue
   val a = components[i]
   val b = components[j]
   if (a.any { left -> b.any { right -> right in cannotLink[left] || right !in scores[left] } }) continue
   b.forEach { owners[it] = i }
   a.addAll(b)
   b.clear()
   joined++
  }
  val identities = mutableMapOf<Track, Int>()
  components.filter { component ->
   component.isNotEmpty() && component.all { coherent[it] } &&
    component.sumOf { references.getValue(tracks[it]).size } >= 2
  }.sortedBy { it.min() }.forEachIndexed { i, component ->
   component.forEach { identities[tracks[it]] = i + 1 }
  }

  val boundaries = sortedMapOf<Long, MutableList<Pair<Track, Int>>>()
  boundaries[0] = mutableListOf()
  boundaries[samples] = mutableListOf()
  for (activity in activities) {
   boundaries.getOrPut(activity.span.start, ::mutableListOf).add(activity.track to 1)
   boundaries.getOrPut(activity.span.end, ::mutableListOf).add(activity.track to -1)
  }
  val supportedSpans=references.mapValues{(_,items)->items.map{events.getValue(it.eventId).span}}
  if(limitToAnchorCoverage)for(span in supportedSpans.values.flatten()){
   boundaries.getOrPut(span.start,::mutableListOf)
   boundaries.getOrPut(span.end,::mutableListOf)
  }
  val active = linkedMapOf<Track, Int>()
  val timeline = mutableListOf<Slice>()
  var previous = 0L
  for ((time, updates) in boundaries) {
   if (time > previous) {
    val present = active.keys.toSet()
    val ids = present.mapNotNull { identities[it] }.toSet()
    val simultaneous = present.groupBy { it.window }.values.any { it.size > 1 }
    val slice=Span(previous,time)
    val locallySupported=!limitToAnchorCoverage||present.all{track->
     supportedSpans[track].orEmpty().any{it.contains(slice)}
    }
    val status = when {
     present.isEmpty() -> Status.NO_ACTIVITY
     simultaneous -> Status.OVERLAP
     ids.size == 1 && locallySupported && present.all { it in identities } -> Status.SINGLE
     else -> Status.UNRESOLVED
    }
    timeline.add(Slice(slice,status,if(limitToAnchorCoverage&&status!=Status.SINGLE)emptySet() else ids,present))
   }
   for ((track, delta) in updates) {
    val next = (active[track] ?: 0) + delta
    if (next == 0) active.remove(track) else active[track] = next
   }
   previous = time
  }
  return Result(timeline, accepted.size, competing, joined)
 }
}
