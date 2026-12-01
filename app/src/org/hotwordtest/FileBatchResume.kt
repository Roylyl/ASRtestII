package org.hotwordtest

import java.security.MessageDigest
import org.json.JSONObject

/** Identity of a staged ZIP and the recognition configuration that produced its saved rows. */
internal object FileBatchResume {
 data class Key(val archive:String,val configuration:String)
 data class Entry(val name:String,val ordinal:Int?)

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
