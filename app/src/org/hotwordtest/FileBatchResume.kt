package org.hotwordtest

import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.MessageDigest
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/** Identity of a staged ZIP and the recognition configuration that produced its saved rows. */
internal object FileBatchResume {
 data class Key(val archive:String,val configuration:String)
 data class Entry(val name:String,val ordinal:Int?)
 data class SpeakerTask(val archiveLocation:String,val taskId:String,val templateId:String,
                        val models:Map<String,String>,val learningId:String?) {
  fun json()=JSONObject().put("schema",1).put("archive_location",archiveLocation).put("task_id",taskId)
   .put("template_id",templateId).put("model_fingerprints",JSONObject(models))
   .put("learning_transaction_id",learningId?:JSONObject.NULL)
 }

 fun fingerprint(digest:MessageDigest):String {
  val alphabet="0123456789abcdef"
  return buildString(64){
   for(byte in digest.digest()){
    val value=byte.toInt() and 0xff
    append(alphabet[value ushr 4]);append(alphabet[value and 15])
   }
  }
 }

 fun configuration(installedAt:Long,useVad:Boolean,vadKey:String,preprocessing:String,hotwords:String):String {
  val config=JSONObject()
   .put("schema",1)
   .put("installed_at",installedAt)
   .put("asr","x-asr-1920")
   .put("use_vad",useVad)
   .put("vad",vadKey)
   .put("preprocessing",preprocessing)
   .put("hotwords",hotwords)
  val digest=MessageDigest.getInstance("SHA-256")
  digest.update(config.toString().toByteArray(Charsets.UTF_8))
  return fingerprint(digest)
 }

 fun speakerConfiguration(installedAt:Long,config:JSONObject,hotwords:String,templateId:String,
                         models:Map<String,String>):String {
  val frozen=JSONObject(config.toString())
  frozen.remove("resume");frozen.remove("candidate_collection_enabled");frozen.remove("skip_reasons")
  frozen.optJSONObject("requested_features")?.remove("voice_learning")
  return proof(JSONObject().put("schema",2).put("installed_at",installedAt).put("config",frozen)
   .put("hotwords",hotwords).put("template_id",templateId).put("models",JSONObject(models)))
 }

 fun digestInput(input:InputStream,cancelled:()->Boolean):String {
  val digest=MessageDigest.getInstance("SHA-256")
  val bytes=ByteArray(64*1024)
  while(true){
   if(cancelled())throw InterruptedException("已停止")
   val count=input.read(bytes)
   if(count<0)break
   if(count>0)digest.update(bytes,0,count)
  }
  return fingerprint(digest)
 }

 /** Sort object keys while preserving the order of files, evidence and transcript rows. */
 fun proof(value:Any):String {
  val digest=MessageDigest.getInstance("SHA-256")
  fun add(text:String)=digest.update(text.toByteArray(Charsets.UTF_8))
  fun write(item:Any){when(item){
   is JSONObject->{
    add("{")
    for(key in item.keys().asSequence().toList().sorted()){
     add(JSONObject.quote(key));add(":");write(item.get(key));add(",")
    }
    add("}")
   }
   is JSONArray->{add("[");for(i in 0 until item.length()){write(item.get(i));add(",")};add("]")}
   is String->add(JSONObject.quote(item))
   else->add(item.toString())
  }}
  write(value)
  return fingerprint(digest)
 }

 private fun rows(record:JSONObject)=(record.optJSONArray("speaker_turn_transcripts")?:record.getJSONArray("segments"))

 private fun canonicalAttribution(record:JSONObject):String {
  val count=record.getInt("input_samples")
  val rows=rows(record)
  return proof(JSONArray().apply{for(i in 0 until rows.length()){
   val row=rows.getJSONObject(i)
   val start=row.getLong("start_sample");val end=row.getLong("end_sample")
   require(start>=0&&end>start&&end<=count){"转写恢复记录的发言边界不匹配"}
   put(JSONArray().put(start).put(end).put(row.optString("text"))
    .put(row.opt("stable_speaker_id")?:JSONObject.NULL).put(row.optString("speaker_display")))
  }})
 }

