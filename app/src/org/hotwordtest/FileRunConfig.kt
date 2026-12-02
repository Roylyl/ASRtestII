package org.hotwordtest

import org.json.JSONArray
import org.json.JSONObject

/** Preferences and debug overrides are captured once before a file task begins. */
internal data class FileRunConfig(
 val requested: Features,
 val vadKey: String,
 val speakerKey: String,
 val speakerThreshold: Double,
 val decision: SpeakerDecisionConfig,
 val hotwords: List<Pair<String,Float>>,
 val readOnly: Boolean,
 val reviewEnabled: Boolean,
 val resume: Boolean
) {
 data class Features(
  val vad: Boolean,
  val speaker: Boolean,
  val speakerTurns: Boolean,
  val continuousTokens: Boolean,
  val wavAntialias: Boolean,
  val reviewLong: Boolean,
  val reviewShifted: Boolean,
  val reviewSeams: Boolean,
  val reviewGlobal: Boolean,
  val learning: Boolean
 ) {
  fun requests()=JSONObject().put("vad",vad).put("speaker",speaker).put("speaker_turns",speakerTurns)
   .put("continuous_tokens",continuousTokens).put("wav_antialias",wavAntialias)
   .put("review_long_activity",reviewLong).put("review_shifted_seconds",reviewShifted)
   .put("review_window_seams",reviewSeams).put("review_global_groups",reviewGlobal).put("voice_learning",learning)
 }

 val useVad=requested.vad
 val useSpeaker=useVad&&requested.speaker
 val useTurns=useSpeaker&&requested.speakerTurns
 val continuousTokens=useTurns&&requested.continuousTokens
 val preprocessing=if(requested.wavAntialias)WavReader.Preprocessing.ANTI_ALIAS else WavReader.Preprocessing.LEGACY
 val reviewLong=useTurns&&reviewEnabled&&requested.reviewLong
 val reviewShifted=useTurns&&reviewEnabled&&requested.reviewShifted
 val reviewSeams=useTurns&&reviewEnabled&&requested.reviewSeams
 val reviewGlobal=useTurns&&reviewEnabled&&requested.reviewGlobal
 val collectLearning=!readOnly&&!continuousTokens&&!requested.wavAntialias&&!resume
 val learningSkipReason=when {
  readOnly -> "read_only"
  continuousTokens -> "continuous_projection_requested"
  requested.wavAntialias -> "wav_antialias_requested"
  resume -> "resumed_batch"
  !requested.learning -> "disabled_in_settings"
  else -> null
 }

 fun skipReasons()=JSONObject().apply {
  if(requested.speaker&&!useSpeaker)put("speaker","vad_disabled")
  if(requested.speakerTurns&&!useTurns)put("speaker_turns","speaker_disabled")
  if(requested.continuousTokens&&!continuousTokens)put("continuous_tokens","speaker_turns_disabled")
  for((name,wanted) in listOf("review_long_activity" to requested.reviewLong,
    "review_shifted_seconds" to requested.reviewShifted,"review_window_seams" to requested.reviewSeams,
    "review_global_groups" to requested.reviewGlobal)){
   if(wanted&&(!useTurns||!reviewEnabled))put(name,if(!reviewEnabled)"legacy_probe_mode" else "speaker_turns_disabled")
  }
  learningSkipReason?.let{put("voice_learning",it)}
 }

 fun json()=JSONObject().put("read_only",readOnly).put("display_review_enabled",reviewEnabled)
  .put("candidate_collection_enabled",collectLearning).put("resume",resume)
  .put("vad_model",vadKey).put("speaker_model",speakerKey)
  .put("speaker_threshold",speakerThreshold).put("speaker_decision",JSONObject()
   .put("strong_match",decision.strongMatch).put("weak_match",decision.weakMatch)
   .put("new_speaker_max_similarity",decision.newSpeakerMax).put("ambiguity_margin",decision.ambiguityMargin)
   .put("anonymous_cluster_threshold",decision.clusterThreshold))
  .put("preprocessing_id",preprocessing.name).put("requested_features",requested.requests())
  .put("skip_reasons",skipReasons())
}

/** Report what the current file actually reached, including paths that fell back. */
internal class FileRunTrace(private val config: FileRunConfig) {
 val applied=JSONObject()
 val skipped=config.skipReasons()
 val fallback=JSONObject()
 val stageMs=JSONObject()
 private var inputFormat:JSONObject?=null
 private var sourceTimeMapping:JSONObject?=null
 private var rawAudioId:String?=null
 private var pcmViewId:String?=null
 private var sourceLocation:String?=null
 private var pcmPreprocessingId:String?=null

 fun applied(name:String){applied.put(name,true);skipped.remove(name)}

 fun decodedInput(decoded:WavReader.Decoded,location:String,viewIdentity:String){
  inputFormat=JSONObject().put("sample_rate",decoded.inputRate).put("channels",decoded.channels)
   .put("frames",decoded.inputFrames)
  sourceTimeMapping=JSONObject().put("source_start_frame",0).put("pcm_start_sample",0)
   .put("source_frames",decoded.inputFrames).put("pcm_samples",decoded.samples.size)
   .put("source_frame_rate",decoded.inputRate).put("pcm_sample_rate",16000)
  rawAudioId=decoded.rawAudioId
  sourceLocation=location
  pcmPreprocessingId=decoded.preprocessingId
  pcmViewId=FileSourceIdentity.pcmViewId(viewIdentity,decoded.preprocessingId)
 }

