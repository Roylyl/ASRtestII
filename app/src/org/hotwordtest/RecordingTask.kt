package org.hotwordtest

import android.content.Context
import android.Manifest
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import com.k2fsa.sherpa.onnx.*
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/** Owns one capture/recognition pipeline without any reference to its Activity. */
internal class RecordingTask(
 private val applicationContext: Context,
 private val liveSource: String,
 private val settings: RecordingSession.Settings,
 private val publish: ((RecordingSession.State) -> RecordingSession.State) -> Unit,
 private val finished: (Boolean, List<TranscriptReview.Row>, ContinuousFileText?, VoiceLearningRun?) -> Unit
) {
 private val assets get() = applicationContext.assets
 private val active = AtomicBoolean(false)
 @Volatile private var startRequested = true
 @Volatile private var destroyed = false
 @Volatile private var deferredReplayStop: AtomicBoolean? = null

 fun requestStop() {
  startRequested = false
 }

 fun requestSupplementStop() {
  deferredReplayStop?.set(true)
 }

 fun abandon() {
  destroyed = true
  requestStop()
  requestSupplementStop()
 }

 private fun setStatus(text: String) = publish { it.copy(status = text) }
 private fun setResult(text: String) = publish { it.copy(transcript = text) }
 private fun showInstantPreview(text: String) = publish { it.copy(preview = text) }
 private fun beginEnding() = publish { it.copy(phase = RecordingSession.Phase.FINISHING, preview = "") }

 private fun decodeSpeakerTurn(engine:OnlineRecognizer,hotwords:String?,samples:FloatArray):String {
  val stream=engine.createStream(hotwords?:"")
  try{var p=0;while(p<samples.size){val end=minOf(p+800,samples.size);stream.acceptWaveform(samples.copyOfRange(p,end),16000);p=end;while(engine.isReady(stream))engine.decode(stream)}
   stream.acceptWaveform(FloatArray(2580*16),16000);stream.inputFinished();while(engine.isReady(stream))engine.decode(stream)
   return engine.getResult(stream).text
  }finally{stream.release()}
 }
 private data class PreparedLiveTurns(
  val outcome:LiveSpeakerTurnSegmenter.Outcome,val rows:org.json.JSONArray,
  val pure:List<SpeechEvidence.PureCandidate>,val unresolved:List<SpeechEvidence.PureCandidate>,
  val activityMs:Double,val startedAt:Long
 )
 private data class LiveTurnSlot(val record:org.json.JSONObject,var rows:org.json.JSONArray,var resolved:Boolean=false)
 private data class PendingLiveTurns(val slot:LiveTurnSlot,val result:java.util.concurrent.Future<PreparedLiveTurns>,
                                     val observed:AtomicBoolean)

 private fun describeSpeakerTurns(out:LiveSpeakerTurnSegmenter.Outcome):org.json.JSONArray {
  val rows=org.json.JSONArray()
  for(turn in out.turns){
   val ids=org.json.JSONArray();turn.localIds.forEach{ids.put(it)}
   rows.put(org.json.JSONObject().put("start_sample",turn.start).put("end_sample",turn.end)
    .put("start_ms",turn.start*1000/16000).put("end_ms",turn.end*1000/16000)
    .put("local_speaker_ids",ids).put("speaker_display",if(turn.localIds.size>1)"多人重叠" else "说话人未识别")
    .put("localized_speaker_display",true)
    .put("overlap_status",if(turn.localIds.size>1)"predicted_overlap" else "evidence_checked")
    .put("identity_status","awaiting_stable_evidence"))
  }
  return rows
 }
 private fun liveTurnRows(slots:List<LiveTurnSlot>,speaker:LiveSpeakerLabeler?,source:String,reconcile:Boolean=false):org.json.JSONArray {
  val output=org.json.JSONArray()
  var supported=org.json.JSONArray()
  fun append(rows:org.json.JSONArray){for(i in 0 until rows.length())output.put(rows.getJSONObject(i))}
  fun flush(){
   if(supported.length()==0)return
   append(speaker?.resolve(supported,source,final=true)?:supported)
   supported=org.json.JSONArray()
  }
  for(slot in slots){
   if(reconcile&&slot.resolved){
    for(i in 0 until slot.rows.length())supported.put(slot.rows.getJSONObject(i))
   }else{
    flush()
    append(slot.rows)
   }
  }
  flush()
  return output
 }
 private fun applyDeferredLabels(slots:List<LiveTurnSlot>,speaker:LiveSpeakerLabeler?,source:String,
                                 labels:Map<Int,LiveDeferredSpeakerReplay.Label>,
                                 applied:(LiveTurnSlot)->Unit):Int{
  if(labels.isEmpty())return 0
  val previous=liveTurnRows(slots,speaker,source,reconcile=true)
  val previousRows=(0 until previous.length()).map{previous.getJSONObject(it)}
  val anchors=slots.mapNotNull{slot->
   if(!slot.resolved)return@mapNotNull null
   val fresh=labels[slot.record.getInt("index")]?:return@mapNotNull null
   val start=maxOf(slot.record.getLong("start_sample"),slot.record.getLong("vad_start_sample"))
   val end=minOf(slot.record.getLong("end_sample"),slot.record.getLong("vad_end_sample"))
   val oldRow=previousRows.singleOrNull{it.getLong("start_sample")<=start&&it.getLong("end_sample")>=end}
    ?:return@mapNotNull null
   val old=LiveDeferredSpeakerReplay.verifiedLabel(oldRow,start,end)?:return@mapNotNull null
   fresh to old
  }
  val aliases=LiveDeferredSpeakerReplay.concordantLabels(anchors)
  var recovered=0
  for(slot in slots){
   if(slot.record.optString("deferred_state") !in setOf("deferred_before_observe","analyzed_not_applied")||
    slot.rows.length()!=1)continue
   val row=slot.rows.getJSONObject(0)
   if(!row.isNull("stable_speaker_id")||row.optString("speaker_display")!="说话人未识别"||
    row.getString("text")!=slot.record.getString("original_vad_text"))continue
   val fresh=labels[slot.record.getInt("index")]?:continue
   val label=if(fresh.key.startsWith("profile:"))fresh else aliases[fresh.key]?:continue
   row.put("speaker_display",label.text).put("stable_speaker_id",label.key).put("learning_allowed",false)
    .put("speaker_status","deferred_raw_audio_replay")
   slot.record.put("display_status","original_vad_transcript_recovered_speaker")
   applied(slot)
   recovered++
  }
  return recovered
 }

 fun start() {
  val useVad = settings.useVad
  val speakerEnabled = settings.speakerEnabled
  val speakerKey = settings.speakerKey
  val vadKey = settings.vadKey
  val threshold = settings.threshold
  val decisionConfig = settings.decisionConfig
  val turnMode = settings.turnMode
  val terms = settings.terms
  val recoveryRequested = settings.recoveryRequested
  var learningRun: VoiceLearningRun? = null
  var reviewRows = emptyList<TranscriptReview.Row>()
  var continuousFileText: ContinuousFileText? = null
  var recorderStarted = false
  var failure = false
  Thread{var recorder:AudioRecord?=null;var engine:OnlineRecognizer?=null;var stream:OnlineStream?=null;var liveSpeaker:LiveSpeakerLabeler?=null;var liveSpeakerError:String?=null;var turnSplitter:LiveSpeakerTurnSegmenter?=null;var captureThread:Thread?=null;var speakerWorker:java.util.concurrent.ExecutorService?=null
   var liveJournal:LiveTranscriptJournal?=null
   var deferredCache:LiveDeferredRecovery?=null
   var checkpointFailed=false
   try{
    if(!startRequested)return@Thread
    val prefs=applicationContext.getSharedPreferences("hotword_test",0)
    if(useVad)learningRun=VoiceLearningRun(applicationContext,enabledAtStart=settings.learn,
     isEnabledNow={prefs.getBoolean("auto_voice_learning",true)})
    val dir=RecordingModels.ensureModels(applicationContext);if(!startRequested)return@Thread;val h=if(terms.isNotEmpty())RecordingModels.hotwordString(applicationContext,terms) else null
    setStatus(if(h==null)"正在加载模型（无热词）…" else "正在加载模型和${terms.size}个热词…")
    engine=OnlineRecognizer(config=OnlineRecognizerConfig(featConfig=FeatureConfig(sampleRate=16000,featureDim=80),modelConfig=OnlineModelConfig(transducer=OnlineTransducerModelConfig(encoder=File(dir,"encoder-1920ms.onnx").path,decoder=File(dir,"decoder-1920ms.onnx").path,joiner=File(dir,"joiner-1920ms.onnx").path),tokens=File(dir,"tokens.txt").path,numThreads=2,provider="cpu",modelType="zipformer2",modelingUnit=if(h==null)"" else "bpe",bpeVocab=if(h==null)"" else File(dir,"bpe.vocab").path),enableEndpoint=false,decodingMethod=if(h==null)"greedy_search" else "modified_beam_search",maxActivePaths=4,hotwordsScore=4.0f))
    if(!useVad)stream=engine.createStream(h?:"");if(!startRequested)return@Thread
    if(speakerEnabled){
     setStatus("正在加载声纹模型…")
     try{liveSpeaker=LiveSpeakerLabeler(assets,applicationContext,speakerKey,threshold,decisionConfig)}
     catch(e:Exception){liveSpeakerError=e.message?:"声纹模型加载失败";android.util.Log.e("HotwordTest","实时声纹初始化失败，继续转写",e)}
     if(!startRequested)return@Thread
    }
    if(turnMode){
     setStatus("正在加载说话人切分模型…")
     try{turnSplitter=LiveSpeakerTurnSegmenter(assets,speakerKey,threshold,context=applicationContext)}
     catch(e:Exception){liveSpeakerError=e.message?:"活动分析模型加载失败";android.util.Log.e("HotwordTest","实时活动分析初始化失败，继续转写",e)}
     if(!startRequested)return@Thread
    }
    val liveConfig=org.json.JSONObject().put("sample_rate",16000).put("asr_model","x-asr-1920ms")
     .put("vad_model",vadKey).put("speaker_enabled",speakerEnabled).put("speaker_model",speakerKey)
     .put("speaker_turns",turnMode).put("speaker_decision",RecordingModels.speakerDecisionJson(decisionConfig))
     .put("decode",if(h==null)"greedy_search" else "modified_beam_search")
     .put("hotwords",h?:org.json.JSONObject.NULL).toString()
    val recoveryConfig=if(recoveryRequested)try{
     LiveDeferredSpeakerReplay.bind(applicationContext,liveConfig,liveSpeaker,dir)
    }catch(e:Exception){
     android.util.Log.w("HotwordTest","无法绑定补分人模型与模板，继续录音",e);null
    }else null
    if(!startRequested)return@Thread
    val min=AudioRecord.getMinBufferSize(16000,AudioFormat.CHANNEL_IN_MONO,AudioFormat.ENCODING_PCM_16BIT);check(min>0){"设备不支持16kHz单声道录音"};recorder=AudioRecord(MediaRecorder.AudioSource.MIC,16000,AudioFormat.CHANNEL_IN_MONO,AudioFormat.ENCODING_PCM_16BIT,maxOf(min,6400));check(recorder.state==AudioRecord.STATE_INITIALIZED){"麦克风初始化失败"};recorder.startRecording();recorderStarted=true;active.set(true);publish{state->if(state.phase==RecordingSession.Phase.PREPARING)state.copy(phase=RecordingSession.Phase.RECORDING) else state};setStatus("正在录音，请说话 · ${if(h==null)"无热词" else "热词${terms.size}个"}");setResult("")
    val queue=java.util.concurrent.ArrayBlockingQueue<FloatArray>(if(turnMode)1200 else 400)
    val overflow=AtomicBoolean(false)
    val captureError=java.util.concurrent.atomic.AtomicReference<String?>(null)
    val captureDevice=recorder
    val reader=Thread {
      try {
       val buffer=ShortArray(800)
       var nextPermissionCheck=0L
       while(active.get() && startRequested){
        val now=android.os.SystemClock.elapsedRealtime()
        if(now>=nextPermissionCheck){
         if(applicationContext.checkSelfPermission(Manifest.permission.RECORD_AUDIO)!=PackageManager.PERMISSION_GRANTED){
          captureError.set("麦克风权限已撤销")
          break
         }
         nextPermissionCheck=now+1000
        }
        val n=captureDevice.read(buffer,0,buffer.size)
        if(n<0){if(startRequested)captureError.set("录音读取失败：$n");break}
        if(n==0)continue
        if(!queue.offer(FloatArray(n){buffer[it]/32768f})) {overflow.set(true);active.set(false);break}
       }
      } catch(e:Throwable){if(startRequested)captureError.set(e.message?:"录音读取异常");active.set(false)}
    }
    captureThread=reader;reader.start();var previous=""
    if(useVad){
     val segments=org.json.JSONArray()
     val turnSlots=mutableListOf<LiveTurnSlot>()
     val pending=java.util.ArrayDeque<PendingLiveTurns>()
     val finished=StringBuilder()
     val speaker=liveSpeaker
     val learner=learningRun
     val splitter=turnSplitter
     val worker=if(splitter!=null)java.util.concurrent.Executors.newSingleThreadExecutor() else null
     speakerWorker=worker
     var splitBacklogCount=0
     var splitErrorCount=0
     var splitEmptyCount=0
     var splitTextMismatchCount=0
     var splitThermalCount=0
     var previewFailed=false
     val inferenceBudget=OptionalInferenceBudget(applicationContext)
     val primary=LiveVadTranscription(engine,h?:""){text->
      showInstantPreview(if(text.isEmpty())"" else "正在识别：$text")
     }
     var observed:Long
     var lastLiveUpdate=0L
     var turnDisplayDirty=false

     try{
      liveJournal=LiveTranscriptJournal.begin(RecordingTaskPersistence.transcriptCheckpoint(applicationContext),liveSource,liveConfig)
     }catch(e:Exception){
      checkpointFailed=true
      android.util.Log.e("HotwordTest","录音正文恢复记录初始化失败",e)
     }
     if(recoveryConfig!=null)try{
      deferredCache=LiveDeferredRecovery.begin(RecordingTaskPersistence.speakerCheckpoint(applicationContext),liveSource,recoveryConfig)
     }catch(e:Exception){
      android.util.Log.w("HotwordTest","无法建立补分人原音缓存，继续录音",e)
     }
     val cache=deferredCache

     fun recoveryPhase(slot:LiveTurnSlot,phase:LiveDeferredRecovery.Stage,persist:Boolean=true){
      slot.record.put("deferred_state",phase.name.lowercase(java.util.Locale.ROOT))
      if(persist&&slot.record.optBoolean("recovery_durable_text")){
       if(cache?.setStage(slot.record.getInt("index"),phase)!=true)slot.record.put("recovery_phase_not_durable",true)
      }
     }

     fun refreshLiveTurns(){
      val now=System.nanoTime()
      if(!turnDisplayDirty||now-lastLiveUpdate<200_000_000L)return
      lastLiveUpdate=now
      turnDisplayDirty=false
      setResult(SpeakerTranscript.live(liveTurnRows(turnSlots,speaker,liveSource)))
     }
     fun keepOriginal(slot:LiveTurnSlot,reason:String){
      slot.record.put("speaker_status",reason).put("display_status","original_vad_transcript")
      slot.rows.optJSONObject(0)?.put("speaker_status",reason)
     }
     fun drainSpeakerWork(wait:Boolean){
      while(pending.isNotEmpty()){
       val task=pending.first
       if(!wait&&!task.result.isDone)break
       pending.removeFirst()
       try{
        val prepared=task.result.get()
        recoveryPhase(task.slot,if(task.observed.get())LiveDeferredRecovery.Stage.ANALYZED_NOT_APPLIED
         else LiveDeferredRecovery.Stage.DEFERRED_BEFORE_OBSERVE,persist=false)
        val turns=prepared.outcome.turns
        val original=task.slot.record.getString("original_vad_text")
        if(!wait && queue.size>=200){
         splitBacklogCount++
         keepOriginal(task.slot,"speaker_turn_skipped_backlog")
         continue
        }
         if(turns.size>1&&!inferenceBudget.allowsExtraWork()){
          splitThermalCount++
          keepOriginal(task.slot,"speaker_turn_skipped_thermal")
          continue
         }
        val texts=if(turns.size==1)listOf(original)
         else turns.map{turn->if(turn.audio.size<1600)"" else decodeSpeakerTurn(engine,h,turn.audio)}
        val shown=when(val alignment=LiveTextAlignment.preserve(original,texts)){
         is LiveTextAlignment.Result.Aligned->alignment.texts
         is LiveTextAlignment.Result.Fallback->{
          when(alignment){
           LiveTextAlignment.Result.Fallback.EMPTY->splitEmptyCount++
           LiveTextAlignment.Result.Fallback.CONTENT_MISMATCH->splitTextMismatchCount++
          }
          keepOriginal(task.slot,alignment.status)
          recoveryPhase(task.slot,LiveDeferredRecovery.Stage.ALIGNMENT_FAILED)
          continue
         }
        }
        val rows=prepared.rows
        for(i in shown.indices)rows.getJSONObject(i).put("text",shown[i])
        val segmentIndex=task.slot.record.getInt("index")
        LiveRecoveredResult.bindRows(rows,liveSource,segmentIndex)
        if(task.slot.record.optBoolean("recovery_durable_text"))try{
         if(cache?.saveAttributions(segmentIndex,LiveRecoveredResult.checkpointRows(rows))!=true)
          task.slot.record.put("recovery_attributions_not_durable",true)
        }catch(e:Exception){
         task.slot.record.put("recovery_attributions_not_durable",true)
         android.util.Log.w("HotwordTest","补分人人物检查点写入失败",e)
        }
        task.slot.rows=rows
        task.slot.resolved=true
        task.slot.record.put("speaker_turns",rows)
         .put("speaker_status","speaker_activity_split_experimental").put("identity_status","unverified")
         .put("display_status","speaker_turns")
         .put("context_start_sample",prepared.outcome.contextStart).put("context_end_sample",prepared.outcome.contextEnd)
         .put("diarization_ms",prepared.activityMs).put("speaker_turns_total_ms",(System.nanoTime()-prepared.startedAt)/1000000.0)
        recoveryPhase(task.slot,if(task.observed.get())LiveDeferredRecovery.Stage.RESOLVED
         else LiveDeferredRecovery.Stage.DEFERRED_BEFORE_OBSERVE)
        turnDisplayDirty=true
        // Only completed speaker rows and their own raw candidates may reach learning.
        try{learner?.collectPrioritized(rows,prepared.pure,prepared.unresolved,liveSource,"")}
        catch(e:Exception){android.util.Log.e("HotwordTest","实时声纹学习候选筛选失败",e)}
       }catch(e:InterruptedException){throw e}
       catch(e:Exception){
        splitErrorCount++
        keepOriginal(task.slot,"speaker_turn_split_failed")
        recoveryPhase(task.slot,if(task.observed.get())LiveDeferredRecovery.Stage.ANALYZED_NOT_APPLIED else LiveDeferredRecovery.Stage.FAILED)
        android.util.Log.e("HotwordTest","实时分人失败，保留原转写",e)
       }
      }
      refreshLiveTurns()
     }
     val segmenter=VadLiveSegmenter(assets,vadKey,if(splitter!=null)5*16000 else 0){seg->
      val startMs=seg.startSample*1000/16000
      val endMs=seg.endSample*1000/16000
      val t=primary.finish(seg)
      val record=org.json.JSONObject().put("index",seg.index).put("start_sample",seg.startSample).put("end_sample",seg.endSample)
       .put("source",liveSource)
       .put("segment_id","$liveSource:${seg.index}")
       .put("start_ms",startMs).put("end_ms",endMs).put("vad_start_sample",seg.vadStartSample).put("vad_end_sample",seg.vadEndSample)
       .put("overlap_clipped",seg.overlapClipped).put("text",t).put("audio_queue_blocks",queue.size)
       .put("word_timestamps",org.json.JSONObject.NULL)
      val journal=liveJournal
      if(journal!=null&&!checkpointFailed)try{
       check(journal.append(LiveTranscriptJournal.Segment(seg.index,seg.startSample,seg.endSample,t))){"该录音已失去恢复记录的写入权"}
      }catch(e:Exception){
       checkpointFailed=true
       setStatus("录音继续 · 正文恢复记录中断")
       android.util.Log.e("HotwordTest","录音正文恢复记录写入失败",e)
      }
      segments.put(record)
      if(turnMode){
       val originalRows=org.json.JSONArray()
       if(t.isNotBlank())originalRows.put(org.json.JSONObject()
        .put("start_sample",seg.startSample).put("end_sample",seg.endSample).put("start_ms",startMs).put("end_ms",endMs)
        .put("text",t).put("speaker_display","说话人未识别").put("learning_allowed",false))
       LiveRecoveredResult.bindRows(originalRows,liveSource,seg.index)
       val slot=LiveTurnSlot(record,originalRows)
       turnSlots.add(slot)
       record.put("original_vad_text",t).put("speaker_turns",originalRows)
       val durableText=if(cache==null)false else try{
        cache.append(LiveDeferredRecovery.Segment(seg.index,seg.startSample,seg.endSample,seg.vadStartSample,
         seg.vadEndSample,seg.contextStartSample,seg.contextStartSample+seg.contextAudio.size,t))
       }catch(e:Exception){
        android.util.Log.w("HotwordTest","补分人任务记录写入失败",e);false
       }
       record.put("recovery_durable_text",durableText)
        .put("recovery_context_start_sample",seg.contextStartSample)
        .put("recovery_context_end_sample",seg.contextStartSample+seg.contextAudio.size)
       recoveryPhase(slot,LiveDeferredRecovery.Stage.CAPTURED,persist=false)
       when{
        t.isBlank()->keepOriginal(slot,"empty_asr")
        splitter==null || worker==null->{
         splitErrorCount++
         keepOriginal(slot,"speaker_turn_split_unavailable")
         recoveryPhase(slot,LiveDeferredRecovery.Stage.DEFERRED_BEFORE_OBSERVE)
        }
        pending.size>=2 || queue.size>=200->{
         splitBacklogCount++
         keepOriginal(slot,"speaker_turn_skipped_backlog")
         recoveryPhase(slot,LiveDeferredRecovery.Stage.DEFERRED_BEFORE_OBSERVE)
        }
        !inferenceBudget.allowsExtraWork()->{
         splitThermalCount++
         keepOriginal(slot,"speaker_turn_skipped_thermal")
         recoveryPhase(slot,LiveDeferredRecovery.Stage.DEFERRED_BEFORE_OBSERVE)
        }
        else->{
         keepOriginal(slot,"speaker_turn_pending")
         recoveryPhase(slot,LiveDeferredRecovery.Stage.QUEUED)
         val observed=AtomicBoolean(false)
         val task=worker.submit(java.util.concurrent.Callable{
          val started=System.nanoTime()
          val raw=splitter.split(seg,source=liveSource)
          val pure=speaker?.observe(seg.contextAudio,liveSource,seg.contextStartSample,raw.evidence).orEmpty()
          if(speaker!=null){
           observed.set(true)
           if(durableText)cache?.setStage(seg.index,LiveDeferredRecovery.Stage.ANALYZED_NOT_APPLIED)
          }
          val unresolved=speaker?.takeUnresolvedLearningCandidates(liveSource).orEmpty()
          val split=if(speaker!=null)splitter.split(seg,raw.evidence,liveSource,speaker.activityEvidence(liveSource)) else raw
          val rows=describeSpeakerTurns(split)
          PreparedLiveTurns(split,speaker?.resolve(rows,liveSource)?:rows,pure,unresolved,
           if(speaker!=null)raw.inferenceMs+split.inferenceMs else raw.inferenceMs,started)
         })
         pending.addLast(PendingLiveTurns(slot,task,observed))
        }
       }
       turnDisplayDirty=turnDisplayDirty||t.isNotBlank()
       refreshLiveTurns()
       return@VadLiveSegmenter
      }
      val voiceStart=System.nanoTime()
      var livePure=emptyList<SpeechEvidence.PureCandidate>()
      var liveUnresolved=emptyList<SpeechEvidence.PureCandidate>()
      val voice=if(speaker!=null && t.isBlank()) org.json.JSONObject()
       .put("speaker",org.json.JSONObject().put("speaker_id",org.json.JSONObject.NULL).put("speaker_status","empty_asr_not_grouped"))
       .put("identity",org.json.JSONObject().put("status","not_evaluated_empty_asr"))
       .put("display","无文字")
       .put("voice_gate","ASR结果为空，未进行声纹归组")
      else try{
       speaker?.classifyWithEvidence(seg.samples,liveSource,seg.startSample)?.let{classified->
        livePure=classified.pureCandidates
        liveUnresolved=classified.unresolvedCandidates
        classified.voice
       }
      }catch(e:Exception){android.util.Log.e("HotwordTest","实时声纹识别失败，继续转写",e);null}
      val voiceMs=(System.nanoTime()-voiceStart)/1000000.0
      val sp=voice?.optJSONObject("speaker")
      val identity=voice?.optJSONObject("identity")
      val display=if(!speakerEnabled)"" else voice?.optString("display")?:"待确认"
      record.put("speaker_id",sp?.opt("speaker_id")?:org.json.JSONObject.NULL)
       .put("speaker_status",sp?.optString("speaker_status")?:if(speakerEnabled)"comparison_failed" else "not_implemented")
       .put("speaker_similarity",sp?.opt("similarity_to_previous")?:org.json.JSONObject.NULL)
       .put("speaker_threshold",sp?.opt("threshold")?:org.json.JSONObject.NULL)
       .put("speaker_display",if(display.isEmpty())org.json.JSONObject.NULL else display)
       .put("voice_identity",identity?:org.json.JSONObject.NULL).put("voice_gate",voice?.opt("voice_gate")?:org.json.JSONObject.NULL)
       .put("single_speaker_status","not_verified").put("overlap_status","not_checked").put("voice_process_ms",voiceMs)
       .put("confidence",org.json.JSONObject.NULL)
      if(t.isNotBlank()){
       val rows=org.json.JSONArray().put(record)
       learner?.collectClassifiedLive(rows,livePure,voice,liveSource,"")
       learner?.collectUnresolvedClassifiedLive(rows,livePure,liveUnresolved,voice,liveSource,"")
      }
      val label=SpeakerTranscript.segmentLabel(record).ifBlank{"未区分"}
      val line=SpeakerTranscript.line(startMs,endMs,label,t)
      if(line.isNotEmpty())finished.append(line).append('\n')
      setResult(finished.toString().trimEnd('\n'))
     }
     try{
      setStatus(if(liveSpeakerError!=null)"声纹不可用，继续转写；语音停顿后提交片段" else "VAD已开启：讲话时预览，停顿后提交片段")
      while(reader.isAlive||queue.isNotEmpty()){
       queue.poll(100,java.util.concurrent.TimeUnit.MILLISECONDS)?.let{samples->
        cache?.offerPcm(segmenter.inputSamples(),samples)
        segmenter.accept(samples)
        if(startRequested&&queue.size<8&&!previewFailed&&inferenceBudget.allowsExtraWork()){
         try{primary.preview(segmenter.previewPrefix(),segmenter::copyRetainedAudio)}catch(e:Exception){
          previewFailed=true
          primary.close()
          android.util.Log.w("HotwordTest","语音预览不可用，继续提交正式转写",e)
         }
        }else primary.hidePreview()
       }
       drainSpeakerWork(wait=false)
      }
      reader.join()
      segmenter.finish()
      observed=segmenter.inputSamples()
     }finally{try{primary.close()}finally{segmenter.close()}}
     try{recorder.stop()}catch(e:IllegalStateException){
      captureError.compareAndSet(null,e.message?:"结束录音时读取状态异常")
     }
     if(destroyed){
      for(task in pending){
       task.result.cancel(true)
       splitBacklogCount++
       keepOriginal(task.slot,"speaker_turn_cancelled")
       recoveryPhase(task.slot,if(task.observed.get())LiveDeferredRecovery.Stage.ANALYZED_NOT_APPLIED else LiveDeferredRecovery.Stage.DEFERRED_BEFORE_OBSERVE)
      }
      pending.clear()
     }
     beginEnding()
     if(turnMode && pending.isNotEmpty()){
      setStatus("录音已结束，正在完成分人…")
      drainSpeakerWork(wait=true)
     }
     cache?.finishAudio()
     val recoverySnapshot=cache?.snapshot()
     val recoveredCount=if(!destroyed&&recoverySnapshot!=null&&inferenceBudget.allowsExtraWork()&&turnSlots.any{
       it.record.optString("deferred_state") in setOf("deferred_before_observe","analyzed_not_applied")
      }){
      setStatus("录音已结束，正在补分人…")
      val stop=AtomicBoolean(false)
      deferredReplayStop=stop
      publish { it.copy(supplementRunning = true) }
      try{
       val replay=LiveDeferredSpeakerReplay.replay(applicationContext,RecordingTaskPersistence.speakerCheckpoint(applicationContext),recoverySnapshot){
        !destroyed&&!stop.get()&&inferenceBudget.allowsExtraWork()
       }
       if(destroyed||stop.get())0 else{
        applyDeferredLabels(turnSlots,speaker,liveSource,replay.labels){slot->
         recoveryPhase(slot,LiveDeferredRecovery.Stage.RESOLVED)
         if(slot.record.optBoolean("recovery_durable_text"))cache?.saveAttributions(
          slot.record.getInt("index"),LiveRecoveredResult.checkpointRows(slot.rows))
        }
       }
      }catch(e:Exception){
       android.util.Log.w("HotwordTest","实时录音补分人失败，保留原文和待定",e);0
      }finally{deferredReplayStop=null;publish { it.copy(supplementRunning = false) }}
     }else 0
     val displayedTurns=if(turnMode)liveTurnRows(turnSlots,speaker,liveSource,reconcile=true) else null
     val finalText=displayedTurns?.let(SpeakerTranscript::live)?:finished.toString().trimEnd('\n')
     setResult(finalText)
     if(destroyed){
      learner?.cancel()
     }else{
      setStatus("录音已结束，正在本地筛选声纹候选…")
      learner?.finish()
     }
     val audioError=captureError.get()
     val payload=org.json.JSONObject().put("voice_learning",learner?.json())
      .put("status",when{destroyed->"service_interrupted";overflow.get()->"queue_overflow";audioError!=null->"capture_error";else->"completed"})
      .put("capture_error",audioError?:org.json.JSONObject.NULL).put("mode","live_vad_segments")
      .put("live_source",liveSource).put("transcript_checkpoint_interrupted",checkpointFailed)
      .put("config",recoveryConfig?.let{org.json.JSONObject(it)}?:org.json.JSONObject.NULL)
      .put("deferred_recovery",org.json.JSONObject().put("requested",recoveryRequested)
       .put("cache_available",recoverySnapshot!=null).put("durable_pcm_samples",recoverySnapshot?.durableSamples?:0)
       .put("pcm_complete",recoverySnapshot?.audioComplete==true&&recoverySnapshot.durableSamples==observed&&!destroyed&&!overflow.get()&&audioError==null)
       .put("unavailable_pcm_from_sample",recoverySnapshot?.durableSamples?.takeIf{it<observed}?:org.json.JSONObject.NULL)
       .put("last_durable_text_sample",recoverySnapshot?.entries?.lastOrNull()?.segment?.end?:0)
       .put("applied_labels",recoveredCount))
      .put("speaker_split_backlog_skipped",splitBacklogCount).put("speaker_split_failures",splitErrorCount)
       .put("speaker_split_thermal_skipped",splitThermalCount)
      .put("speaker_split_empty_asr",splitEmptyCount).put("speaker_split_text_mismatches",splitTextMismatchCount)
      .put("vad_model",VadModelFactory.name(vadKey)).put("sample_rate",16000).put("input_samples",observed).put("segments",segments)
      .put("speaker_status",if(speaker!=null)"experimental_segment_assignment" else if(speakerEnabled)"initialization_failed" else "not_implemented")
      .put("speaker_error",liveSpeakerError?:org.json.JSONObject.NULL)
      .put("speaker_model",if(speakerEnabled)SpeakerModels.name(speakerKey) else org.json.JSONObject.NULL)
      .put("speaker_threshold_status",if(speaker==null)org.json.JSONObject.NULL else "uncalibrated")
      .put("speaker_clustering_threshold",if(splitter==null)org.json.JSONObject.NULL else threshold)
      .put("identity_status",if(!speakerEnabled)"not_implemented" else if(speaker==null)"initialization_failed" else "experimental_vad_segment_candidate")
      .put("single_speaker_status",if(speakerEnabled)"not_verified" else "not_applicable")
      .put("overlap_status",if(splitter!=null)"predicted_per_turn" else if(speakerEnabled)"not_checked" else "not_applicable")
      .put("word_timestamp_status","not_implemented").put("time_source","本次录音采样偏移；片段边界非词级时间")
       .put("partial_scope","讲话中的界面预览；识别正文以VAD提交片段为准")
      .put("speaker_decision_config",RecordingModels.speakerDecisionJson(decisionConfig))
      .put("transcript_scope",if(turnMode)"speaker_turns_with_vad_fallback" else "vad_segments")
     if(displayedTurns!=null){
      payload.put("speaker_turn_transcripts",displayedTurns)
      val original=ContinuousFileText.originalText((0 until segments.length()).map{segments.getJSONObject(it).getString("original_vad_text")})
      payload.put("original_vad_transcript_text",original)
      if(original.isNotEmpty()){
       val completedOriginal=ContinuousFileText(null,dir,h?:"",emptyList(),original=original)
       continuousFileText=completedOriginal
      }
     }
     RecordingTaskPersistence.save(applicationContext,payload,finalText,durable=liveJournal!=null)
     try{liveJournal?.discard()}catch(e:Exception){
      android.util.Log.w("HotwordTest","清理已完成录音的恢复记录失败",e)
     }
     if(!overflow.get() && audioError==null)reviewRows=TranscriptReview.fromResult(payload)
     val details=mutableListOf<String>()
     if(destroyed)details.add("录音任务中断，已保存处理到的内容")
     if(overflow.get())details.add("音频采集缓冲区已满，录音提前结束")
     if(audioError!=null)details.add(audioError)
     if(checkpointFailed)details.add("正文恢复记录中断")
     if(recoveryRequested&&recoverySnapshot==null)details.add("补分人缓存不可用")
     if(recoverySnapshot!=null&&recoverySnapshot.durableSamples<observed){
      details.add("可补分人的原音保存至${recoverySnapshot.durableSamples/16000}秒")
     }
     if(recoveredCount>0)details.add("已补分人${recoveredCount}段")
     val fallbackCount=splitBacklogCount+splitErrorCount+splitEmptyCount+splitTextMismatchCount+splitThermalCount
     if(fallbackCount>0)details.add("保留"+fallbackCount+"段原转写，人物待定")
     if(splitTextMismatchCount>0)details.add("${splitTextMismatchCount}段分人文字未对齐")
     if(splitEmptyCount>0)details.add("${splitEmptyCount}段分人转写为空")
     if(liveSpeakerError!=null)details.add("部分声纹功能不可用")
     if(finalText.isEmpty())details.add("未识别到可显示的文字")
     setStatus((listOf(if(details.isEmpty())"识别完成" else "识别结束")+details+listOfNotNull(learner?.summary())).joinToString(" · "))
     return@Thread
    }
    val wholeStream=checkNotNull(stream)
    var inputSamples=0L
    while(reader.isAlive || queue.isNotEmpty()){
      val samples=queue.poll(100,java.util.concurrent.TimeUnit.MILLISECONDS) ?: continue
      inputSamples+=samples.size
      wholeStream.acceptWaveform(samples,16000)
      while(engine.isReady(wholeStream))engine.decode(wholeStream)
      val result=engine.getResult(wholeStream).text
      val partial=SpeakerTranscript.line(0L,inputSamples*1000/16000,"未区分",result)
      if(partial!=previous){previous=partial;setResult(partial)}
    }
    reader.join()
    val audioError=captureError.get()
    recorder.stop();beginEnding();wholeStream.acceptWaveform(FloatArray((1920+660)*16),16000);wholeStream.inputFinished()
    while(engine.isReady(wholeStream))engine.decode(wholeStream)
    val speech=engine.getResult(wholeStream).text
    val endMs=inputSamples*1000/16000
    val finalText=SpeakerTranscript.line(0L,endMs,"未区分",speech)
    val payload=org.json.JSONObject().put("status",when{destroyed->"service_interrupted";overflow.get()->"queue_overflow";audioError!=null->"capture_error";else->"completed"})
     .put("capture_error",audioError?:org.json.JSONObject.NULL)
     .put("live_source",liveSource).put("mode","live_whole_recording").put("transcript_scope","whole_recording").put("text",speech)
     .put("start_ms",0).put("end_ms",endMs).put("sample_rate",16000).put("input_samples",inputSamples)
     .put("time_source","本次实际录音输入区间，非词级时间").put("speaker_id",org.json.JSONObject.NULL)
     .put("word_timestamps",org.json.JSONObject.NULL).put("confidence",org.json.JSONObject.NULL)
    setResult(finalText)
    RecordingTaskPersistence.save(applicationContext,payload,finalText)
    if(!overflow.get() && speech.isNotBlank()){
     val prefix=SpeakerTranscript.line(0L,endMs,"未区分","§").removeSuffix("§")
     reviewRows=listOf(TranscriptReview.Row("",prefix,speech))
    }
    setStatus(when{
     destroyed->"录音任务中断，已保存处理到的内容"
     audioError!=null->"$audioError，已保存处理到的内容"
     overflow.get()->"识别处理跟不上录音，缓冲区已满，录音提前结束；结果可能不完整"
     finalText.isEmpty()->"未识别到文字"
     else->"识别完成"
    })
   }catch(e:Throwable){failure=true;learningRun?.cancel();reviewRows=emptyList();setStatus("识别失败：${e.message?:e.javaClass.simpleName}");android.util.Log.e("HotwordTest","识别失败",e)}finally{
    active.set(false);startRequested=false
    try{liveJournal?.close()}catch(e:Exception){android.util.Log.w("HotwordTest","关闭录音检查点失败",e)}
    try{if(recorder?.recordingState==AudioRecord.RECORDSTATE_RECORDING)recorder.stop()}catch(_:Exception){}
    speakerWorker?.shutdownNow()
    var interrupted=false
    while(captureThread?.isAlive==true){
     try{captureThread.join()}catch(_:InterruptedException){interrupted=true}
    }
    try{deferredCache?.close()}catch(e:Exception){android.util.Log.w("HotwordTest","关闭原音缓存失败",e)}
    speakerWorker?.let{worker->
     while(!worker.isTerminated){
      try{worker.awaitTermination(1,java.util.concurrent.TimeUnit.SECONDS)}catch(_:InterruptedException){interrupted=true}
     }
    }
    try{turnSplitter?.close()}catch(_:Exception){}
    try{liveSpeaker?.close()}catch(_:Exception){}
    try{recorder?.release()}catch(_:Exception){}
    try{stream?.release()}catch(_:Exception){}
    try{engine?.release()}catch(_:Exception){}
    if(interrupted)Thread.currentThread().interrupt()
    if(!recorderStarted){
     if(!failure&&!destroyed)setStatus("已停止录音")
     if(!failure)try{learningRun?.cancel()}catch(e:Exception){
      android.util.Log.w("HotwordTest","清理未开始的录音任务失败",e)
     }
     learningRun=null
    }
    finished(failure||destroyed, reviewRows, continuousFileText, learningRun)
   }
  }.start()
 }
}
