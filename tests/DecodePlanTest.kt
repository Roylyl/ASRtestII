package org.hotwordtest

import com.k2fsa.sherpa.onnx.OnlineRecognizerResult
import org.json.JSONArray
import org.json.JSONObject

fun main(){
 val plan=DecodePlan()
 val raw=OnlineRecognizerResult("原文",arrayOf("原","文"),floatArrayOf(.1f,.2f),floatArrayOf())
 plan.decoded(0,16000,raw)
 val rows=JSONArray().put(CanonicalText(0,16000,raw.text).json().put("speaker_display","说话人1"))
 val before=plan.json().toString()
 rows.getJSONObject(0).put("speaker_display","说话人2")
 check(AttributionTimeline.capture(rows).getJSONObject(0).getString("speaker_display")=="说话人2")
 check(plan.json().toString()==before&&plan.tokenRegions()?.length()==1)
 plan.decoded(16000,32000,OnlineRecognizerResult("短答",arrayOf("短答"),floatArrayOf(Float.NaN),floatArrayOf()))
 check(plan.tokenRegions()==null&&plan.json().getInt("actual_decode_calls")==2)
 check(plan.json().getJSONArray("regions").getJSONObject(1).getString("text")=="短答")
 check(AttributionTimeline.capture(JSONArray().put(JSONObject(rows.getJSONObject(0).toString())))
  .getJSONObject(0).isNull("stable_speaker_id"))
 println("PASS canonical decode history is independent of displayed attribution")
}
