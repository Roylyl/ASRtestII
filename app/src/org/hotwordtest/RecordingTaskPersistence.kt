package org.hotwordtest

import android.content.Context
import java.io.File
import org.json.JSONObject

internal object RecordingTaskPersistence {
 fun transcriptCheckpoint(context: Context) = File(context.noBackupFilesDir, "live-transcript.checkpoint")
 fun speakerCheckpoint(context: Context) = File(context.noBackupFilesDir, "live-speaker-recovery")
 fun latestResult(context: Context): File? =
  context.getExternalFilesDir(null)?.resolve("runs")?.listFiles { file ->
   file.isFile && file.name.startsWith("live-") && file.extension == "json"
  }?.maxByOrNull(File::lastModified)
 fun resultFor(context:Context,source:String):File?=context.getExternalFilesDir(null)?.let{
  LiveRecoveredResult.resultFile(File(it,"runs"),source)
 }

 fun save(context: Context, payload: JSONObject, body: String, durable: Boolean = false) {
  val runs=File(checkNotNull(context.getExternalFilesDir(null)){"录音结果目录不可用"},"runs");runs.mkdirs()
  val result=LiveRecoveredResult.resultFile(runs,payload.optString("live_source"))?:File(runs,"live-${System.currentTimeMillis()}.json")
  val name=result.nameWithoutExtension
  val shown=TranscriptPresentation.render(body)
  val resultText=payload.put("transcript_text",shown).toString()
  if(durable){
   val temporary=File.createTempFile("$name-",".tmp",runs)
   try{
    temporary.outputStream().use{file->
     val writer=file.writer(Charsets.UTF_8)
     writer.write(resultText);writer.flush();file.fd.sync()
    }
    synchronized(LiveRecoveredResult){
     java.nio.file.Files.move(temporary.toPath(),result.toPath(),
      java.nio.file.StandardCopyOption.ATOMIC_MOVE,java.nio.file.StandardCopyOption.REPLACE_EXISTING)
    }
   }finally{temporary.delete()}
   try{File(runs,"$name.txt").writeText(shown)}catch(e:Exception){
    android.util.Log.w("HotwordTest","文本导出失败，请从已保存的录音结果重新导出",e)
   }
  }else{
   synchronized(LiveRecoveredResult){result.writeText(resultText)}
   File(runs,"$name.txt").writeText(shown)
  }
 }
}
