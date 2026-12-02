package org.hotwordtest

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

/** Keeps canonical text and already committed display attributions bound to the original task. */
internal object LiveRecoveredResult {
 private const val UNKNOWN="说话人未识别"
 private const val MAX_RESULT_BYTES=64L*1024*1024
 private val sourceId=Regex("live:([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})")
 data class Base(val payload:JSONObject,val savedText:String?)
 data class Revision(val payload:JSONObject,val changed:Int)

 fun resultFile(folder:File,source:String):File?=sourceId.matchEntire(source)?.groupValues?.get(1)?.let{
  File(folder,"live-$it.json")
 }

 fun bindRows(rows:JSONArray,source:String,index:Int){
  for(i in 0 until rows.length())rows.getJSONObject(i).put("source",source).put("segment_id","$source:$index")
 }

 fun checkpointRows(rows:JSONArray):JSONArray=JSONArray().apply{
  for(i in 0 until rows.length()){
   val row=rows.getJSONObject(i)
   val start=row.getLong("start_sample");val end=row.getLong("end_sample")
   put(JSONObject().put("start_sample",start).put("end_sample",end)
    .put("start_ms",start*1000/16000).put("end_ms",end*1000/16000)
    .put("text",row.getString("text")).put("source",row.getString("source")).put("segment_id",row.getString("segment_id"))
    .put("speaker_display",SpeakerTranscript.turnLabel(row)).put("stable_speaker_id",row.opt("stable_speaker_id")?:JSONObject.NULL)
    .put("recovery_acoustic_anchor",LiveDeferredSpeakerReplay.verifiedLabel(row,start,end)!=null)
    .put("learning_allowed",false))
  }
 }

 fun readOrBuild(path:File,snapshot:LiveDeferredRecovery.Snapshot,journal:LiveTranscriptJournal.Recovery?):Base {
  if(path.exists()){
   require(path.isFile&&path.length()<=MAX_RESULT_BYTES){"已保存的录音结果不可读取"}
   val original=path.readText(Charsets.UTF_8)
   val payload=JSONObject(original)
   require(payload.getString("live_source")==snapshot.source){"已保存的录音结果来源不一致"}
   require(payload.getJSONArray("speaker_turn_transcripts").length()>0){"已保存的录音结果没有可重放的分人行"}
   return Base(payload,original)
  }
  val segments=linkedMapOf<Int,LiveTranscriptJournal.Segment>()
  for(entry in snapshot.entries){
   val saved=entry.segment
   segments[saved.index]=LiveTranscriptJournal.Segment(saved.index,saved.start,saved.end,saved.text)
  }
  if(journal?.source==snapshot.source)for(segment in journal.segments){
   val existing=segments[segment.index]
   require(existing==null||existing==segment){"原文检查点的片段来源不一致"}
   segments[segment.index]=segment
  }
  val canonical=JSONArray()
  val turns=JSONArray()
  for((index,segment) in segments.toSortedMap()){
   val id="${snapshot.source}:$index"
   val row=JSONObject().put("index",index).put("segment_id",id).put("source",snapshot.source)
    .put("start_sample",segment.startSample).put("end_sample",segment.endSample)
    .put("start_ms",segment.startSample*1000/16000).put("end_ms",segment.endSample*1000/16000)
    .put("text",segment.text).put("original_vad_text",segment.text)
   canonical.put(row)
   val stored=snapshot.attributions[index]?.let{validAttributions(it,segment,id,snapshot.source)}
   if(stored!=null){
    for(i in 0 until stored.length())turns.put(stored.getJSONObject(i))
   }else if(segment.text.isNotBlank()){
    turns.put(JSONObject(row.toString()).put("speaker_display",UNKNOWN).put("learning_allowed",false))
   }
  }
  return Base(JSONObject().put("status","interrupted_prefix").put("mode","live_vad_segments")
   .put("live_source",snapshot.source).put("config",JSONObject(snapshot.config))
   .put("segments",canonical).put("speaker_turn_transcripts",turns)
   .put("original_vad_transcript_text",ContinuousFileText.originalText(segments.toSortedMap().values.map{it.text})),null)
 }

 private fun validAttributions(encoded:String,segment:LiveTranscriptJournal.Segment,id:String,source:String):JSONArray?=try{
  val rows=JSONArray(encoded)
  var previous=segment.startSample
  val text=StringBuilder()
  for(i in 0 until rows.length()){
   val row=rows.getJSONObject(i)
   val start=row.getLong("start_sample");val end=row.getLong("end_sample")
   require(row.getString("source")==source&&row.getString("segment_id")==id&&
    start>=previous&&end>start&&end<=segment.endSample)
   previous=end
   text.append(row.getString("text"))
  }
  rows.takeIf{text.toString()==segment.text}
 }catch(_:Exception){null}