 fun finish(record:JSONObject,audioId:String?,reused:Boolean) {
  if(reused){
   record.put("reused_checkpoint",true)
   return
  }
  if(record.optString("status")=="completed"){
   if(config.useVad)applied("vad")
   if(config.useSpeaker)applied("speaker")
   if(config.useTurns)applied("speaker_turns")
   if(record.optString("file_asr_alignment")=="continuous_token_projection")applied("continuous_tokens")
   if(record.optString("file_asr_alignment")=="legacy_fallback")fallback.put("continuous_tokens",
    record.optString("continuous_fallback_reason","projection_unavailable"))
  }
  val activity=record.optJSONObject("raw_speech_activity")
  val rows=record.optJSONArray("speaker_turn_transcripts")?:record.optJSONArray("segments")
  val vadRows=record.optJSONArray("asr_segments")?:if(record.optString("mode")=="vad_segments")rows else null
  val vadSamples=intervalSamples(vadRows)
  val overlap=intervalSamples(activity?.optJSONArray("predicted_overlap"))
  var unknownRows=0
  var unknownSamples=0L
  if(config.useSpeaker&&rows!=null)for(i in 0 until rows.length()){
   val row=rows.optJSONObject(i)?:continue
   if(row.optString("text").isBlank()||!row.isNull("stable_speaker_id")||row.optString("speaker_display")=="多人重叠")continue
   unknownRows++
   unknownSamples+=(row.optLong("end_sample")-row.optLong("start_sample")).coerceAtLeast(0L)
  }
  val activityStats=JSONObject().put("vad_coverage_samples",vadSamples?:JSONObject.NULL)
   .put("predicted_overlap_samples",overlap?:JSONObject.NULL)
   .put("activity_intervals",activity?.optJSONArray("activities")?.length()?:JSONObject.NULL)
   .put("identity_windows",activity?.optJSONObject("refinement_diagnostics")?.optJSONArray("stable_windows")?.length()?:JSONObject.NULL)
   .put("pending_text_rows",if(config.useSpeaker&&rows!=null&&record.optString("status")=="completed")unknownRows else JSONObject.NULL)
   .put("pending_text_row_samples",if(config.useSpeaker&&rows!=null&&record.optString("status")=="completed")unknownSamples else JSONObject.NULL)
  val voiceStats=activity?.optJSONObject("refinement_metrics")?.let{JSONObject(it.toString())}?:JSONObject()
  activity?.optJSONObject("refinement_diagnostics")?.let{diagnostics->
   voiceStats.put("recorded_probe_events",diagnostics.optJSONArray("observe_probes")?.length()?:0)
    .put("dropped_probe_events",diagnostics.optInt("probes_dropped"))
  }
  if(record.has("total_ms"))stageMs.put("aligned_pipeline",record.optDouble("total_ms"))
  if(record.has("vad_asr_process_ms"))stageMs.put("vad",record.optDouble("vad_asr_process_ms"))
  if(record.has("speaker_turn_process_ms"))stageMs.put("transcription_and_projection",record.optDouble("speaker_turn_process_ms"))
  if(voiceStats.has("observe_process_ms"))stageMs.put("activity_and_voice",voiceStats.optDouble("observe_process_ms"))
  record.put("audio_id",audioId?:JSONObject.NULL).put("preprocessing_id",config.preprocessing.name)
   .put("input_format",inputFormat?:JSONObject.NULL)
   .put("raw_audio_id",rawAudioId?:JSONObject.NULL).put("pcm_view_id",pcmViewId?:JSONObject.NULL)
   .put("source_location",sourceLocation?:JSONObject.NULL).put("source_time_mapping",sourceTimeMapping?:JSONObject.NULL)
   .put("pcm_preprocessing_id",pcmPreprocessingId?:JSONObject.NULL)
   .put("applied_features",applied).put("skip_reasons",skipped).put("fallback_reasons",fallback)
   .put("activity_stats",activityStats).put("token_stats",record.optJSONObject("token_timing")?:JSONObject.NULL)
   .put("voice_stats",voiceStats).put("stage_ms",stageMs)
 }

 private fun intervalSamples(rows:JSONArray?):Long? {
  if(rows==null)return null
  val ranges=(0 until rows.length()).mapNotNull{i->
   val row=rows.optJSONObject(i)?:return@mapNotNull null
   val start=row.optLong("start_sample",-1L)
   val end=row.optLong("end_sample",-1L)
   if(start>=0&&end>start)start to end else null
  }.sortedBy{it.first}
  var count=0L
  var coveredEnd=0L
  for((start,end) in ranges){
   if(end>coveredEnd){count+=end-maxOf(start,coveredEnd);coveredEnd=end}
  }
  return count
 }
}
