package org.hotwordtest

import org.hotwordtest.AcousticEvidenceIndex.Event
import org.hotwordtest.AcousticEvidenceIndex.Owner
import org.hotwordtest.AcousticEvidenceIndex.OwnerKind
import org.hotwordtest.AcousticEvidenceIndex.Span
import org.hotwordtest.AcousticEvidenceIndex.Stage
import org.hotwordtest.AcousticEvidenceIndex.Track
import org.json.JSONArray
import org.json.JSONObject

private fun span(a:Long,b:Long)=Span(a*1000,b*1000)

private class Fixture {
 val raw="pcm16le-original-v1:"+"a".repeat(64)
 val view="pcm-f32le-16000-v1:"+"b".repeat(64)
 val source="$view:$raw:fixture"
 val coordinates=checkNotNull(FileSourceIdentity.OriginalCoordinates.verified(source,
  WavReader.Decoded(FloatArray(1_000_000),16_000,1,1_000_000,false,raw)))
 private val activity=JSONArray()
 private val seen=hashSetOf<Pair<String,Span>>()
 val events=mutableListOf<Event>()

 fun add(id:String,owner:String,span:Span,track:String=id,rawActivity:Span=span,family:Span=span,
         stage:Stage=Stage.CONFIRMED,otherView:Boolean=false){
  if(seen.add(track to rawActivity))activity.put(JSONObject().put("start_sample",rawActivity.start)
   .put("end_sample",rawActivity.end).put("analysis_window_start",0).put("analysis_window_end",1_000_000)
   .put("local_track",track))
  val eventView=if(otherView)"other-view" else view
  val original=coordinates.map(span,family)
  events.add(Event(id,Owner(owner,if(stage==Stage.CONFIRMED)OwnerKind.IDENTITY else OwnerKind.SHORT_CANDIDATE),
   eventView,span,family,Track(eventView,Span(0,1_000_000),track),stage,original))
 }

 fun references(order:List<Event> = events,registered:Boolean=false):KnownIdentityReferences {
  val index=AcousticEvidenceIndex(order)
  val pool=checkNotNull(KnownIdentityReferences.from(index,coordinates,JSONObject().put("source",source)
   .put("activities",activity).put("predicted_overlap",JSONArray()).put("protected_intervals",JSONArray()),registered))
  check(index.snapshot()==order)
  return pool
 }
}

private val query=Span(800_000,841_600)
private fun planned(pool:KnownIdentityReferences)=checkNotNull(KnownReferencePlan.prepare(pool,query,span(799,842),"query"))

fun main(){
 val members=Fixture().apply{
  add("early-short","S1",span(10,34),"first-family",span(10,81))
  add("later-long","S1",span(34,81),"first-family",span(10,81))
  add("independent","S1",span(100,148))
  add("competitor-a","S2",span(180,227))
  add("competitor-b","S2",span(260,306))
  add("unavailable-pending","pending",span(330,341),stage=Stage.TENTATIVE)
 }
 val pool=members.references()
 check(pool.byIdentity.getValue("anonymous:S1").map{it.id}.toSet()==setOf("early-short","independent"))
 check(pool.comparisonInventory.getValue("anonymous:S1").candidates.map{it.id}.toSet()==setOf("early-short","later-long","independent"))
 val baseline=planned(pool).atLength(41_600,false)
 check(baseline.comparison==null&&baseline.missingConfirmed==setOf("anonymous:S1"))
 val repaired=planned(pool).atLength(41_600,true)
 val comparison=checkNotNull(repaired.comparison)
 check(comparison.confirmed.getValue("anonymous:S1").map{it.event.id}.toSet()==setOf("later-long","independent"))
 check(comparison.missingTentative==setOf("SHORT_CANDIDATE:pending")&&comparison.tentative.isEmpty())
 check(repaired.owners.getValue("anonymous:S1").reasons.getValue("family_representative_unavailable")==1)
 check(repaired.owners.getValue("anonymous:S2").referencePlan=="legacy")

 val crossed=Fixture().apply{
  add("wide","S1",span(100,145),family=span(90,400))
  add("left","S1",span(170,218))
  add("right","S1",span(270,318))
  add("competitor-a","S2",span(440,487))
  add("competitor-b","S2",span(520,566))
 }
 for(order in listOf(crossed.events,crossed.events.reversed())){
  val original=planned(crossed.references(order)).atLength(41_600,false)
  val fallback=checkNotNull(planned(crossed.references(order)).atLength(41_600,true).comparison)
  check(original.missingConfirmed==setOf("anonymous:S1"))
  check(fallback.confirmed.getValue("anonymous:S1").map{it.event.id}==listOf("right","left"))
 }

 val durations=Fixture().apply{
  add("available-a","S1",span(10,58))
  add("available-b","S1",span(80,128))
  add("short-a","S2",span(170,194))
  add("short-b","S2",span(230,254))
 }
 val shape=planned(durations.references())
 val equalLength=KnownReferencePlan.naturalLengths(query).first{shape.atLength(it,true).comparison!=null}
 check(equalLength==24_000L)
 val natural=KnownReferencePlan.cover(query,equalLength)
 check(natural==listOf(Span(800_000,824_000),Span(817_600,841_600)))
 check(KnownReferencePlan.cover(query,23_999).isEmpty())
 check(planned(durations.references(registered=true)).atLength(equalLength,true).comparison==null)

 val conflicts=Fixture().apply{
  add("shared-a","S1",span(10,40),"shared",span(10,60))
  add("shared-b","S2",span(20,50),"shared",span(10,60))
  add("family-a","S1",span(100,130),family=span(100,190))
  add("family-b","S2",span(160,190))
  add("unverified-view","S3",span(230,280),otherView=true)
 }
 val guards=planned(conflicts.references()).atLength(24_000,true)
 check(guards.comparison==null&&guards.missingConfirmed==setOf("anonymous:S1","anonymous:S2","anonymous:S3"))
 for(id in listOf("anonymous:S1","anonymous:S2")){
  val reasons=guards.owners.getValue(id).reasons
  check(reasons["cross_owner_sample_conflict"]==1&&reasons["family_only_conflict"]==1)
 }
 check(guards.owners.getValue("anonymous:S3").reasons["missing_provenance"]==1)
 val excludedSameTrack=checkNotNull(KnownReferencePlan.prepare(pool,query,span(799,842),"first-family"))
 check(excludedSameTrack.atLength(24_000,true).owners.getValue("anonymous:S1").reasons["query_family_or_track_conflict"]==2)
 println("PASS exact reference planning, same-family alternatives, duration coverage, and unknown competition")
}
