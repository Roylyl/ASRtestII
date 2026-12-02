package org.hotwordtest

import com.k2fsa.sherpa.onnx.OnlineRecognizerResult
import org.json.JSONArray
import org.json.JSONObject

/** Source coordinates and raw decoder output, before any speaker or display operations. */
internal data class CanonicalText(val startSample:Int,val endSample:Int,val text:String) {
 init { require(startSample>=0&&endSample>startSample) }

 fun json()=JSONObject().put("start_sample",startSample).put("end_sample",endSample).put("text",text)
}

/** A file's actual successful decode calls. A fallback records both attempts when both ran. */
internal class DecodePlan {
 private data class Region(val text:CanonicalText,val tokens:List<String>?,val timestamps:List<Double>?)
 private val done=mutableListOf<Region>()

 fun decoded(start:Int,end:Int,result:OnlineRecognizerResult) {
  val words=result.tokens.toList()
  val times=result.timestamps.map{it.toDouble()}
  val valid=words.size==times.size&&times.all(Double::isFinite)
  done.add(Region(CanonicalText(start,end,result.text),words.takeIf{valid},times.takeIf{valid}))
 }

 fun json()=JSONObject().put("actual_decode_calls",done.size).put("regions",JSONArray().apply{
  done.forEach{put(it.text.json())}
 })

 fun tokenRegions():JSONArray? {
  if(done.any{it.tokens==null||it.timestamps==null})return null
  return JSONArray().apply{done.forEach{region->
   put(region.text.json().put("tokens",JSONArray(region.tokens)).put("timestamps",JSONArray(region.timestamps)))
  }}
 }
}

/** Diagnostic view of the final assignment layer, independent of the decoder output. */
internal object AttributionTimeline {
 fun capture(rows:JSONArray):JSONArray=JSONArray().apply {
  for(i in 0 until rows.length()){
   val row=rows.getJSONObject(i)
   put(JSONObject().put("row_index",i).put("start_sample",row.optLong("start_sample"))
    .put("end_sample",row.optLong("end_sample")).put("stable_speaker_id",row.opt("stable_speaker_id")?:JSONObject.NULL)
    .put("speaker_display",row.opt("speaker_display")?:JSONObject.NULL))
  }
 }
}
