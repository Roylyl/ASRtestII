package org.hotwordtest

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import org.json.JSONArray
import org.json.JSONObject

fun main(){
 val directory=Files.createTempDirectory("speaker-zip-recovery-").toFile()
 try{
  val path=File(directory,"import.checkpoint")
  val models=linkedMapOf("asr" to "encoder-v1","activity" to "pyannote-v1")
  val config=JSONObject().put("resume",false).put("vad_model","silero")
  val hash=FileBatchResume.speakerConfiguration(10,config,"terms","profiles-a",models)
  check(hash==FileBatchResume.speakerConfiguration(10,JSONObject(config.toString()).put("resume",true),"terms","profiles-a",models))
  check(hash!=FileBatchResume.speakerConfiguration(10,config,"terms","profiles-b",models))
  check(hash!=FileBatchResume.speakerConfiguration(10,config,"terms","profiles-a",models+mapOf("asr" to "encoder-v2")))
  val key=FileBatchResume.Key("archive",hash)
  val journal=FileTranscriptJournal.begin(path,"录音.zip",key)
  val originalTask=FileBatchResume.SpeakerTask("content://original/recording.zip",journal.taskId,"profiles-a",models,"learning-id")

  fun wave(value:Int):ByteArray {
   val out=ByteArrayOutputStream()
   fun ascii(text:String)=out.write(text.toByteArray(Charsets.US_ASCII))
   fun short(x:Int){out.write(x and 255);out.write(x ushr 8 and 255)}
   fun int(x:Int){short(x);short(x ushr 16)}
   ascii("RIFF");int(36+32000);ascii("WAVEfmt ");int(16);short(1);short(1);int(16000)
   int(32000);short(2);short(16);ascii("data");int(32000)
   repeat(16000){short(value)}
   return out.toByteArray()
  }
  val decoded=WavReader.readWithFormat(wave(120).inputStream(),WavReader.Preprocessing.LEGACY)
  val altered=WavReader.readWithFormat(wave(200).inputStream(),WavReader.Preprocessing.LEGACY)
  val location=FileSourceIdentity.zipEntry(originalTask.archiveLocation,2,"a.wav")
  val source=FileSourceIdentity.recording(location,decoded.samples,decoded.rawAudioId)
  val row=JSONObject().put("start_sample",20).put("end_sample",3000).put("text","原文。")
   .put("stable_speaker_id","profile:1").put("speaker_display","人物甲")
  val record=JSONObject().put("file","a.wav").put("file_order",1).put("zip_entry_ordinal",2)
   .put("status","completed").put("mode","speaker_turns").put("input_samples",decoded.samples.size)
   .put("merged_offset_samples",0).put("raw_audio_id",decoded.rawAudioId)
   .put("pcm_view_id",FileSourceIdentity.pcmViewId(source,decoded.preprocessingId))
   .put("speaker_turn_transcripts",JSONArray().put(row))
  FileBatchResume.saveSpeakerCheckpoint(record,originalTask,"prefix-acoustic-state")
  check(journal.appendCompleted(1,0,decoded.samples.size,FileBatchResume.bodyOnly(record),record.toString()))
  // A torn second append cannot displace the first checkpoint or leak its names in body-only recovery.
  RandomAccessFile(path,"rw").use{it.seek(it.length());it.writeInt(2);it.writeLong(decoded.samples.size.toLong())}
  val recovered=checkNotNull(FileTranscriptJournal.resume(path,key))
  check(recovered.journal.taskId==originalTask.taskId)
  check(FileTranscriptJournal.recover(path)?.text=="原文。")
  check(FileTranscriptJournal.resume(path,key.copy(configuration="different"))==null)
  val saved=FileBatchResume.validatedPrefix(recovered.files,listOf(FileBatchResume.Entry("a.wav",2)),"speaker_turns")
  check(FileBatchResume.validateSpeakerCheckpoint(saved,recovered.journal.taskId,"profiles-a",models)==originalTask)
  check(runCatching{FileBatchResume.validateSpeakerCheckpoint(saved,recovered.journal.taskId,"profiles-b",models)}.isFailure)
  FileBatchResume.validateSpeakerReplay(saved.single(),decoded,source,"prefix-acoustic-state")
  check(runCatching{FileBatchResume.validateSpeakerReplay(saved.single(),altered,source,"prefix-acoustic-state")}.isFailure)
  check(runCatching{FileBatchResume.validateSpeakerReplay(saved.single(),decoded,source,"different-acoustic-state")}.isFailure)
  saved.single().getJSONArray("speaker_turn_transcripts").getJSONObject(0).put("stable_speaker_id","profile:2")
  check(runCatching{FileBatchResume.validateSpeakerCheckpoint(saved,recovered.journal.taskId,"profiles-a",models)}.isFailure)

  val legacy=File(directory,"legacy")
  FileTranscriptJournal.begin(legacy,"旧ZIP").appendCompleted(1,0,100,"旧正文")
  check(FileTranscriptJournal.recover(legacy)?.text=="旧正文"&&FileTranscriptJournal.resume(legacy,key)==null)
  val result=File(directory,"runs/task.json")
  FileBatchResume.writeResult(result,"{\"version\":1}")
  FileBatchResume.writeResult(result,"{\"version\":2}")
  check(JSONObject(result.readText()).getInt("version")==2&&result.parentFile!!.listFiles()?.size==1)
  println("PASS speaker ZIP checkpoint, torn tail, model/template/input verification, atomic export")
 }finally{directory.deleteRecursively()}
}
