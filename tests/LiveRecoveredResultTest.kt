package org.hotwordtest

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files

/** Desktop fixture checks durable result revisions and read-only template changes without inference. */
object LiveRecoveredResultTest {
 private const val SOURCE="live:10000000-0000-0000-0000-000000000001"
 private const val PROFILE="10000000-0000-0000-0000-000000000002"
 private const val UNKNOWN="说话人未识别"

 @JvmStatic fun main(args:Array<String>){
  val root=Files.createTempDirectory("live-recovered-result").toFile()
  try{
   checkRecovery(root)
   if(args.contains("--desktop-context"))checkReadOnlyTemplates(root)
   println("LiveRecoveredResultTest passed")
  }finally{root.deleteRecursively()}
 }

 private fun checkRecovery(root:File){
  val cache=File(root,"cache")
  val result=checkNotNull(LiveRecoveredResult.resultFile(File(root,"runs"),SOURCE))
  check(LiveRecoveredResult.resultFile(root,"live:../other")==null)
  val segments=(0..5).map{i->
   val start=i*80L
   LiveDeferredRecovery.Segment(i,start,start+80,start,start+80,start,start+80,"原文${i}。")
  }
  val known=LiveDeferredSpeakerReplay.Label("anonymous:S4","说话人4")
  val fresh=LiveDeferredSpeakerReplay.Label("anonymous:S1","说话人1")
  val registered=LiveDeferredSpeakerReplay.Label("profile:$PROFILE","历史人物")
  checkNotNull(LiveDeferredRecovery.begin(cache,SOURCE,"{}",maxSamples=400)).use{writer->
   check(writer.offerPcm(0,FloatArray(400)))
   for(segment in segments)check(writer.append(segment))
   for(index in 0..1){
    val rows=JSONArray().put(anchored(segments[index],known))
    LiveRecoveredResult.bindRows(rows,SOURCE,index)
    check(writer.saveAttributions(index,LiveRecoveredResult.checkpointRows(rows)))
    check(writer.setStage(index,LiveDeferredRecovery.Stage.RESOLVED))
   }
   for(index in 2..5)check(writer.setStage(index,LiveDeferredRecovery.Stage.ANALYZED_NOT_APPLIED))
   check(writer.finishAudio())
  }
  // Crash after part of an attribution event was written. The prior finalized rows remain usable.
  RandomAccessFile(File(cache,"segments"),"rw").use{
   it.seek(it.length());it.writeInt(0x4c445333);it.writeInt(0);it.writeInt(1000);it.writeByte(0)
  }
  val snapshot=checkNotNull(LiveDeferredRecovery.read(cache))
  check(snapshot.attributions.keys==setOf(0,1))
  val tail=LiveTranscriptJournal.Segment(6,480,560,"未保存原音的正文。")
  val journal=LiveTranscriptJournal.Recovery(SOURCE,"{}",listOf(tail))
  val base=LiveRecoveredResult.readOrBuild(result,snapshot,journal)
  val baseRows=base.payload.getJSONArray("speaker_turn_transcripts")
  check(baseRows.length()==7&&baseRows.getJSONObject(0).getString("stable_speaker_id")==known.key)
  checkZeroLabelRecovery(root,snapshot,journal,base)
  val replay=LiveDeferredSpeakerReplay.Result(mapOf(0 to fresh,1 to fresh,2 to fresh,3 to registered,4 to
   LiveDeferredSpeakerReplay.Label("anonymous:S2","说话人2"),5 to fresh),6,"disabled_snapshot_unavailable")
  val revision=LiveRecoveredResult.merge(base,snapshot,replay)
  check(revision.changed==1)
  val revised=revision.payload.getJSONArray("speaker_turn_transcripts")
  check(revised.getJSONObject(2).getString("stable_speaker_id")==known.key)
  for(i in 3..6)check(revised.getJSONObject(i).optString("speaker_display")==UNKNOWN)
  for(i in 0..1)check(revised.getJSONObject(i).similar(baseRows.getJSONObject(i)))
  check(revision.payload.getJSONArray("segments").similar(base.payload.getJSONArray("segments")))
  check(!LiveRecoveredResult.publish(result,base,revision){false}&&!result.exists())
  var polls=0
  check(!LiveRecoveredResult.publish(result,base,revision){++polls<3}&&!result.exists())
  check(LiveRecoveredResult.publish(result,base,revision){true})
  check(!LiveRecoveredResult.publish(result,base,revision){true})
  val reopened=LiveRecoveredResult.readOrBuild(result,snapshot,null)
  check(reopened.payload.getJSONArray("speaker_turn_transcripts").similar(revised))
  check(LiveRecoveredResult.merge(reopened,snapshot,replay).changed==0)
  check(LiveDeferredRecovery.discard(cache)&&result.isFile)
 }

