package org.hotwordtest

import org.json.JSONArray
import org.json.JSONObject

object LiveDeferredSpeakerReplayTest {
 @JvmStatic fun main(args:Array<String>){
  val fresh=LiveDeferredSpeakerReplay.Label("anonymous:S1","说话人1")
  val old=LiveDeferredSpeakerReplay.Label("anonymous:S3","说话人3")
  val other=LiveDeferredSpeakerReplay.Label("anonymous:S2","说话人2")
  val row=JSONObject().put("stable_speaker_id",fresh.key).put("speaker_display",fresh.text)
  val support=JSONArray().put(window(0,40)).put(window(40,100))
  val provenance=JSONObject().put("method","pure_activity_voice_evidence").put("supports",support)
  row.put("speaker_identity_provenance",provenance)
  check(LiveDeferredSpeakerReplay.verifiedLabel(row,0,100)==fresh)
  check(LiveDeferredSpeakerReplay.verifiedLabel(row,0,110)==null)
  provenance.put("supports",JSONArray().put(window(0,40)).put(window(41,100)))
  check(LiveDeferredSpeakerReplay.verifiedLabel(row,0,100)==null)
  provenance.put("supports",support).put("method","matching_confirmed_neighbors_same_raw_track")
  check(LiveDeferredSpeakerReplay.verifiedLabel(row,0,100)==null)
  row.put("speaker_display","多人重叠")
  provenance.put("method","pure_activity_voice_evidence")
  check(LiveDeferredSpeakerReplay.verifiedLabel(row,0,100)==null)
  check(LiveDeferredSpeakerReplay.concordantLabels(listOf(fresh to old)).isEmpty())
  check(LiveDeferredSpeakerReplay.concordantLabels(listOf(fresh to old,fresh to old))[fresh.key]==old)
  check(LiveDeferredSpeakerReplay.concordantLabels(listOf(fresh to old,fresh to old,other to old)).isEmpty())
  check(LiveDeferredSpeakerReplay.concordantLabels(listOf(fresh to old,fresh to old,fresh to other)).isEmpty())
  println("LiveDeferredSpeakerReplayTest passed")
 }

 private fun window(start:Long,end:Long)=JSONObject().put("window_start_sample",start).put("window_end_sample",end)
}