 fun bodyOnly(record:JSONObject):String=buildString {
  val values=rows(record)
  for(i in 0 until values.length()){
   val text=values.getJSONObject(i).optString("text")
   if(text.isBlank())continue
   if(isNotEmpty())append('\n')
   append(text)
  }
 }

 fun saveSpeakerCheckpoint(record:JSONObject,task:SpeakerTask,acousticProof:String){
  require(record.optString("raw_audio_id").startsWith("pcm16le-original-v1:")&&
   record.optString("pcm_view_id").startsWith("pcm-f32le-16000-v1:")){"录音缺少可信的原音和模型输入标识"}
  record.put("speaker_zip_checkpoint",task.json().put("acoustic_proof",acousticProof)
   .put("canonical_attribution",canonicalAttribution(record)))
 }

 fun validateSpeakerCheckpoint(files:List<JSONObject>,taskId:String,templateId:String,
                               models:Map<String,String>):SpeakerTask {
  val first=files.first().getJSONObject("speaker_zip_checkpoint")
  val archive=first.getString("archive_location")
  require(archive.isNotBlank()&&UUID.fromString(taskId).toString()==taskId){"说话人任务来源无效"}
  val task=SpeakerTask(archive,taskId,templateId,models,first.opt("learning_transaction_id") as? String)
  for(record in files){
   val metadata=record.getJSONObject("speaker_zip_checkpoint")
   require(metadata.getInt("schema")==1&&metadata.getString("task_id")==taskId&&
    metadata.getString("archive_location")==archive&&metadata.getString("template_id")==templateId&&
    proof(metadata.getJSONObject("model_fingerprints"))==proof(JSONObject(models))&&
    metadata.opt("learning_transaction_id")==first.opt("learning_transaction_id")&&
    metadata.getString("canonical_attribution")==canonicalAttribution(record)){
    "保存的人物证据与当前任务不一致，可恢复已保存的正文"
   }
  }
  return task
 }

 fun validateSpeakerReplay(record:JSONObject,decoded:WavReader.Decoded,source:String,acousticProof:String) {
  require(record.getInt("input_samples")==decoded.samples.size&&record.getString("raw_audio_id")==decoded.rawAudioId&&
   record.getString("pcm_view_id")==FileSourceIdentity.pcmViewId(source,decoded.preprocessingId)&&
   record.getJSONObject("speaker_zip_checkpoint").getString("acoustic_proof")==acousticProof){
    "已完成文件的人物证据未能原样恢复，可恢复已保存的正文"
   }
 }

 fun writeResult(path:File,text:String){
  val folder=checkNotNull(path.parentFile)
  check(folder.isDirectory||folder.mkdirs()){"无法创建结果目录"}
  val temporary=File.createTempFile(path.name,".pending",folder)
  try{
   FileOutputStream(temporary).use{out->out.write(text.toByteArray(Charsets.UTF_8));out.fd.sync()}
   Files.move(temporary.toPath(),path.toPath(),ATOMIC_MOVE,REPLACE_EXISTING)
  }finally{temporary.delete()}
 }

 fun validatedPrefix(completed:List<FileTranscriptJournal.CompletedFile>,entries:List<Entry>,mode:String):List<JSONObject> {
  require(completed.size<=entries.size){"已保存的文件与所选ZIP不一致"}
  return completed.mapIndexed{index,saved->
   val entry=entries[index]
   val result=JSONObject(saved.record)
   require(entry.ordinal!=null&&saved.order==index+1&&result.getInt("file_order")==saved.order&&
    result.optInt("zip_entry_ordinal",-1)==entry.ordinal&&result.getString("file")==entry.name&&
    result.optString("status")=="completed"&&result.optString("mode")==mode&&
    result.getInt("input_samples")==saved.sampleCount&&result.getLong("merged_offset_samples")==saved.startSample){
    "已保存的文件与所选ZIP不一致"
   }
   result
  }
 }
}