 private fun checkZeroLabelRecovery(root:File,snapshot:LiveDeferredRecovery.Snapshot,
                                    journal:LiveTranscriptJournal.Recovery,base:LiveRecoveredResult.Base){
  val result=checkNotNull(LiveRecoveredResult.resultFile(File(root,"zero-labels"),SOURCE))
  val noLabels=LiveDeferredSpeakerReplay.Result(emptyMap(),snapshot.entries.size)
  val revision=LiveRecoveredResult.merge(base,snapshot,noLabels)
  check(revision.changed==0)
  var checks=0
  check(!LiveRecoveredResult.publish(result,base,revision){++checks<3}&&!result.exists())
  checks=0
  val prior="existing-authority"
  check(!LiveRecoveredResult.publish(result,base,revision){
   if(++checks==3)result.writeText(prior)
   true
  }&&result.readText()==prior)
  check(result.delete())
  check(LiveRecoveredResult.publish(result,base,revision){true})
  val savedText=result.readText()
  val saved=LiveRecoveredResult.readOrBuild(result,snapshot,journal)
  check(saved.payload.getJSONArray("segments").similar(base.payload.getJSONArray("segments")))
  check(saved.payload.getJSONArray("speaker_turn_transcripts").similar(base.payload.getJSONArray("speaker_turn_transcripts")))
  check(saved.payload.getString("original_vad_transcript_text")==base.payload.getString("original_vad_transcript_text"))
  check(!LiveRecoveredResult.publish(result,saved,LiveRecoveredResult.merge(saved,snapshot,noLabels)){true})
  check(result.readText()==savedText)
  val empty=snapshot.copy(entries=emptyList(),attributions=emptyMap())
  val silent=File(root,"no-text.json")
  val silentBase=LiveRecoveredResult.readOrBuild(silent,empty,null)
  check(!LiveRecoveredResult.publish(silent,silentBase,LiveRecoveredResult.merge(silentBase,empty,noLabels)){true}&&!silent.exists())
 }

 private fun anchored(segment:LiveDeferredRecovery.Segment,label:LiveDeferredSpeakerReplay.Label):JSONObject =
  JSONObject().put("start_sample",segment.start).put("end_sample",segment.end).put("text",segment.text)
   .put("stable_speaker_id",label.key).put("speaker_display",label.text)
   .put("speaker_identity_provenance",JSONObject().put("method","pure_activity_voice_evidence")
    .put("supports",JSONArray().put(JSONObject().put("window_start_sample",segment.start).put("window_end_sample",segment.end))))

 private fun checkReadOnlyTemplates(root:File){
  // The existing desktop bridge supplies a Context(File) with a real private directory.
  val privateDir=File(root,"profile-store").also{check(it.mkdirs())}
  val context=Context::class.java.getConstructor(File::class.java).newInstance(privateDir)
  val state=File(context.filesDir,"voice-learning/state.json")
  val profile=File(context.filesDir,"voice-profiles/$PROFILE.json")
  check(profile.parentFile.mkdirs()&&state.parentFile.mkdirs())
  fun register(name:String){
   profile.writeText(JSONObject().put("version",2).put("display_name",name)
    .put("embeddings",JSONObject().put(SpeakerModels.CAM,JSONArray().put(1).put(0))).toString())
  }
  register("原人物")
  val original=checkNotNull(WearerVoiceStore.Matcher.readOnlySnapshot(context,SpeakerModels.CAM)).use{it.snapshotId()}
  checkNotNull(WearerVoiceStore.Matcher.readOnly(context,SpeakerModels.CAM,original)).close()
  register("改名后人物")
  check(WearerVoiceStore.Matcher.readOnly(context,SpeakerModels.CAM,original)==null)
  check(profile.delete()&&WearerVoiceStore.Matcher.readOnly(context,SpeakerModels.CAM,original)==null)
  register("原人物")
  state.writeText("{\"version\":1,\"samples\":[],\"recurring_commit\":[{}]}")
  check(WearerVoiceStore.Matcher.readOnly(context,SpeakerModels.CAM,original)==null)
  check(state.readText().contains("recurring_commit")&&profile.isFile)
  val backup=File(profile.path+".bak").apply{writeText(profile.readText())}
  check(WearerVoiceStore.Matcher.readOnlySnapshot(context,SpeakerModels.CAM)==null&&backup.isFile)
 }
}
