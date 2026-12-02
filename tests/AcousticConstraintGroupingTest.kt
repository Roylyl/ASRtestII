package org.hotwordtest

import org.hotwordtest.AcousticEvidenceIndex.Event
import org.hotwordtest.AcousticEvidenceIndex.Original
import org.hotwordtest.AcousticEvidenceIndex.Owner
import org.hotwordtest.AcousticEvidenceIndex.OwnerKind
import org.hotwordtest.AcousticEvidenceIndex.Span
import org.hotwordtest.AcousticEvidenceIndex.Stage
import org.hotwordtest.AcousticEvidenceIndex.Track
import org.hotwordtest.AcousticEvidenceIndex.Use
import org.hotwordtest.AcousticConstraintGrouping.Activity
import org.hotwordtest.AcousticConstraintGrouping.Anchor
import org.hotwordtest.AcousticConstraintGrouping.Status

fun main() {
 val long = Owner("candidate-1", OwnerKind.LONG_CANDIDATE)
 val short = Owner("candidate-1", OwnerKind.SHORT_CANDIDATE)
 val voice = Owner("recognized-1", OwnerKind.IDENTITY)
 val competing = Owner("recognized-2", OwnerKind.IDENTITY)
 val region = Span(12, 28)
 val crossView = Event("first", long, "full", region, region, null, Stage.TENTATIVE, Original("A", region))
 val review = Event("second", short, "shifted", Span(30, 34), Span(30, 34), null,
  Stage.TENTATIVE, Original("A", Span(20, 22)))
 val observation = crossView.copy(id = "compare", owner = competing, stage = Stage.COMPARE_ONLY)
 for (records in listOf(listOf(crossView, review), listOf(review, crossView))) {
  val index = AcousticEvidenceIndex(records)
  check(index.audit().use == mapOf("first" to Use.CONTESTED, "second" to Use.CONTESTED))
  check(index.audit().conflicts.single().left.id == "first")
  check(AcousticEvidenceIndex(index.snapshot()).audit() == index.audit())
  index.record(observation)
  index.cancel(short)
  index.promote(long, voice)
  check(index.audit().use == mapOf("first" to Use.INDEPENDENT, "compare" to Use.COMPARISON))
  val original = index.snapshot().first { it.id == "first" }
  index.record(original.copy(id = "repeat", original = null))
  index.record(Event("neighbour", competing, "full", Span(28, 32), Span(28, 32), null, Stage.CONFIRMED))
  check(index.audit().use == mapOf("first" to Use.INDEPENDENT, "repeat" to Use.REPLAY,
   "neighbour" to Use.INDEPENDENT, "compare" to Use.COMPARISON))
 }

 val isolated = (0..2).map { Track("view", Span(it * 20L, it * 20L + 20), "local-0") }
 fun event(i: Int, track: Track, bounds: Span = Span(i * 20L, i * 20L + 10)) =
  Event("a-$i", Owner("previous-$i", OwnerKind.IDENTITY), track.viewId, bounds, bounds, track, Stage.CONFIRMED)
 val samples = listOf(listOf(1f, 0f), listOf(0.7f, 0.7f), listOf(0f, 1f))
 val activities = isolated.map { Activity(it, it.window) }
 val anchors = samples.mapIndexed { i, vector -> Anchor("a-$i", "voice-model", vector) }
 val index = AcousticEvidenceIndex(isolated.mapIndexed { i, track -> event(i, track) })
 val strict = AcousticConstraintGrouping.group("view", 60, activities, index, anchors, 0.7, 0.0)
 check(strict.joinedComponents == 1)
 check(strict.timeline.map { it.status } == listOf(Status.SINGLE, Status.SINGLE, Status.UNRESOLVED))
 check(strict == AcousticConstraintGrouping.group("view", 60, activities.reversed(), AcousticEvidenceIndex(index.snapshot().reversed()), anchors.reversed(), 0.7, 0.0))
 val guarded = AcousticConstraintGrouping.group("view", 60, activities, index, anchors, 0.7, 0.05)
 check(guarded.joinedComponents == 0 && guarded.timeline.all { it.status == Status.UNRESOLVED })
 val local=AcousticConstraintGrouping.group("view",60,activities,index,anchors,0.7,0.0,limitToAnchorCoverage=true)
 check(local.timeline.filter{it.status==Status.SINGLE}.map{it.span}==listOf(Span(0,10),Span(20,30)))
 check(local.timeline.filter{it.status==Status.UNRESOLVED}.all{it.identities.isEmpty()})
 val familyA=crossView.copy(original=Original("A",Span(12,28),Span(12,20)))
 val familyB=review.copy(original=Original("A",Span(12,28),Span(20,22)))
 check(!AcousticEvidenceIndex(listOf(familyA,familyB)).audit().conflicts.single().actualSampleOverlap)
 check(AcousticEvidenceIndex(listOf(familyA,familyB.copy(original=Original("A",Span(12,28),Span(19,22)))))
  .audit().conflicts.single().actualSampleOverlap)
 val window = Span(0, 60)
 val left = Track("view", window, "first")
 val right = Track("view", window, "second")
 val sharing = listOf(Activity(left, Span(0, 40)), Activity(right, Span(20, 60)))
 val sameVector = listOf(anchors[0], Anchor("a-1", "voice-model", samples[0]))
 val conflict = AcousticConstraintGrouping.group("view", 60, sharing,
  AcousticEvidenceIndex(listOf(event(0, left), event(1, right, Span(45, 59)))), sameVector, 0.7, 0.05)
 check(conflict.competingTrackPairs == 1 && conflict.joinedComponents == 0)
 check(conflict.timeline.map { it.status } == listOf(Status.UNRESOLVED, Status.OVERLAP, Status.UNRESOLVED))
 check(conflict.timeline[1].tracks == setOf(left, right))
 println("PASS acoustic evidence ownership, half-open ranges, and conservative whole-recording grouping")
}