 fun merge(base:Base,snapshot:LiveDeferredRecovery.Snapshot,replay:LiveDeferredSpeakerReplay.Result):Revision {
  val result=JSONObject(base.payload.toString())
  val rows=result.getJSONArray("speaker_turn_transcripts")
  val bySegment=(0 until rows.length()).map{rows.getJSONObject(it)}.groupBy{it.optString("segment_id")}
  val anchors=snapshot.entries.mapNotNull{entry->
   val segment=entry.segment
   val fresh=replay.labels[segment.index]?.takeIf{it.key.startsWith("anonymous:")}?:return@mapNotNull null
   val start=maxOf(segment.start,segment.vadStart)
   val end=minOf(segment.end,segment.vadEnd)
   val original=bySegment["${snapshot.source}:${segment.index}"]?.singleOrNull{row->
    row.optString("source")==snapshot.source&&row.optLong("start_sample")<=start&&row.optLong("end_sample")>=end
   }?:return@mapNotNull null
   val old=if(original.optBoolean("recovery_acoustic_anchor")){
    LiveDeferredSpeakerReplay.Label(original.optString("stable_speaker_id"),original.optString("speaker_display"))
   }else LiveDeferredSpeakerReplay.verifiedLabel(original,start,end)
   old?.takeIf{it.key.startsWith("anonymous:")}?.let{fresh to it}
  }
  val aliases=LiveDeferredSpeakerReplay.concordantLabels(anchors)
  var changed=0
  for(entry in snapshot.entries){
   if(entry.stage !in setOf(LiveDeferredRecovery.Stage.CAPTURED,LiveDeferredRecovery.Stage.QUEUED,
      LiveDeferredRecovery.Stage.DEFERRED_BEFORE_OBSERVE,LiveDeferredRecovery.Stage.ANALYZED_NOT_APPLIED))continue
   val segment=entry.segment
   if(!snapshot.hasContext(segment))continue
   val row=bySegment["${snapshot.source}:${segment.index}"]?.singleOrNull()?:continue
   if(row.optString("source")!=snapshot.source||SpeakerTranscript.turnLabel(row)!=UNKNOWN||
    !row.isNull("stable_speaker_id")||row.optString("text")!=segment.text||
    row.optLong("start_sample")!=segment.start||row.optLong("end_sample")!=segment.end)continue
   val fresh=replay.labels[segment.index]?:continue
   val label=if(fresh.key.startsWith("profile:")&&replay.registeredStatus=="original_snapshot")fresh else aliases[fresh.key]?:continue
   row.put("speaker_display",label.text).put("stable_speaker_id",label.key).put("learning_allowed",false)
    .put("speaker_status","deferred_raw_audio_replay")
   changed++
  }
  result.put("replay_revision",JSONObject().put("source",snapshot.source).put("applied_labels",changed)
   .put("durable_pcm_samples",snapshot.durableSamples).put("pcm_complete",snapshot.audioComplete)
   .put("binding_status",replay.bindingStatus).put("registered_status",replay.registeredStatus))
   .put("transcript_text",SpeakerTranscript.live(rows))
  if(!result.has("config"))result.put("config",JSONObject(snapshot.config))
  return Revision(result,changed)
 }

 @Synchronized fun publish(path:File,base:Base,revision:Revision,canContinue:()->Boolean):Boolean {
  // A verified checkpoint can be the only copy of the original completed text.
  if(revision.changed==0&&(base.savedText!=null||base.payload.optString("original_vad_transcript_text").isBlank()))return false
  if(!canContinue()||path.exists()&&!path.isFile)return false
  if(path.takeIf{it.isFile}?.readText(Charsets.UTF_8)!=base.savedText||!canContinue())return false
  val folder=checkNotNull(path.parentFile)
  check(folder.isDirectory||folder.mkdirs()){"无法创建录音结果目录"}
  val bytes=revision.payload.toString().toByteArray(Charsets.UTF_8)
  require(bytes.size<=MAX_RESULT_BYTES){"录音结果超过容量"}
  val tmp=File.createTempFile("live-revision-",".tmp",folder)
  try{
   tmp.outputStream().use{out->out.write(bytes);out.fd.sync()}
   if(!canContinue()||base.savedText==null&&path.exists())return false
   Files.move(tmp.toPath(),path.toPath(),ATOMIC_MOVE,REPLACE_EXISTING)
   runCatching{File(path.parentFile,path.nameWithoutExtension+".txt").writeText(revision.payload.getString("transcript_text"))}
   return true
  }finally{tmp.delete()}
 }
}
