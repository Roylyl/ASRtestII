package org.hotwordtest

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import java.util.zip.ZipInputStream
import android.graphics.Color
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Bundle
import android.widget.*
import android.view.*
import com.k2fsa.sherpa.onnx.*
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity:Activity(){
 private companion object {
  const val CONTINUOUS_EXPORT_REQUEST=46
  const val RESUME_ZIP_REQUEST=47
 }
 private var continuousFileText:ContinuousFileText?=null
 private var continuousRunning=false
 private var continuousDialog:android.app.AlertDialog?=null
 private var pendingContinuousExport:String?=null
 private val blue=Color.rgb(0,122,255); private val bg=Color.rgb(242,242,247)
 private val groups get() = WordPacks.groups
 private val prefs by lazy { getSharedPreferences("hotword_test",0) }
 private val cloudSettings by lazy { CloudSettings(applicationContext) }
 private val updateUi by lazy { UpdateUi(this) }
 private val active=AtomicBoolean(false); @Volatile private var destroyed=false; @Volatile private var diarizationRunning=false
 private var page=0; private var status="准备就绪"; private var transcript:CharSequence="点击“开始手机录音”，或导入WAV/ZIP。"; @Volatile private var startRequested=false
 private var instantPreview=""
 private lateinit var instantView:TextView
 private var polishText="完成转写后，可使用设置中的云端模型勘误。"
 private var summaryText="勘误完成后在此显示摘要。"
 private var polishPhase=0
 private var completedEdit:TranscriptReview.Edited?=null
 private var editTarget:Pair<String,String>?=null
 private var importedDraft=false
 private var readingDraft=false
 @Volatile private var polishRunning=false
 @Volatile private var recognitionBusy=false
 @Volatile private var deferredReplayStop:AtomicBoolean?=null
 @Volatile private var reviewRows:List<TranscriptReview.Row> = emptyList()
 private var polishWorker:Thread?=null
 private var learningRun:VoiceLearningRun?=null
 private var learningLiveSource=""
 private var learningAction:TextView?=null
 private var learningCandidatesAction:TextView?=null
 private var learningManageAction:TextView?=null
 private var learningEvaluationAction:TextView?=null


 private var recognitionSource="手机麦克风或导入文件"
 private var reviewNote=""
 private fun sourceStatus(value:String)=(if(recognitionSource.isEmpty())value else "来源：$recognitionSource · $value")+
  if(reviewNote.isEmpty())"" else " · $reviewNote"
 private fun beginRecognition(source:String,collectLearning:Boolean=true,automaticLearningAtStart:Boolean=prefs.getBoolean("auto_voice_learning",true)){
  clearContinuousFileText()
  learningRun?.cancel()
  val learningPrefs=prefs
  learningRun=if(collectLearning)VoiceLearningRun(applicationContext,
   enabledAtStart=automaticLearningAtStart,
   isEnabledNow={learningPrefs.getBoolean("auto_voice_learning",true)}) else null
  learningLiveSource="live:"+java.util.UUID.randomUUID()
  recognitionSource=source
  reviewNote=""
  recognitionBusy=true
  reviewRows=emptyList()
  completedEdit=null
  importedDraft=false
  editTarget=null
  polishText="等待本次转写完成"
  summaryText="勘误完成后在此显示摘要。"
 }
 private fun idleForReview():Boolean = !recognitionBusy && !active.get() && !startRequested &&
  !diarizationRunning && !polishRunning && !readingDraft && !continuousRunning && !VoiceLearningCorrectionsUi.isBusy && !learningEvaluation.isBusy && !destroyed
 private fun hasReviewMaterial() = reviewRows.isNotEmpty() || importedDraft
 private fun reusableEdit(target:Pair<String,String>)=completedEdit?.takeIf{importedDraft || editTarget==target}

 private fun cloudReady(settings:CloudSettings.Summary)=settings.hasApiKey &&
  settings.endpoint.isNotBlank() && settings.model.isNotBlank()

 private fun offerCloudSettings(){
  hapticDialog().setTitle("请先接入云端模型")
   .setMessage("请到设置填写服务地址、API Key和模型名称。保存后回到测试页，"+if(importedDraft)"点击“重新生成摘要”。" else "再开始勘误并总结。")
   .setNegativeButton("稍后"){dialog,_->dialogTap(dialog)}
   .setPositiveButton("去设置"){dialog,_->
    dialogTap(dialog)
    page=4
    render()
    openCloudModelSettings()
   }.show()
 }

 // Old releases could copy the bundled weights here when the asset could not be memory mapped.
 private fun clearRetiredModelCache(){
  val folder=File(noBackupFilesDir,"qwen")
  if(!folder.isDirectory)return
  folder.listFiles()?.filter{it.isFile&&(it.extension in setOf("gguf","part","tmp"))}?.forEach{it.delete()}
  folder.delete()
 }

 private fun updatePolishUi(change:()->Unit){
  runOnUiThread{if(!destroyed){change();refreshPolishUi()}}
 }

 private fun displayRows(rows:List<TranscriptReview.Row>):List<TranscriptReview.Row>{
  val names=TranscriptPresentation.Names()
  return rows.map{it.copy(prefix=names.line(it.prefix))}
 }
 private fun startPolish(){
  if(!idleForReview())return
  val settings=cloudSettings.summary()
  if(!cloudReady(settings)){offerCloudSettings();return}
  if(!hasReviewMaterial())return
  val rows=displayRows(reviewRows)
  val target=settings.endpoint to settings.model
  val previous=reusableEdit(target)
  polishRunning=true
  polishPhase=if(previous==null)1 else 2
  if(previous==null)polishText="正在请求云端模型勘误…"
  summaryText=if(previous==null)"等待转写勘误完成。" else "正在用已有勘误稿重新生成摘要…"
  refreshPolishUi()
  polishWorker=Thread{
   val cancelled={destroyed || Thread.currentThread().isInterrupted}
   var correction=previous
   try{
    val client=CloudChatClient(cloudSettings)
    var correctionPart=""
    val correctionProgress=CloudChatClient.Progress(
     thinking={val hint="${correctionPart}模型正在思考勘误内容…";updatePolishUi{polishText=hint}},
     writing={val hint="${correctionPart}正在接收校对结果…";updatePolishUi{polishText=hint}}
    )
    val correct=TranscriptReview.Completion {system,user,stop->
     android.util.Log.i("CloudReview","task=correction request chars="+user.length)
     val response=client.complete(system,user,0,stop,correctionProgress)
     android.util.Log.i("CloudReview","task=correction completed reasoning="+response.reasoningContentPresent+" prompt_tokens="+response.promptTokens)
     response.text
    }
    val edited=previous?:TranscriptReview.correct(correct,rows,cancelled){_,total->
     correctionPart=if(total==1)"" else "全文超出上下文，分块处理 · "
     val hint="${correctionPart}正在结合全文勘误…"
     updatePolishUi{polishText=hint}
    }
    correction=edited
    updatePolishUi{
     polishText=TranscriptReview.render(edited.rows)
     reviewNote=edited.warning
     if(page==0&&::statusView.isInitialized)statusView.text=sourceStatus(status)
     polishPhase=2
     summaryText="正在根据勘误稿生成内容摘要…"
    }
    val partial=StringBuilder()
    var nextPreview=0L
    val progress=CloudChatClient.Progress(
     thinking={updatePolishUi{summaryText="模型正在结合全部内容深度思考总体摘要…"}},
     content={delta->
      partial.append(delta)
      val now=android.os.SystemClock.elapsedRealtime()
      if(now>=nextPreview){nextPreview=now+180;val preview=partial.toString();updatePolishUi{summaryText=preview}}
     }
    )
    val summarize=TranscriptReview.Completion {system,user,stop->
     partial.setLength(0)
     android.util.Log.i("CloudReview","task=summary request chars="+user.length)
     val response=client.complete(system,user,0,stop,progress)
     android.util.Log.i("CloudReview","task=summary completed reasoning="+response.reasoningContentPresent+" prompt_tokens="+response.promptTokens)
     response.text
    }
    val extract=TranscriptReview.Completion {system,user,stop->
     android.util.Log.i("CloudReview","task=summary_internal request chars="+user.length)
     client.complete(system,user,0,stop,CloudChatClient.Progress(thinking={})).text
    }
    val summary=TranscriptReview.summarize(summarize,edited.rows,cancelled,{hint->updatePolishUi{summaryText=hint}},extract)
    updatePolishUi{summaryText=summary;completedEdit=edited;editTarget=target}
   }catch(e:Throwable){
    val completed=correction
    updatePolishUi{
     if(completed==null){polishText="勘误未完成：${e.message?:e.javaClass.simpleName}";summaryText="等待勘误完成。"}
     else{
      completedEdit=completed;editTarget=target
      summaryText="摘要未完成：${e.message?:e.javaClass.simpleName}。再次点击可重试摘要。"
     }
    }
   }finally{updatePolishUi{polishRunning=false;polishPhase=0;polishWorker=null}}
  }.apply{start()}
 }
 private val learningEvaluation:VoiceLearningEvaluationUi by lazy { VoiceLearningEvaluationUi(this,{selectedSpeakerModel()},{idleForReview()},{if(!destroyed)render()}) }
 private val voiceEnrollment by lazy { VoiceEnrollmentDialog(this,{selectedSpeakerModel()},{idleForReview()},{if(!destroyed)render()}) }
 private lateinit var content:LinearLayout; private lateinit var statusView:TextView; private lateinit var resultView:TextView
 private lateinit var ramView:TextView
 private var ramText="RAM占用：— MB\n本机：— / — MB"
 private var ramMonitor:java.util.concurrent.ScheduledExecutorService?=null
 override fun onStart(){
  super.onStart()
  val worker=java.util.concurrent.Executors.newSingleThreadScheduledExecutor()
  val manager=getSystemService(android.app.ActivityManager::class.java)
  val info=android.app.ActivityManager.MemoryInfo()
  ramMonitor=worker
  worker.scheduleWithFixedDelay({
   val pssKiB=android.os.Debug.getPss()
   manager.getMemoryInfo(info)
   fun mb(bytes:Long)=(bytes.coerceAtLeast(0)+500000L)/1000000L
   val appMb=if(pssKiB>0)mb(pssKiB*1024).toString() else "—"
   val reading="RAM占用：$appMb MB\n本机：${mb(info.totalMem-info.availMem)} / ${mb(info.totalMem)} MB"
   runOnUiThread{
    if(ramMonitor===worker && !destroyed){
     ramText=reading
     if(::ramView.isInitialized && ramView.text!=reading)ramView.text=reading
    }
   }
  },0,2,java.util.concurrent.TimeUnit.SECONDS)
 }
 override fun onResume(){super.onResume();updateUi.resume()}
 override fun onPause(){updateUi.pause();super.onPause()}
 private fun dp(n:Int)=(n*resources.displayMetrics.density).toInt()
 private fun speakerThreshold():Double=prefs.getInt("speaker_group_threshold",SpeakerDefaults.NATIVE_SIMILARITY_PERCENT).coerceIn(0,100)/100.0
 private fun speakerMatchThreshold():Double=prefs.getInt("speaker_match_threshold",SpeakerDefaults.MATCH_PERCENT).coerceIn(0,100)/100.0
 private fun speakerNewMaxSimilarity():Double=prefs.getInt("speaker_new_max_similarity",SpeakerDefaults.NEW_MAX_PERCENT).coerceIn(0,100)/100.0
 private fun speakerMinMargin():Double=prefs.getInt("speaker_min_margin",SpeakerDefaults.MARGIN_PERCENT).coerceIn(0,100)/100.0
 private fun speakerDecisionConfig():SpeakerDecisionConfig=SpeakerDecisionConfig(
  strongMatch=speakerMatchThreshold(),weakMatch=SpeakerDefaults.WEAK_MATCH_PERCENT/100.0,
  newSpeakerMax=speakerNewMaxSimilarity(),ambiguityMargin=speakerMinMargin(),clusterThreshold=speakerThreshold())
 private fun speakerDecisionJson(config:SpeakerDecisionConfig):org.json.JSONObject=org.json.JSONObject()
  .put("strong_match",config.strongMatch).put("weak_match",config.weakMatch)
  .put("new_speaker_max_similarity",config.newSpeakerMax).put("ambiguity_margin",config.ambiguityMargin).put("anonymous_cluster_threshold",config.clusterThreshold)
  .put("status","experimental_uncalibrated")
 // Initialize missing defaults only; never overwrite values from older installations.
 private fun initializeSpeakerPipelineDefaults(){
  if(prefs.getBoolean("speaker_pipeline_defaults_1_10",false))return
  val edit=prefs.edit()
  if(!prefs.contains("file_vad"))edit.putBoolean("file_vad",true)
  if(!prefs.contains("speaker_enabled"))edit.putBoolean("speaker_enabled",true)
  if(!prefs.contains("live_speaker_turns"))edit.putBoolean("live_speaker_turns",true)
  if(!prefs.contains("vad_model"))edit.putString("vad_model",VadModelFactory.SILERO)
  if(!prefs.contains("speaker_model"))edit.putString("speaker_model",SpeakerModels.CAM)
  if(!prefs.contains("speaker_group_threshold"))edit.putInt("speaker_group_threshold",SpeakerDefaults.NATIVE_SIMILARITY_PERCENT)
  val saved=edit.putBoolean("speaker_pipeline_defaults_1_10",true).commit()
  if(!saved)android.util.Log.e("HotwordTest","默认声纹配置保存失败")
 }
 private fun text(s:String,size:Int=15,color:Int=Color.DKGRAY):TextView = TextView(this).apply { text=s; textSize=size.toFloat();setTextColor(color) }
 private fun round(color:Int,r:Int=18)=GradientDrawable().apply {setColor(color);cornerRadius=dp(r).toFloat()}
 private fun styleSwitch(s:Switch){s.minHeight=dp(48)}
 private inner class AppleSwitch:Switch(this){
  private val pen=Paint(Paint.ANTI_ALIAS_FLAG)
  private val tapSlop=ViewConfiguration.get(context).scaledTouchSlop
  private var downX=0f;private var downY=0f
  init{minHeight=dp(48);background=null}
  private fun insideSwitch(x:Float,y:Float):Boolean{val h=dp(31).toFloat();val left=width-dp(51).toFloat();val right=width.toFloat();val top=(height-h)/2f;val r=h/2f;if(x<left||x>right||y<top||y>top+h)return false;val cx=x.coerceIn(left+r,right-r);val dx=x-cx;val dy=y-(top+r);return dx*dx+dy*dy<=r*r}
  override fun onDraw(c:Canvas){
   val h=dp(31).toFloat();val w=dp(51).toFloat();val right=width.toFloat();val left=right-w;val top=(height-h)/2f
   pen.color=if(isChecked)Color.rgb(52,199,89) else Color.rgb(229,229,234);pen.style=Paint.Style.FILL;c.drawRoundRect(left,top,right,top+h,h/2,h/2,pen)
   val r=dp(13).toFloat();val x=if(isChecked)right-dp(15) else left+dp(15);val y=top+h/2
   pen.color=Color.WHITE;c.drawCircle(x,y,r,pen)
   pen.color=currentTextColor;pen.typeface=typeface;pen.textSize=textSize;c.drawText(text.toString(),paddingLeft.toFloat(),height/2f-(pen.ascent()+pen.descent())/2f,pen)
  }
  override fun onTouchEvent(e:MotionEvent):Boolean{
   if(!isEnabled)return false
   when(e.actionMasked){
    MotionEvent.ACTION_DOWN->{
     if(!insideSwitch(e.x,e.y))return false
     downX=e.x;downY=e.y;isPressed=true
    }
    MotionEvent.ACTION_MOVE->if(!insideSwitch(e.x,e.y)||kotlin.math.abs(e.x-downX)>tapSlop||kotlin.math.abs(e.y-downY)>tapSlop)isPressed=false
    MotionEvent.ACTION_POINTER_DOWN,MotionEvent.ACTION_CANCEL->isPressed=false
    MotionEvent.ACTION_UP->{
     val click=isPressed&&insideSwitch(e.x,e.y)&&kotlin.math.abs(e.x-downX)<=tapSlop&&kotlin.math.abs(e.y-downY)<=tapSlop
     isPressed=false
     if(click)performClick()
    }
   }
   return true
  }
  override fun performClick():Boolean{
   if(!isEnabled)return false
   tapFeedback()
   return super.performClick()
  }
 }
 private inner class WeightSlider:SeekBar(this){
  private val paint=Paint(Paint.ANTI_ALIAS_FLAG)
  init{max=3;thumbOffset=0;minimumHeight=dp(48);background=null;elevation=0f;stateListAnimator=null}
  override fun onSizeChanged(w:Int,h:Int,oldw:Int,oldh:Int){super.onSizeChanged(w,h,oldw,oldh);setPadding(w/8,0,w/8,0)}
  override fun onDraw(canvas:Canvas){
   val left=paddingLeft.toFloat();val right=(width-paddingRight).toFloat();val cy=height/2f;val radius=dp(15).toFloat();val start=left-radius;val end=right+radius
   paint.style=Paint.Style.FILL;paint.color=Color.rgb(233,233,235);canvas.drawRoundRect(start,cy-radius,end,cy+radius,radius,radius,paint)
   val x=left+(right-left)*progress/3f
   paint.color=Color.rgb(59,130,246);canvas.save();val clip=Path().apply{addRoundRect(RectF(start,cy-radius,end,cy+radius),radius,radius,Path.Direction.CW)};canvas.clipPath(clip);canvas.drawRect(start,cy-radius,x,cy+radius,paint);canvas.restore()
   for(i in 0..3){paint.color=if(i<=progress)Color.rgb(166,203,255) else Color.rgb(180,180,185);canvas.drawCircle(left+(right-left)*i/3f,cy,dp(2).toFloat(),paint)}
   paint.color=Color.WHITE;canvas.drawCircle(x,cy,dp(15).toFloat(),paint)
  }
 }
 private inner class ThresholdSlider:SeekBar(this){
  private val paint=Paint(Paint.ANTI_ALIAS_FLAG)
  init{max=100;thumbOffset=0;minimumHeight=dp(48);background=null;elevation=0f;stateListAnimator=null;setPadding(dp(16),0,dp(16),0)}
  override fun onDraw(c:Canvas){
   val left=paddingLeft.toFloat();val right=(width-paddingRight).toFloat();val y=height/2f;val r=dp(3).toFloat();val x=left+(right-left)*progress/100f
   paint.color=Color.rgb(229,229,234);c.drawRoundRect(left,y-r,right,y+r,r,r,paint)
   paint.color=blue;c.drawRoundRect(left,y-r,x.coerceAtLeast(left),y+r,r,r,paint)
   paint.color=Color.WHITE;c.drawCircle(x,y,dp(13).toFloat(),paint)
   paint.style=Paint.Style.STROKE;paint.strokeWidth=dp(1).toFloat();paint.color=Color.rgb(213,213,218);c.drawCircle(x,y,dp(13).toFloat(),paint);paint.style=Paint.Style.FILL
  }
 }
 private fun card():LinearLayout=LinearLayout(this).apply {orientation=LinearLayout.VERTICAL;background=round(Color.WHITE);setPadding(dp(18),dp(16),dp(18),dp(16));layoutParams=LinearLayout.LayoutParams(-1,-2).apply {bottomMargin=dp(12)} }
 private fun button(label:String,primary:Boolean=false,action:()->Unit):TextView=text(label,16,if(primary) Color.WHITE else blue).apply { gravity=Gravity.CENTER;minHeight=dp(50);setPadding(dp(12),dp(12),dp(12),dp(12));background=round(if(primary) blue else Color.rgb(235,244,255),12);setTypeface(null,Typeface.BOLD);onHapticClick{action()} }
 private fun tabIcon(drawable:String,selected:Boolean):ImageView{
  // This standalone APK build links resources without generating an R class.
  val name=if(selected)drawable+"_selected" else drawable
  val iconId=resources.getIdentifier(name,"drawable",packageName)
  return ImageView(this).apply{
   setImageResource(iconId)
   imageTintList=android.content.res.ColorStateList.valueOf(if(selected)blue else Color.rgb(116,116,124))
   scaleType=ImageView.ScaleType.FIT_CENTER
   importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO
  }
 }
 override fun onCreate(b:Bundle?){super.onCreate(b);try{VoiceLearningEvaluation.recoverPendingProfileDeletes(applicationContext)}catch(e:Exception){android.util.Log.e("HotwordTest","recover pending voice deletion failed",e);status="上次声纹删除未完成，请稍后重启应用重试"};try{val cleanup=VoiceLearningStore.cleanupOrphanIdentitySnapshots(applicationContext);if(cleanup.failed>0){val warning="声纹临时数据清理未完成，请重启重试";status=if(status=="准备就绪")warning else "$status；$warning"}}catch(e:Exception){android.util.Log.e("HotwordTest","clean orphan voice snapshots failed",e);val warning="声纹临时数据清理未完成，请重启重试";status=if(status=="准备就绪")warning else "$status；$warning"};clearRetiredModelCache();initializeSpeakerPipelineDefaults();try{FsmnVad.configure(this)}catch(e:Throwable){android.util.Log.e("HotwordTest","FSMN VAD初始化失败",e);val warning="FSMN VAD初始化失败：${e.message?:e.javaClass.simpleName}";status=if(status=="准备就绪")warning else "$status；$warning"};window.statusBarColor=bg;window.navigationBarColor=Color.WHITE;window.decorView.systemUiVisibility=View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;render();if((applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE)!=0){if(intent.getBooleanExtra("probe",false)) runProbe();if(intent.getBooleanExtra("batchProbe",false)) startBatch(Uri.fromFile(File(getExternalFilesDir(null),"batch-probe.zip")),"batch-probe.zip",true);if(intent.getBooleanExtra("liveReplayProbe",false))runLiveReplayProbe();if(intent.getBooleanExtra("speakerProbe",false))runSpeakerProbe(this);if(intent.getBooleanExtra("diarizationProbe",false))DiarizationTest.runProbe(this);if(intent.getBooleanExtra("vadComparisonProbe",false))VadComparisonProbe.run(this);if(intent.getBooleanExtra("alignmentProbe",false))TimeAlignedAsr.runProbe(this){ensureModels()};if(intent.getBooleanExtra("hourComparisonProbe",false))HourComparisonProbe.start(this,intent.getStringExtra("hourRunId")?:"",intent.getStringExtra("hourVad")?:"",intent.getStringExtra("hourSpeaker")?:"",{ensureModels()},{setStatus(it)});if(intent.getBooleanExtra("optimizedSpeakerProbe",false))OptimizedSpeakerProbe.start(this){setStatus(it)};if(intent.getBooleanExtra("liveSpeakerProbe",false))LiveSpeakerProbe.run(this){ensureModels()};if(intent.getBooleanExtra("longProbe",false))LongAudioProbe.start(this,intent.getStringExtra("longRunId")?:"",{ensureModels()},{setStatus(it)})}}
 private fun render(){
  val root=LinearLayout(this).apply {orientation=LinearLayout.VERTICAL;setBackgroundColor(bg)}
  val header=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;setPadding(dp(20),dp(14),dp(20),dp(8))}
  val titleRow=LinearLayout(this).apply{orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL}
  titleRow.addView(text("ASRtestII",25,Color.BLACK).apply{setTypeface(null,Typeface.BOLD)},LinearLayout.LayoutParams(0,-2,1f))
  ramView=text(ramText,12,Color.DKGRAY).apply{gravity=Gravity.END;maxLines=2;typeface=Typeface.MONOSPACE}
  titleRow.addView(ramView);header.addView(titleRow)
  header.addView(text("X-ASR1920ms · 本地离线识别",12,blue));root.addView(header)
  val scroller=ScrollView(this);content=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;setPadding(dp(16),dp(8),dp(16),dp(8))};scroller.addView(content);root.addView(scroller,LinearLayout.LayoutParams(-1,0,1f))
  when(page){0->showTest();1->showWords();2->showLearning();3->showVoiceSettings();else->showSettings()}
  val divider=View(this).apply{setBackgroundColor(Color.rgb(221,221,225))};root.addView(divider,LinearLayout.LayoutParams(-1,dp(1)))
  val nav=LinearLayout(this).apply{orientation=LinearLayout.HORIZONTAL;setPadding(dp(12),dp(3),dp(12),dp(3));setBackgroundColor(Color.WHITE)}
  val tabs=listOf("测试" to "nav_mic","热词" to "nav_tag","学习" to "nav_learning","声纹" to "nav_voice","设置" to "nav_settings")
  tabs.forEachIndexed { i,(name,drawable)->
   val selected=page==i
   val item=LinearLayout(this).apply{
    orientation=LinearLayout.VERTICAL;gravity=Gravity.CENTER
    contentDescription=name;isSelected=selected;isFocusable=true
    onHapticClick{page=i;render()}
   }
   item.addView(tabIcon(drawable,selected),LinearLayout.LayoutParams(dp(28),dp(28)))
   item.addView(text(name,11,if(selected)blue else Color.rgb(116,116,124)).apply{
    gravity=Gravity.CENTER;setPadding(0,dp(3),0,0)
    importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO
   })
   nav.addView(item,LinearLayout.LayoutParams(0,-1,1f))
  }
  root.addView(nav,LinearLayout.LayoutParams(-1,dp(64)));setContentView(root)
 }
 private lateinit var polishResultView:TextView
 private lateinit var summaryResultView:TextView
 private lateinit var polishAction:TextView
 private lateinit var draftAction:TextView
 private lateinit var recordAction:TextView
 private lateinit var importAction:TextView

 private fun addResultBox(group:LinearLayout,value:String,height:Int,followTail:Boolean):TextView {
  val box=ScrollView(this).apply{isNestedScrollingEnabled=true}
  val output=text(value,17,Color.BLACK).apply{
   setTextIsSelectable(true)
   setPadding(0,dp(10),0,dp(10))
   setLineSpacing(dp(2).toFloat(),1f)
  }
  box.addView(output)
  group.addView(box,LinearLayout.LayoutParams(-1,dp(height)))
  if(followTail){
   var follow=transcript is StringBuilder
   box.viewTreeObserver.addOnGlobalLayoutListener{
    if(follow){box.scrollTo(0,output.height);follow=false}
   }
   output.addTextChangedListener(object:android.text.TextWatcher{
   override fun beforeTextChanged(s:CharSequence?,start:Int,count:Int,after:Int){
    follow=!box.canScrollVertically(1)&&output.selectionStart==output.selectionEnd
   }
   override fun onTextChanged(s:CharSequence?,start:Int,before:Int,count:Int){}
   override fun afterTextChanged(s:android.text.Editable?){}
  })
  }
  return output
 }
 private var expandedKind:String?=null
 private var expandedOutput:TextView?=null
 private fun expandedValue(kind:String):String=when(kind){
  "识别结果"->resultView.text.toString()
  "转写勘误"->if(::polishResultView.isInitialized)polishResultView.text.toString() else polishText
  else->summaryText
 }
 private fun refreshExpanded(){
  val view=expandedOutput?:return
  val value=expandedValue(expandedKind?:return)
  if(view.text.toString()!=value)view.text=value
 }
 private fun openExpanded(kind:String){
  val output=text(expandedValue(kind),17,Color.BLACK).apply{
   setTextIsSelectable(true);setPadding(dp(20),dp(8),dp(20),dp(16));setLineSpacing(dp(5).toFloat(),1f)
  }
  val scroll=ScrollView(this).apply{addView(output);isFillViewport=true}
  val host=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;addView(scroll,LinearLayout.LayoutParams(-1,dp((resources.configuration.screenHeightDp*0.68f).toInt())))}
  val dialog=hapticDialog().setTitle(kind).setView(host)
   .setNeutralButton("复制全部"){d,_->dialogTap(d)
    val value=expandedValue(kind)
    getSystemService(android.content.ClipboardManager::class.java).setPrimaryClip(android.content.ClipData.newPlainText(kind,value))
    Toast.makeText(this,"已复制",Toast.LENGTH_SHORT).show()
   }.setPositiveButton("关闭"){d,_->dialogTap(d)}.create()
  expandedKind=kind;expandedOutput=output
  dialog.setOnDismissListener{expandedOutput=null;expandedKind=null}
  dialog.show()
 }
 private fun clearContinuousFileText(){
  val previous=continuousFileText
  continuousFileText=null
  continuousDialog?.dismiss()
  if(!continuousRunning)previous?.releaseAudio()
 }

 private fun openContinuousFileText(){
  val source=continuousFileText?:return
  if(!idleForReview()||continuousDialog!=null)return
  val cancelled=AtomicBoolean(false)
  val output=text("正在本地生成连续正文…",17,Color.BLACK).apply{
   setTextIsSelectable(true)
   setPadding(dp(20),dp(8),dp(20),dp(16))
   setLineSpacing(dp(5).toFloat(),1f)
  }
  val scroll=ScrollView(this).apply{addView(output);isFillViewport=true}
  val host=LinearLayout(this).apply{
   orientation=LinearLayout.VERTICAL
   addView(scroll,LinearLayout.LayoutParams(-1,dp((resources.configuration.screenHeightDp*0.68f).toInt())))
  }
  val dialog=hapticDialog().setTitle("连续正文").setView(host)
   .setNegativeButton("关闭"){d,_->dialogTap(d)}
   .setNeutralButton("复制全部",null).setPositiveButton("导出TXT",null).create()
  continuousDialog=dialog
  dialog.setOnDismissListener{
   cancelled.set(true)
   if(continuousDialog===dialog)continuousDialog=null
  }
  dialog.show()
  val copy=dialog.getButton(android.app.AlertDialog.BUTTON_NEUTRAL)
  val export=dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE)
  fun showOriginal(value:String){
   output.text=value.ifEmpty{"未识别到文字"}
   copy.isEnabled=value.isNotEmpty()
   export.isEnabled=value.isNotEmpty()
  }
  copy.isEnabled=false
  export.isEnabled=false
  copy.setOnClickListener{
   val value=source.text?:return@setOnClickListener
   dialogTap(dialog)
   getSystemService(android.content.ClipboardManager::class.java)
    .setPrimaryClip(android.content.ClipData.newPlainText("连续正文",value))
   Toast.makeText(this,"已复制",Toast.LENGTH_SHORT).show()
  }
  export.setOnClickListener{
   val value=source.text?:return@setOnClickListener
   dialogTap(dialog)
   exportContinuousFileText(value)
  }
  val cached=source.text
  if(cached!=null){showOriginal(cached);return}
  continuousRunning=true
  refreshPolishUi()
  Thread{
   val result=runCatching{source.load(assets){cancelled.get()||destroyed}}
   runOnUiThread{
    continuousRunning=false
    if(destroyed||continuousFileText!==source){source.releaseAudio();return@runOnUiThread}
    if(!cancelled.get()){
     result.fold(::showOriginal){error->
      output.text="生成失败：${error.message?:error.javaClass.simpleName}。关闭后可重试。"
     }
    }
    refreshPolishUi()
   }
  }.start()
 }

 private fun exportContinuousFileText(value:String){
  if(pendingContinuousExport!=null)return
  val pick=Intent(Intent.ACTION_CREATE_DOCUMENT).apply{
   addCategory(Intent.CATEGORY_OPENABLE)
   type="text/plain"
   putExtra(Intent.EXTRA_TITLE,"连续正文.txt")
  }
  pendingContinuousExport=value
  try{startActivityForResult(pick,CONTINUOUS_EXPORT_REQUEST)}
  catch(e:Exception){
   pendingContinuousExport=null
   Toast.makeText(this,"无法打开保存位置",Toast.LENGTH_SHORT).show()
  }
 }

 private fun finishContinuousExport(uri:Uri?,resultCode:Int){
  val value=pendingContinuousExport
  pendingContinuousExport=null
  if(resultCode!=Activity.RESULT_OK||uri==null||value==null)return
  Thread{
   val result=runCatching{
    val stream=contentResolver.openOutputStream(uri,"wt")?:error("无法写入所选位置")
    stream.use{it.write(value.toByteArray(Charsets.UTF_8))}
   }
   runOnUiThread{
    if(!destroyed)Toast.makeText(this,result.fold({"已导出"}){"导出失败：${it.message}"},Toast.LENGTH_SHORT).show()
   }
  }.start()
 }

 private fun resultHeading(title:String):LinearLayout=LinearLayout(this).apply{
  orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL
  addView(text(title,18,Color.BLACK).apply{setTypeface(null,Typeface.BOLD)},LinearLayout.LayoutParams(0,-2,1f))
  if(title=="识别结果"&&continuousFileText!=null)addView(text("连续正文",14,blue).apply{
   minWidth=dp(72);minHeight=dp(44);gravity=Gravity.CENTER
   onHapticClick{openContinuousFileText()}
  },LinearLayout.LayoutParams(-2,-2))
  addView(text("展开",14,blue).apply{
   minWidth=dp(48);minHeight=dp(44);gravity=Gravity.CENTER;contentDescription="展开$title";onHapticClick{openExpanded(title)}
  },LinearLayout.LayoutParams(-2,-2))
 }
 private fun showTest(){
  val screenHeight=resources.configuration.screenHeightDp
  val recognition=card()
  recognition.addView(resultHeading("识别结果"))
  statusView=text(sourceStatus(status),13,blue).apply{setPadding(0,dp(4),0,0)}
  recognition.addView(statusView)
  instantView=text(instantPreview,16,Color.DKGRAY).apply{visibility=if(instantPreview.isEmpty())View.GONE else View.VISIBLE}
  recognition.addView(instantView)
  resultView=addResultBox(recognition,TranscriptPresentation.render(transcript.toString()),(screenHeight/4).coerceIn(112,176),true)
  val actions=LinearLayout(this).apply{orientation=LinearLayout.HORIZONTAL}
  recordAction=button(if(active.get()||startRequested)"结束识别" else "开始手机录音",true){
   if(active.get()||startRequested)stop() else requestStart()
  }
  importAction=button("导入WAV/ZIP"){selectFile()}
  actions.addView(recordAction,LinearLayout.LayoutParams(0,-2,1f))
  actions.addView(importAction,LinearLayout.LayoutParams(0,-2,1f).apply{leftMargin=dp(10)})
  recognition.addView(actions)
  if(liveTranscriptCheckpoint().isFile&&!active.get()&&!startRequested){
   recognition.addView(button("恢复上次录音的正文"){restoreLiveTranscript()})
  }
  val replayStop=deferredReplayStop
  if(replayStop!=null){
   recognition.addView(button("停止补分人"){replayStop.set(true)})
  }else if(idleForReview()){
   if(LiveDeferredRecovery.hasTask(liveDeferredCheckpoint())){
    recognition.addView(button("补分人已保存的录音"){restoreLiveSpeakers()})
    recognition.addView(button("删除补分人缓存"){confirmDiscardLiveRecovery()})
   }else{
    recognition.addView(AppleSwitch().apply{
     text="保留下一次录音用于补分人";textSize=15f;setTextColor(Color.BLACK);styleSwitch(this)
     isChecked=prefs.getBoolean("live_deferred_recovery_once",false)
     setOnCheckedChangeListener{_,value->prefs.edit().putBoolean("live_deferred_recovery_once",value).apply()}
    })
    recognition.addView(text("需要开启VAD和实时分人。原音只保存在本机，最多120MiB，可随时删除。",12,Color.DKGRAY))
   }
  }
  if(fileTranscriptCheckpoint().isFile){
   recognition.addView(button("恢复最近未完成导入的正文"){restoreFileTranscript()})
   if(runCatching{FileTranscriptJournal.hasBatchCheckpoint(fileTranscriptCheckpoint())}.getOrDefault(false)){
    recognition.addView(button("继续上次ZIP导入"){selectFile(resumeZip=true)})
   }
  }
  content.addView(recognition)

  val language=card()
  language.addView(text("云端勘误与摘要",18,Color.BLACK).apply{setTypeface(null,Typeface.BOLD)})
  language.addView(text("点击开始后，会将转写文字和说话人标签发送到你设置的服务。",13,Color.DKGRAY))
  draftAction=text("打开已有勘误稿",14,blue).apply{
   gravity=Gravity.CENTER_VERTICAL;minHeight=dp(44);isFocusable=true
   onHapticClick{selectDraft()}
  }
  language.addView(draftAction)
  fun stage(title:String,value:String):TextView{
   val heading=resultHeading(title).apply{setPadding(0,dp(8),0,0)}
   language.addView(heading)
   val panel=LinearLayout(this).apply{
    orientation=LinearLayout.VERTICAL
    background=round(bg,10)
    setPadding(dp(10),0,dp(10),0)
   }
   language.addView(panel)
   return addResultBox(panel,value,(screenHeight/7).coerceIn(78,112),false)
  }
  polishResultView=stage("转写勘误",polishText)
  summaryResultView=stage("内容摘要",summaryText)
  polishAction=button("开始勘误并总结",true){startPolish()}
  language.addView(polishAction,LinearLayout.LayoutParams(-1,-2).apply{topMargin=dp(12)})
  content.addView(language)
  refreshPolishUi()
 }
 private fun refreshPolishUi(){
  if(destroyed||page!=0||!::polishAction.isInitialized)return
  val visibleText=if(polishText=="等待本次转写完成" && !recognitionBusy){
   if(reviewRows.isEmpty())"本次没有可勘误的完整转写。" else "转写已完成，可以开始勘误。"
  }else polishText
  if(polishResultView.text.toString()!=visibleText)polishResultView.text=visibleText
  if(summaryResultView.text.toString()!=summaryText)summaryResultView.text=summaryText
  val settings=cloudSettings.summary()
  val reusable=reusableEdit(settings.endpoint to settings.model)!=null
  polishAction.text=when(polishPhase){
   1->"正在勘误…"
   2->"正在总结…"
   else->if(reusable)"重新生成摘要" else "开始勘误并总结"
  }
  val recognizing=active.get()||startRequested||diarizationRunning
  recordAction.text=if(recognizing)if(recognitionSource=="手机麦克风")"结束手机录音" else "停止识别" else "开始手机录音"
  draftAction.text=if(readingDraft)"正在读取勘误稿…" else "打开已有勘误稿"
  draftAction.isEnabled=idleForReview()
  recordAction.isEnabled=!readingDraft&&!polishRunning&&!continuousRunning&&(!recognitionBusy||recognizing)
  importAction.isEnabled=!readingDraft&&!polishRunning&&!continuousRunning&&!recognizing&&!recognitionBusy
  polishAction.isEnabled=idleForReview()&&(hasReviewMaterial()||!cloudReady(settings))
  listOf(recordAction,importAction,polishAction,draftAction).forEach{it.alpha=if(it.isEnabled)1f else 0.45f}
  refreshExpanded()
 }
 private fun showLearningCorrections(){
  val originalRows=reviewRows
  val originalRun=learningRun
  VoiceLearningCorrectionsUi.show(this,originalRows,originalRun,::idleForReview,corrected={index,person->
   if(originalRows!==reviewRows || originalRun!==learningRun || destroyed)return@show
   val row=reviewRows.getOrNull(index)?:return@show
   val prefix=row.prefix.substringBefore(']')+"]"+person.name+"："
   reviewRows=reviewRows.toMutableList().apply{set(index,row.copy(prefix=prefix,voice=null))}
   setResult(TranscriptReview.render(displayRows(reviewRows)))
   completedEdit=null;importedDraft=false;editTarget=null
   polishText="人物已更正，可重新勘误。";summaryText="等待本次勘误后生成摘要。"
   reviewNote="已按用户确认更正人物"
   val savedRows=reviewRows.toList()
   Thread{
    try{
     val folder=File(getExternalFilesDir(null),"runs").also{it.mkdirs()}
     File(folder,"speaker-corrected-"+System.currentTimeMillis()+".txt").writeText(TranscriptReview.render(displayRows(savedRows)))
    }catch(e:Exception){android.util.Log.e("HotwordTest","保存更正稿失败",e)}
   }.start()
   if(page==2&&!destroyed)render() else refreshPolishUi()
  })
 }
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
  val hasPreviousIdentities=previousRows.any{!it.isNull("stable_speaker_id")}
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
   val label=if(!hasPreviousIdentities||fresh.key.startsWith("profile:"))fresh else aliases[fresh.key]?:continue
   row.put("speaker_display",label.text).put("stable_speaker_id",label.key).put("learning_allowed",false)
    .put("speaker_status","deferred_raw_audio_replay")
   slot.record.put("display_status","original_vad_transcript_recovered_speaker")
   applied(slot)
   recovered++
  }
  return recovered
 }
 private fun showWords(){
  val custom=card();val toggle=AppleSwitch().apply{text="自定义热词";textSize=17f;setTextColor(Color.BLACK);setTypeface(null,Typeface.BOLD);styleSwitch(this);isChecked=prefs.getBoolean("customEnabled",false);setOnCheckedChangeListener{_,checked->prefs.edit().putBoolean("customEnabled",checked).apply();invalidate()}};custom.addView(toggle,LinearLayout.LayoutParams(-1,dp(48)))
  custom.addView(text("每行一个中文、英文或中英混合词，仅保存在本机",13,Color.GRAY).apply{setPadding(0,dp(6),0,dp(8))})
  val edit=EditText(this).apply{setText(prefs.getString("custom",""));hint="例如：联系人姓名、常用地点";minLines=3;gravity=Gravity.TOP;inputType=android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE;background=round(Color.rgb(242,242,247),12);setPadding(dp(12),dp(12),dp(12),dp(12))};custom.addView(edit)
  custom.addView(button("保存自定义热词"){try{val lines=edit.text.toString().lines().map{it.trim()}.filter{it.isNotEmpty()};hotwordString(lines.map{it to 1f});prefs.edit().putString("custom",edit.text.toString()).apply();Toast.makeText(this,"已保存，下次识别时生效",Toast.LENGTH_SHORT).show()}catch(e:Exception){Toast.makeText(this,e.message?:"热词格式无效",Toast.LENGTH_LONG).show()}},LinearLayout.LayoutParams(-1,dp(48)).apply{topMargin=dp(10)})
  val customLabels=listOf("默认","轻度","中度","高");val customStrength=text("权重：${customLabels[prefs.getInt("weight_custom",0).coerceIn(0,3)]}",13,Color.DKGRAY).apply{setPadding(0,dp(16),0,0)};custom.addView(customStrength)
  val customSlider=WeightSlider().apply{progress=prefs.getInt("weight_custom",0).coerceIn(0,3);contentDescription="自定义热词权重";setOnSeekBarChangeListener(object:SeekBar.OnSeekBarChangeListener{override fun onProgressChanged(s:SeekBar?,value:Int,fromUser:Boolean){customStrength.text="权重：${customLabels[value]}";invalidate();if(fromUser){prefs.edit().putInt("weight_custom",value).apply();s?.stepFeedback()}};override fun onStartTrackingTouch(s:SeekBar?){};override fun onStopTrackingTouch(s:SeekBar?){}})};custom.addView(customSlider,LinearLayout.LayoutParams(-1,dp(48)))
  val customMarks=LinearLayout(this).apply{orientation=LinearLayout.HORIZONTAL};customLabels.forEach{label->customMarks.addView(text(label,12,Color.GRAY).apply{gravity=Gravity.CENTER},LinearLayout.LayoutParams(0,-2,1f))};custom.addView(customMarks);content.addView(custom)
  content.addView(text("领域词包",20,Color.BLACK).apply{setTypeface(null,Typeface.BOLD);setPadding(dp(4),dp(10),0,dp(6))})
  content.addView(text("可多选；点击词条查看详情，下次识别时生效",13,Color.GRAY).apply{setPadding(dp(4),0,0,dp(14))})
  val chosen=prefs.getStringSet("selected",emptySet())!!.toMutableSet()
  groups.forEach{(name,words)->val c=card();val list=words.split(',');val cb=AppleSwitch().apply{text=name;textSize=16f;setTextColor(Color.BLACK);styleSwitch(this);isChecked=chosen.contains(name);setOnCheckedChangeListener{_,checked->if(checked)chosen.add(name) else chosen.remove(name);prefs.edit().putStringSet("selected",chosen.toSet()).apply();invalidate()}};c.addView(cb,LinearLayout.LayoutParams(-1,dp(48)))
   var expanded=false;val preview=text("${list.size}个词 · ${list.take(3).joinToString("、")}  查看全部",13,Color.GRAY).apply{setPadding(0,dp(9),0,dp(2))};preview.onHapticClick{expanded=!expanded;preview.text=if(expanded)list.joinToString("、")+"  收起" else "${list.size}个词 · ${list.take(3).joinToString("、")}  查看全部"};c.addView(preview)
   val labels=listOf("默认","轻度","中度","高");val strength=text("权重：${labels[prefs.getInt("weight_"+name,0).coerceIn(0,3)]}",13,Color.DKGRAY).apply{setPadding(0,dp(12),0,0)};c.addView(strength)
   val slider=WeightSlider().apply{progress=prefs.getInt("weight_"+name,0).coerceIn(0,3);contentDescription="$name 热词权重";setOnSeekBarChangeListener(object:SeekBar.OnSeekBarChangeListener{override fun onProgressChanged(s:SeekBar?,value:Int,fromUser:Boolean){strength.text="权重：${labels[value]}";invalidate();if(fromUser){prefs.edit().putInt("weight_"+name,value).apply();s?.stepFeedback()}};override fun onStartTrackingTouch(s:SeekBar?){};override fun onStopTrackingTouch(s:SeekBar?){}})};c.addView(slider,LinearLayout.LayoutParams(-1,dp(48)))
   val marks=LinearLayout(this).apply{orientation=LinearLayout.HORIZONTAL};labels.forEach{label->marks.addView(text(label,12,Color.GRAY).apply{gravity=Gravity.CENTER},LinearLayout.LayoutParams(0,-2,1f))};c.addView(marks);content.addView(c)}
 }
 private fun showLearning(){
  val available=idleForReview()
  fun addAction(group:LinearLayout,label:String,primary:Boolean=false,enabled:Boolean=available,action:()->Unit):TextView {
   val view=button(label,primary,action).apply{isEnabled=enabled;alpha=if(enabled)1f else 0.45f}
   group.addView(view,LinearLayout.LayoutParams(-1,dp(50)).apply{topMargin=dp(10)})
   return view
  }
  val pending=card()
  pending.addView(text("声纹持续学习",19,Color.BLACK).apply{setTypeface(null,Typeface.BOLD)})
  pending.addView(AppleSwitch().apply{
   text="自动学习";textSize=16f;setTextColor(Color.BLACK);styleSwitch(this)
   isChecked=prefs.getBoolean("auto_voice_learning",true)
   setOnCheckedChangeListener{_,checked->prefs.edit().putBoolean("auto_voice_learning",checked).apply();invalidate()}
  },LinearLayout.LayoutParams(-1,dp(48)).apply{topMargin=dp(8)})
  pending.addView(text("不用先登记。正常录音或导入文件，应用会积累反复出现的声音。至少3段独立纯净语音、累计9秒，且两种模型一致，才自动建立“人物1”等声纹。之后继续补充，下一次识别生效；你可以随时命名或删除。关闭后停止自动建人和追加。",13,Color.GRAY).apply{setPadding(0,dp(8),0,0);setLineSpacing(dp(3).toFloat(),1f)})
  val count=runCatching{VoiceLearningStore.listCandidates(this).size}.getOrNull()
  learningCandidatesAction=addAction(pending,if(count==null)"待确认学习片段" else "待确认学习片段 · ${count}条",true){voiceEnrollment.showCandidates()}
  if(!available)pending.addView(text("请先结束当前识别或声纹处理。",12,Color.GRAY).apply{setPadding(0,dp(8),0,0)})
  content.addView(pending)
  val correction=card()
  correction.addView(text("更正最近转写",18,Color.BLACK).apply{setTypeface(null,Typeface.BOLD)})
  correction.addView(text("选择发言并指定已登记人物；仅通过单人及质量检查的候选可以确认加入学习。",13,Color.GRAY).apply{setPadding(0,dp(8),0,0);setLineSpacing(dp(3).toFloat(),1f)})
  learningAction=addAction(correction,"更正说话人与学习",enabled=available&&reviewRows.isNotEmpty()){showLearningCorrections()}
  if(reviewRows.isEmpty())correction.addView(text("完成一次录音或文件识别后可更正。",12,Color.GRAY).apply{setPadding(0,dp(8),0,0)})
  content.addView(correction)
  val management=card()
  management.addView(text("学习样本",18,Color.BLACK).apply{setTypeface(null,Typeface.BOLD)})
  management.addView(text("补录、删除补充样本或撤销学习，可在声纹管理中选择对应人物操作。",13,Color.GRAY).apply{setPadding(0,dp(8),0,0);setLineSpacing(dp(3).toFloat(),1f)})
  learningManageAction=addAction(management,"管理学习样本"){voiceEnrollment.show()}
  learningEvaluationAction=addAction(management,"学习前后本地对照"){learningEvaluation.show()}
  content.addView(management)
 }
 private fun showVoiceSettings(){
  data class Setting(val key:String,val title:String,val description:String,val defaultValue:Int,
                     var saved:Int,var draft:Int,var valid:Boolean=true,var syncing:Boolean=false,
                     var field:EditText?=null,var slider:ThresholdSlider?=null,
                     var current:TextView?=null,var state:TextView?=null)
  val settings=mutableListOf<Setting>()
  val intro=card()
  intro.addView(text("说话人判断",19,Color.BLACK).apply{setTypeface(null,Typeface.BOLD)})
  intro.addView(text("分别调整已有说话人匹配、新说话人创建和多人区分。修改后点击页面下方“保存设置”，下次任务生效。",13,Color.GRAY).apply{setPadding(0,dp(10),0,0);setLineSpacing(dp(3).toFloat(),1f)})
  content.addView(intro)
  fun format(value:Int)=String.format(java.util.Locale.ROOT,"%.2f",value/100.0)
  fun refreshState(item:Setting){
   val state=item.state?:return
   state.text=if(!item.valid)"输入无效 · 当前生效${format(item.saved)}" else if(item.draft==item.saved)"已保存 · 当前生效${format(item.saved)}" else "未保存 · 当前生效${format(item.saved)}"
   state.setTextColor(if(item.valid&&item.draft==item.saved)Color.GRAY else blue)
  }
  fun parseInput(field:EditText):Int? {
   val raw=field.text.toString().trim()
   if(!raw.matches(Regex("^(?:0(?:\\.\\d{1,2})?|1(?:\\.0{1,2})?|\\.\\d{1,2})$")))return null
   return raw.toDoubleOrNull()?.let{kotlin.math.round(it*100).toInt()}
  }
  fun display(item:Setting,value:Int,haptic:View?=null){
   val v=value.coerceIn(0,100);item.draft=v;item.valid=true;item.syncing=true
   item.slider!!.progress=v;item.field!!.setText(format(v));item.syncing=false
   item.current!!.text=format(v);item.field!!.error=null;refreshState(item)
   haptic?.stepFeedback()
  }
  fun addSetting(key:String,title:String,description:String,defaultValue:Int){
   val saved=prefs.getInt(key,defaultValue).coerceIn(0,100)
   val item=Setting(key,title,description,defaultValue,saved,saved);settings.add(item)
   val c=card()
   c.addView(text(title,17,Color.BLACK).apply{setTypeface(null,Typeface.BOLD)})
   c.addView(text(description,13,Color.GRAY).apply{setPadding(0,dp(8),0,0);setLineSpacing(dp(2).toFloat(),1f)})
   val current=text("",24,Color.BLACK).apply{gravity=Gravity.CENTER;setTypeface(null,Typeface.BOLD);setPadding(0,dp(8),0,0)}
   item.current=current;c.addView(current)
   val slider=ThresholdSlider().apply{progress=saved;contentDescription=title}
   item.slider=slider;c.addView(slider,LinearLayout.LayoutParams(-1,dp(48)))
   val row=LinearLayout(this).apply{orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(0,dp(8),0,0)}
   val field=EditText(this).apply{
    gravity=Gravity.CENTER;setSingleLine(true);textSize=17f
    inputType=android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
    imeOptions=android.view.inputmethod.EditorInfo.IME_ACTION_DONE
    background=round(bg,10);setPadding(dp(5),0,dp(5),0);contentDescription="输入${title}，范围0到1"
   }
   item.field=field
   row.addView(button("−"){display(item,item.draft-1)},LinearLayout.LayoutParams(dp(52),dp(48)))
   row.addView(field,LinearLayout.LayoutParams(0,dp(48),1f).apply{leftMargin=dp(10);rightMargin=dp(10)})
   row.addView(button("+"){display(item,item.draft+1)},LinearLayout.LayoutParams(dp(52),dp(48)))
   c.addView(row)
   val state=text("",13,Color.GRAY).apply{gravity=Gravity.CENTER;setPadding(0,dp(6),0,dp(2))}
   item.state=state;c.addView(state)
   field.addTextChangedListener(object:android.text.TextWatcher{
    override fun beforeTextChanged(s:CharSequence?,start:Int,count:Int,after:Int){}
    override fun onTextChanged(s:CharSequence?,start:Int,before:Int,count:Int){
     if(item.syncing)return
     val value=parseInput(field);item.valid=value!=null
     if(value!=null){item.draft=value;slider.progress=value;current.text=format(value);field.error=null}
     refreshState(item)
    }
    override fun afterTextChanged(s:android.text.Editable?){}
   })
   slider.setOnSeekBarChangeListener(object:SeekBar.OnSeekBarChangeListener{
    override fun onProgressChanged(s:SeekBar?,value:Int,fromUser:Boolean){if(fromUser)display(item,value,s)}
    override fun onStartTrackingTouch(s:SeekBar?){}
    override fun onStopTrackingTouch(s:SeekBar?){}
   })
   display(item,saved);content.addView(c)
  }
  addSetting("speaker_match_threshold","已有说话人匹配下限",
   "声纹相似度达到此值时可匹配已有说话人。已有多组时，还要比较最接近的两组得分。",SpeakerDefaults.MATCH_PERCENT)
  addSetting("speaker_new_max_similarity","新建说话人相似度上限",
   "声纹相似度低于此值时才允许新建匿名说话人。数值越低，新建越严格。",SpeakerDefaults.NEW_MAX_PERCENT)
  addSetting("speaker_min_margin","多个说话人最小分差",
   "已有多个候选组时，最佳与次佳相似度至少相差此值；也用于离线最终归组筛选。",SpeakerDefaults.MARGIN_PERCENT)
  addSetting("speaker_group_threshold","匿名声音聚合门槛",
   "匹配匿名人物时需同时达到此值和已有说话人匹配下限；数值越高越难合并。",SpeakerDefaults.NATIVE_SIMILARITY_PERCENT)
  val controls=card()
  controls.addView(text("范围0.00—1.00，步长0.01。新建上限必须低于已有匹配下限和短片段固定下限0.40；无法满足判断条件的片段保留未确定状态。",12,Color.GRAY).apply{setLineSpacing(dp(3).toFloat(),1f)})
  controls.addView(button("保存设置",true){
   val invalid=settings.firstOrNull{!it.valid}
   val match=settings.first{it.key=="speaker_match_threshold"}
   val newMax=settings.first{it.key=="speaker_new_max_similarity"}
   if(invalid!=null){invalid.field?.error="请输入0.00至1.00，最多两位小数";Toast.makeText(this,"请检查输入",Toast.LENGTH_SHORT).show()}
   else if(newMax.draft>=minOf(match.draft,40)){newMax.field?.error="新建上限必须低于已有匹配下限和0.40";Toast.makeText(this,"新建上限必须低于已有匹配下限和0.40",Toast.LENGTH_LONG).show()}
   else {
    val edit=prefs.edit();settings.forEach{edit.putInt(it.key,it.draft)}
    if(edit.commit()){
     settings.forEach{it.saved=it.draft;display(it,it.saved);it.field?.clearFocus()}
     Toast.makeText(this,"已保存，下次任务生效",Toast.LENGTH_SHORT).show()
    }else Toast.makeText(this,"保存失败，请重试",Toast.LENGTH_LONG).show()
   }
  },LinearLayout.LayoutParams(-1,dp(48)).apply{topMargin=dp(12)})
  controls.addView(text("CAM++和ERes2NetV2的匿名声纹短片段、低电平匹配下限均为0.40；细分模式中预测重叠时不新建或更新声纹组。普通WAV或ZIP分段未检测多人重叠，整段可能混人。已登记姓名使用独立门槛；当前仅在CAM++上验证，以上数值仍需场景校准。",12,Color.GRAY).apply{setPadding(0,dp(12),0,0);setLineSpacing(dp(3).toFloat(),1f)})
  controls.addView(text("离线整文件显示还会进行保守筛选：强片段相似度至少0.55、弱片段至少0.60，并要求至少两段独立强片段、累计至少4秒后才使用稳定编号。分差采用上方设置；证据不足显示待确认。",12,Color.GRAY).apply{setPadding(0,dp(10),0,0);setLineSpacing(dp(3).toFloat(),1f)})
  controls.addView(text("当前VAD：${VadModelFactory.name(selectedVadModel())} · 声纹模型：${SpeakerModels.name(selectedSpeakerModel())}",12,Color.GRAY).apply{setPadding(0,dp(10),0,0)})
  content.addView(controls)
  val profiles=card();profiles.addView(text("已保存的声纹",18,Color.BLACK).apply{setTypeface(null,Typeface.BOLD)})
  profiles.addView(text("管理录制的声纹和显示名称",13,Color.GRAY).apply{setPadding(0,dp(8),0,dp(8))})
  profiles.addView(button("声纹管理"){voiceEnrollment.show()});content.addView(profiles)
 }
 fun openCloudModelSettings(){CloudModelSettingsUi.open(this)}
 internal fun cloudModelSettingsSaved(){if(!destroyed)render()}

 private fun showSettings(){
  fun section(title:String):LinearLayout{
   val group=card()
   group.addView(text(title,18,Color.BLACK).apply{setTypeface(null,Typeface.BOLD)})
   content.addView(group)
   return group
  }
  fun note(group:LinearLayout,value:String):TextView{
   val label=text(value,13,Color.DKGRAY).apply{setPadding(0,dp(6),0,dp(2));setLineSpacing(dp(3).toFloat(),1f)}
   group.addView(label)
   return label
  }
  fun action(group:LinearLayout,title:String,open:()->Unit){
   group.addView(button(title,action=open),LinearLayout.LayoutParams(-1,-2).apply{topMargin=dp(8)})
  }
  fun toggle(group:LinearLayout,title:String,key:String,defaultValue:Boolean=true){
   group.addView(AppleSwitch().apply{
    text=title;textSize=15f;setTextColor(Color.BLACK)
    isChecked=prefs.getBoolean(key,defaultValue)
    setOnCheckedChangeListener{_,value->prefs.edit().putBoolean(key,value).apply();invalidate()}
   },LinearLayout.LayoutParams(-1,dp(48)))
  }
  fun modelInfo(group:LinearLayout,value:String){
   val link=text("展开模型说明",14,blue).apply{gravity=Gravity.CENTER_VERTICAL;minHeight=dp(48);isFocusable=true}
   group.addView(link)
   val details=note(group,value).apply{visibility=View.GONE}
   link.onHapticClick{
    val open=details.visibility!=View.VISIBLE
    details.visibility=if(open)View.VISIBLE else View.GONE
    link.text=if(open)"收起模型说明" else "展开模型说明"
   }
  }

  val vad=section("语音活动检测")
  toggle(vad,"使用VAD分段","file_vad")
  note(vad,"开启后按停顿输出语音片段和时间。设置在下次识别时生效。")
  action(vad,"VAD模型：${VadModelFactory.name(selectedVadModel())}"){chooseVadModel()}
  modelInfo(vad,"Silero VAD（0.61MiB）和TEN VAD（0.32MiB）支持录音与文件。两者的阈值为0.5，最短语音为0.2秒，结束静音为0.6秒。\n\nFSMN VAD（1.64MiB）为实验模型，使用单独的分段规则，仅支持60秒以内的离线文件。")

  val speaker=section("说话人与声纹")
  toggle(speaker,"本地声纹区分（实验）","speaker_enabled")
  note(speaker,"需开启VAD。匿名编号显示为“说话人1”“说话人2”等。编号按本次识别结果的首次出现顺序排列。登记姓名也可能误判。")
  toggle(speaker,"细分连续说话人（实验）","live_speaker_turns")
  note(speaker,"需同时开启VAD和声纹区分。连续发言会按人细分，处理耗时可能增加。")
  toggle(speaker,"复核文件里的待定短句","file_review_long_activity",defaultValue=false)
  note(speaker,"导入文件时生效，需开启细分连续说话人。会结合前后发言核对短句归属，处理时间会增加。")
  toggle(speaker,"文件连续解码与人物对齐（实验）","file_continuous_tokens",defaultValue=false)
  note(speaker,"在文件细分说话人模式下使用连续解码。人物证据不足时保留待定，本次导入暂停声纹学习。")
  toggle(speaker,"错窗复核半秒短答（实验）","file_review_shifted_seconds",defaultValue=false)
  toggle(speaker,"跨活动窗复核同人连续发言（实验）","file_review_window_seams",defaultValue=false)
  toggle(speaker,"全文件匿名归组复核（实验）","file_review_global_groups",defaultValue=false)
  toggle(speaker,"WAV抗混叠重采样（实验）","file_wav_antialias",defaultValue=false)
  note(speaker,"改变导入WAV的音频预处理。本次导入暂停声纹学习。")
  action(speaker,"声纹模型：${SpeakerModels.name(selectedSpeakerModel())}"){chooseSpeakerModel()}
  action(speaker,"声纹阈值与登记"){page=3;render()}
  modelInfo(speaker,"CAM++（26.97MiB）和ERes2NetV2（68.13MiB）提取声纹特征。说话人切分使用pyannote（5.72MiB）检测活动区间。\n\n短于或等于10秒的离线切分仅输出窗口内编号。预测重叠时难以区分每句话的归属。声纹阈值需要结合录音场景校准。")

  CloudModelSettingsUi.addSettings(this,section("云端模型"))

  val asr=section("语音识别")
  note(asr,"X-ASR1920ms在本机运行，输入为16kHz单声道音频。支持录音、16位PCM WAV和ZIP中的WAV文件。录音期间请保持应用在前台。")
  modelInfo(asr,"内置Zipformer2流式Transducer及词表，共约586.2MiB。1920ms为分块配置，显示延迟随设备和分段而变。\n\n未启用有效热词时使用greedy_search，启用时使用modified_beam_search。")
  updateUi.addTo(section("软件更新"))
 }
 private fun setStatus(v:String){status=v;runOnUiThread{if(!destroyed&&page==0&&::statusView.isInitialized)statusView.text=sourceStatus(v)}}
 private fun setResult(v:String){runOnUiThread{transcript=v;if(!destroyed&&page==0&&::resultView.isInitialized)resultView.text=TranscriptPresentation.render(v);refreshExpanded()}}
 private fun showInstantPreview(value:String){
  if(instantPreview==value)return
  instantPreview=value
  if(!destroyed&&page==0&&::instantView.isInitialized){
   instantView.text=value;instantView.visibility=if(value.isEmpty())View.GONE else View.VISIBLE
  }
 }
 private fun requestStart(){if(checkSelfPermission(Manifest.permission.RECORD_AUDIO)!=PackageManager.PERMISSION_GRANTED){requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO),31);return};start()}
 override fun onRequestPermissionsResult(r:Int,p:Array<out String>,g:IntArray){super.onRequestPermissionsResult(r,p,g);if(r==VoiceLearningEvaluationUi.PERMISSION){learningEvaluation.onPermissionResult(g.isNotEmpty()&&g[0]==PackageManager.PERMISSION_GRANTED);return};if(r==31){if(g.isNotEmpty()&&g[0]==PackageManager.PERMISSION_GRANTED)start() else {status="需要麦克风权限";render()}} else if(r==VoiceEnrollmentDialog.PERMISSION_REQUEST){voiceEnrollment.onPermissionResult(g.isNotEmpty()&&g[0]==PackageManager.PERMISSION_GRANTED)}}
 override fun onPostCreate(savedInstanceState:Bundle?){
  super.onPostCreate(savedInstanceState)
  if(android.os.Build.VERSION.SDK_INT>=33){
   onBackInvokedDispatcher.registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT){handleAppBack()}
  }
 }
 @Suppress("DEPRECATION")
 private fun handleAppBack(){
  window.decorView.tapFeedback()
  if(!learningEvaluation.handleBack()&&!voiceEnrollment.handleBack())super.onBackPressed()
 }
 @Deprecated("Android legacy back callback")
 override fun onBackPressed(){handleAppBack()}
 private fun stop(){startRequested=false;if(diarizationRunning){setStatus("正在结束，等待当前处理完成…");return};active.set(false);setStatus("正在结束并刷新尾句…")}
 override fun onStop(){ramMonitor?.shutdownNow();ramMonitor=null;super.onStop();voiceEnrollment.cancel();learningEvaluation.cancel();VoiceLearningCorrectionsUi.cancel();deferredReplayStop?.set(true);if(active.get() || startRequested)stop()}
 override fun onDestroy(){updateUi.close();voiceEnrollment.cancel();learningEvaluation.cancel();VoiceLearningCorrectionsUi.cancel();learningRun?.cancel();destroyed=true;clearContinuousFileText();polishWorker?.interrupt();active.set(false);startRequested=false;super.onDestroy()}
 private fun ensureModels():File{val dir=File(filesDir,"model-1920");dir.mkdirs();for(n in listOf("encoder-1920ms.onnx","decoder-1920ms.onnx","joiner-1920ms.onnx","tokens.txt","bpe.vocab")){val file=File(dir,n);if(!file.exists()||file.length()==0L){val tmp=File(dir,"$n.tmp");assets.open("models/1920/$n").use{input->tmp.outputStream().use{input.copyTo(it)}};check(tmp.renameTo(file)){"模型文件准备失败"}}};return dir}
 private fun words():List<Pair<String,Float>>{val out=linkedMapOf<String,Float>();val selected=prefs.getStringSet("selected",emptySet())!!;fun add(w:String,score:Float){if(w.isNotEmpty())out[w]=maxOf(out[w]?:0f,score)};groups.forEach{(k,v)->if(k in selected){val score=listOf(1f,2f,3f,4f)[prefs.getInt("weight_"+k,0).coerceIn(0,3)];v.split(',').forEach{add(it.trim(),score)}}};if(prefs.getBoolean("customEnabled",false)){val score=listOf(1f,2f,3f,4f)[prefs.getInt("weight_custom",0).coerceIn(0,3)];prefs.getString("custom","")!!.lines().map{it.trim()}.forEach{add(it,score)}};return out.map{it.key to it.value}}
 private fun hotwordString(terms:List<Pair<String,Float>>):String {
  val tokens=assets.open("models/1920/tokens.txt").bufferedReader().use{it.readLines()}.mapNotNull{it.substringBeforeLast(' ',"").takeIf{x->x.isNotEmpty()}}.toHashSet()
  return terms.map{ (word,score) ->
   require(word.length<=48 && !word.contains(':') && !word.contains('/') && !word.contains('#')) {"词语格式无效：$word"}
   val pieces=mutableListOf<String>();val latin=StringBuilder()
   fun flushLatin(){if(latin.isNotEmpty()){pieces.add(latin.toString());latin.clear()}}
   for(c in word){
    when {
     c in 'A'..'Z'||c in 'a'..'z' -> latin.append(c)
     c in '0'..'9' -> {require(c.toString() in tokens || "▁$c" in tokens){"模型词表不支持数字“$c”，请改用可识别的词语：$word"};latin.append(c)}
     c=='-'||c=='\'' -> {require(c.toString() in tokens || "▁$c" in tokens){"模型词表不支持符号“$c”：$word"};latin.append(c)}
     c.isWhitespace() -> flushLatin()
     c in '\u4e00'..'\u9fff' -> {flushLatin();require("▁$c" in tokens){"词语“$word”包含词表不支持的字“$c”"};pieces.add(c.toString())}
     else -> throw IllegalArgumentException("词语“$word”包含不支持的字符“$c”")
    }
   }
   flushLatin();require(pieces.isNotEmpty()){ "热词不能为空" };pieces.joinToString(" ")+" :"+score.toString()
  }.joinToString("/")
 }
 private fun selectedVadModel():String = VadModelFactory.normalize(prefs.getString("vad_model",VadModelFactory.SILERO))
 private fun chooseVadModel(){
  if(active.get()||startRequested){Toast.makeText(this,"请先结束当前任务",Toast.LENGTH_SHORT).show();return}
  val keys=arrayOf(VadModelFactory.SILERO,VadModelFactory.TEN,VadModelFactory.FSMN)
  val names=arrayOf("Silero VAD","TEN VAD","FSMN VAD（实验，离线最长60秒）")
  hapticDialog().setTitle("选择VAD模型").setSingleChoiceItems(names,keys.indexOf(selectedVadModel()).coerceAtLeast(0)){dialog,which->dialogTap(dialog);prefs.edit().putString("vad_model",keys[which]).apply();dialog.dismiss();render()}.setNegativeButton("取消"){dialog,_->dialogTap(dialog)}.show()
 }
 private fun selectAlignedFile(){
  val pick=Intent(Intent.ACTION_OPEN_DOCUMENT).apply{addCategory(Intent.CATEGORY_OPENABLE);type="audio/*";putExtra(Intent.EXTRA_MIME_TYPES,arrayOf("audio/wav","audio/x-wav","audio/wave","application/octet-stream"))}
  try{startActivityForResult(pick,44)}catch(e:Exception){Toast.makeText(this,"无法打开文件选择器",Toast.LENGTH_SHORT).show()}
 }
 private fun startAligned(uri:Uri){
  if(!idleForReview())return
  beginRecognition("文件导入")
  val vadKey=selectedVadModel();val speakerKey=selectedSpeakerModel();val threshold=speakerThreshold();val decisionConfig=speakerDecisionConfig();val terms=words()
  diarizationRunning=true;startRequested=true;active.set(true);page=0;status="正在准备本地转写与说话人切分…";transcript="";render()
  Thread{
   try{
    val samples=(if(uri.scheme=="file")File(uri.path!!).inputStream() else contentResolver.openInputStream(uri)?:error("无法打开所选文件")).use{WavReader.read16k(it)}
    if(!startRequested)throw InterruptedException("已停止")
    val dir=ensureModels();val hot=if(terms.isEmpty())"" else hotwordString(terms)
    setStatus("正在本地识别并切分说话人…")
    val (outcome,pureCandidates,unresolvedCandidates)=TimeAlignedAsr.Session(assets,dir,speakerKey,hot,vadKey,context=this@MainActivity,speakerThreshold=threshold,decisionConfig=decisionConfig).use{session->
     val data=session.process(samples,cancelled={!startRequested},source=uri.toString())
     Triple(data,session.takeLearningCandidates(),session.takeUnresolvedLearningCandidates())
    }
    outcome.put("speaker_decision_config",speakerDecisionJson(decisionConfig))
    if(!startRequested)throw InterruptedException("已停止")
    val runs=File(getExternalFilesDir(null),"runs");runs.mkdirs()
    learningRun?.collectPrioritized(outcome.getJSONArray("speaker_turn_transcripts"),pureCandidates,unresolvedCandidates,uri.toString(),"")
    learningRun?.collectFileSpanning(outcome.getJSONArray("speaker_turn_transcripts"),pureCandidates,unresolvedCandidates,uri.toString(),"")
    learningRun?.finish()
    val canonical=TranscriptPresentation.render(SpeakerTranscript.aligned(outcome))
    val result=TranscriptPresentation.render(TranscriptReview.renderFile(outcome,0L)).ifEmpty{canonical}
    outcome.put("transcript_text",canonical)
     .put("readable_transcript_text",result).put("transcript_scope","speaker_turns_only")
    val runName="aligned-${System.currentTimeMillis()}"
    File(runs,"$runName.json").writeText(outcome.toString())
    File(runs,"$runName.txt").writeText(result)
    reviewRows=TranscriptReview.fromResult(outcome)
    setResult(result);setStatus(listOfNotNull("说话人分段转写完成 · ${outcome.getDouble("total_ms").toLong()}毫秒",learningRun?.summary()).joinToString(" · "))
   }catch(e:Throwable){setStatus(if(e is InterruptedException)"已停止" else "转写与说话人关联失败：${e.message?:e.javaClass.simpleName}");android.util.Log.e("HotwordTest","alignment failed",e)}
   finally{diarizationRunning=false;active.set(false);startRequested=false;runOnUiThread{recognitionBusy=false;if(!destroyed)render()}}
  }.start()
 }
 private fun selectedSpeakerModel():String = SpeakerModels.normalize(prefs.getString("speaker_model",SpeakerModels.CAM))
 private fun chooseSpeakerModel(){
  if(active.get()||startRequested){Toast.makeText(this,"请先结束当前任务",Toast.LENGTH_SHORT).show();return}
  val names=arrayOf("CAM++","ERes2NetV2");val keys=arrayOf(SpeakerModels.CAM,SpeakerModels.ERES);val chosen=keys.indexOf(selectedSpeakerModel()).coerceAtLeast(0)
  hapticDialog().setTitle("选择声纹模型").setSingleChoiceItems(names,chosen){dialog,which->dialogTap(dialog);prefs.edit().putString("speaker_model",keys[which]).apply();dialog.dismiss();render()}.setNegativeButton("取消"){dialog,_->dialogTap(dialog)}.show()
 }
 private fun selectDiarizationFile(){
  val pick=Intent(Intent.ACTION_OPEN_DOCUMENT).apply{addCategory(Intent.CATEGORY_OPENABLE);type="audio/*";putExtra(Intent.EXTRA_MIME_TYPES,arrayOf("audio/wav","audio/x-wav","audio/wave","application/octet-stream"))}
  try{startActivityForResult(pick,43)}catch(e:Exception){Toast.makeText(this,"无法打开文件选择器",Toast.LENGTH_SHORT).show()}
 }
 private fun startDiarization(uri:Uri){
  if(!idleForReview())return
  clearContinuousFileText()
  val model=selectedSpeakerModel();diarizationRunning=true;startRequested=true;active.set(true);page=0;status="加载说话人切分模型…";transcript="";render()
  Thread{
   try{
    val samples=(if(uri.scheme=="file")File(uri.path!!).inputStream() else contentResolver.openInputStream(uri)?:error("无法打开所选文件")).use{WavReader.read16k(it)}
    if(!startRequested)throw InterruptedException("已停止")
    val outcome=DiarizationTest.processOne(assets,samples,model,-1)
    val dir=File(getExternalFilesDir(null),"runs");dir.mkdirs();File(dir,"diarization-${System.currentTimeMillis()}.json").writeText(outcome.toString())
    if(!startRequested){setStatus("已停止");return@Thread}
    val segments=outcome.getJSONArray("segments");val out=StringBuilder()
    val singleWindow=outcome.getString("processing_mode")=="single_window_segmentation_only"
    out.append(if(singleWindow)"不超过10秒：仅切分，未执行声纹聚类；编号为窗口内局部编号。\n\n" else "多窗口处理：已配置${SpeakerModels.name(model)}，是否实际进入声纹聚类取决于音频检测结果；编号为匿名编号。\n\n")
    if(segments.length()==0)out.append("未检测到说话人\n")
    for(i in 0 until segments.length()){val a=segments.getJSONObject(i);val start=String.format(java.util.Locale.ROOT,"%.2f",a.getDouble("start_seconds"));val end=String.format(java.util.Locale.ROOT,"%.2f",a.getDouble("end_seconds"));out.append("[$start—${end}秒]说话人${a.getInt("speaker_id")+1}\n")}
    setResult(out.toString());setStatus("本地切分完成 · ${if(singleWindow)"单窗口" else "多窗口"} · ${outcome.getDouble("process_ms").toLong()}毫秒")
   }catch(e:Throwable){setStatus(if(e is InterruptedException)"已停止" else "说话人切分失败：${e.message?:e.javaClass.simpleName}")}
   finally{diarizationRunning=false;active.set(false);startRequested=false;runOnUiThread{if(!destroyed)render()}}
  }.start()
 }
 private fun selectFile(resumeZip:Boolean=false){
  if(!idleForReview())return
  val pick=Intent(Intent.ACTION_OPEN_DOCUMENT).apply {addCategory(Intent.CATEGORY_OPENABLE);type="*/*";putExtra(Intent.EXTRA_MIME_TYPES,arrayOf("audio/wav","audio/x-wav","audio/wave","application/zip","application/x-zip-compressed","application/octet-stream"))}
  try{startActivityForResult(pick,if(resumeZip)RESUME_ZIP_REQUEST else 42)}catch(e:Exception){Toast.makeText(this,"无法打开文件选择器",Toast.LENGTH_SHORT).show()}
 }
 private fun selectDraft(){
  if(!idleForReview())return
  val pick=Intent(Intent.ACTION_OPEN_DOCUMENT).apply{addCategory(Intent.CATEGORY_OPENABLE);type="text/plain"}
  try{startActivityForResult(pick,45)}catch(_:Exception){Toast.makeText(this,"无法打开文件选择器",Toast.LENGTH_SHORT).show()}
 }
 private fun readDraft(uri:Uri){
  if(!idleForReview())return
  readingDraft=true
  refreshPolishUi()
  Thread{
   val parsed=runCatching{
    val stream=contentResolver.openInputStream(uri)?:error("无法读取所选文件。")
    stream.use{ImportedDraft.read(it)}
   }
   runOnUiThread{
    readingDraft=false
    if(destroyed||isFinishing)return@runOnUiThread
    refreshPolishUi()
    val draft=parsed.getOrElse{
     hapticDialog().setTitle("无法打开勘误稿").setMessage(it.message?:"读取失败。")
      .setPositiveButton("知道了"){dialog,_->dialogTap(dialog)}.show()
     return@runOnUiThread
    }
    hapticDialog().setTitle("打开已有勘误稿")
     .setMessage("已读到${draft.rows.size}条发言。打开后将替换测试页当前记录，保留稿中的时间和说话人。点击“重新生成摘要”时才会发送到已配置的云端服务。")
     .setNegativeButton("取消"){dialog,_->dialogTap(dialog)}
     .setPositiveButton("打开"){dialog,_->
      dialogTap(dialog)
      if(idleForReview())loadDraft(draft)
     }.show()
   }
  }.start()
 }
 private fun loadDraft(draft:TranscriptReview.Edited){
  clearContinuousFileText()
  reviewRows=emptyList()
  val shownDraft=draft.copy(rows=displayRows(draft.rows))
  completedEdit=shownDraft
  importedDraft=true
  editTarget=null
  recognitionSource="已导入勘误稿"
  reviewNote=""
  setStatus("共${draft.rows.size}条发言")
  showInstantPreview("")
  setResult("本次打开的是已有勘误稿，原始识别结果未载入。")
  polishText=TranscriptReview.render(shownDraft.rows)
  summaryText="点击“重新生成摘要”后，将使用这份勘误稿生成摘要。"
  page=0
  render()
  if(!cloudReady(cloudSettings.summary()))offerCloudSettings()
 }
 override fun onActivityResult(requestCode:Int,resultCode:Int,data:Intent?){
  super.onActivityResult(requestCode,resultCode,data)
  if(requestCode==CONTINUOUS_EXPORT_REQUEST){finishContinuousExport(data?.data,resultCode);return}
  if(learningEvaluation.onActivityResult(requestCode,resultCode,data))return
  if(resultCode!=Activity.RESULT_OK)return
  val uri=data?.data?:return
  when(requestCode){
   45->readDraft(uri)
   44->startAligned(uri)
   43->startDiarization(uri)
   42,RESUME_ZIP_REQUEST->{
    var name=uri.lastPathSegment?:"录音.wav"
    try{contentResolver.query(uri,arrayOf(OpenableColumns.DISPLAY_NAME),null,null,null)?.use{if(it.moveToFirst())name=it.getString(0)}}catch(_:Exception){}
    startBatch(uri,name,false,resumeZip=requestCode==RESUME_ZIP_REQUEST)
   }
  }
 }
 private fun copyLimited(input:java.io.InputStream,out:java.io.OutputStream,limit:Long):Long {
  val buffer=ByteArray(32768);var total=0L
  while(true){if(!startRequested)throw InterruptedException("已停止");val n=input.read(buffer);if(n<0)break;if(n==0)continue;total+=n;require(total<=limit){"文件超过大小限制"};out.write(buffer,0,n)};return total
 }
 private fun batchLine(start:Long,end:Long,offset:Long,label:String,speech:String):String=
  SpeakerTranscript.line((offset+start)*1000/16000,(offset+end)*1000/16000,label,speech)

 private fun batchTranscript(record:org.json.JSONObject,offset:Long):String=
  TranscriptReview.render(TranscriptReview.transcriptRows(record,record.optString("file"),offset))

 // Worker callbacks share one pending UI update. Only new speaker lines are appended.
 private inner class FileProgress(private val file:String,private val offset:Long,previous:String):TimeAlignedAsr.Progress {
  private val ui=android.os.Handler(android.os.Looper.getMainLooper())
  private val names=TranscriptPresentation.Names().apply{previous.lineSequence().forEach{line(it)}}
  private var scheduled=false
  private var nextUpdate=0L
  private var phase=""
  private var preview=""
  private val lines=StringBuilder()
  private val draw=Runnable { drawPending() }

  private fun schedule(){
   if(!scheduled){scheduled=true;ui.postAtTime(draw,nextUpdate)}
  }
  @Synchronized private fun drawPending(){
   scheduled=false;nextUpdate=android.os.SystemClock.uptimeMillis()+300
   if(destroyed||!startRequested)return
   setStatus("$file · $phase")
   showInstantPreview(preview)
   if(lines.isNotEmpty()){
    val draft=transcript as? StringBuilder?:StringBuilder(transcript).also{transcript=it}
    if(draft.isNotEmpty())lines.insert(0,'\n')
    draft.append(lines)
    if(page==0&&::resultView.isInitialized)resultView.append(lines.lineSequence().joinToString("\n"){names.line(it)})
    else lines.lineSequence().forEach{names.line(it)}
    lines.setLength(0)
    refreshExpanded()
   }
  }
  @Synchronized override fun onVad(index:Int,text:String){
   phase=if(index==0)"正在检测语音，等待首句文字" else "正在初步识别第${index}个语音段"
   if(text.isNotBlank())preview="即时预览（说话人待切分）：${text.trim()}"
   schedule()
  }
  @Synchronized override fun onDiarization(done:Int,total:Int){
   phase=if(total>0)"正在切分说话人 · 已处理${done}/${total}块" else "正在切分说话人，等待分段结果"
   schedule()
  }
  @Synchronized override fun onTurn(done:Int,total:Int,turn:org.json.JSONObject?){
   preview=""
   phase="正在分段转写 · 已识别${done}/${total}段 · 说话人标签暂定"
   if(turn!=null&&turn.optString("text").isNotBlank()){
    val line=batchLine(turn.getLong("start_sample"),turn.getLong("end_sample"),offset,SpeakerTranscript.turnLabel(turn),turn.getString("text"))
    if(lines.isNotEmpty())lines.append('\n')
    lines.append(line)
   }
   schedule()
  }
  @Synchronized override fun onGrouping(){
   phase="正在核对声纹分组，分段文字已识别，标签暂定"
   schedule()
  }
  @Synchronized fun finish(){
   ui.removeCallbacks(draw)
   runOnUiThread{showInstantPreview("")}
  }
 }

 private fun fileTranscriptCheckpoint()=File(noBackupFilesDir,"file-transcript.checkpoint")
 private fun liveTranscriptCheckpoint()=File(noBackupFilesDir,"live-transcript.checkpoint")
 private fun liveDeferredCheckpoint()=File(noBackupFilesDir,"live-speaker-recovery")

 private fun confirmDiscardLiveRecovery(){
  if(!idleForReview())return
  android.app.AlertDialog.Builder(this).setTitle("删除补分人缓存")
   .setMessage("删除为补分人保存的原音和任务记录，已保存的转写结果仍可查看。")
   .setNegativeButton("取消",null).setPositiveButton("删除"){_,_->
    if(!idleForReview())return@setPositiveButton
    setStatus(if(LiveDeferredRecovery.discard(liveDeferredCheckpoint()))"已删除补分人缓存" else "缓存未删除，可稍后再试")
    render()
   }.show()
 }

 private fun restoreLiveSpeakers(){
  if(!idleForReview())return
  val stop=AtomicBoolean(false)
  deferredReplayStop=stop
  recognitionBusy=true
  setStatus("正在用本机原音补分人…")
  render()
  Thread{
   val path=liveDeferredCheckpoint()
   val snapshot=LiveDeferredRecovery.read(path)
   val budget=OptionalInferenceBudget(applicationContext)
   val result=if(snapshot==null)null else try{
    LiveDeferredSpeakerReplay.replay(applicationContext,path,snapshot){!destroyed&&!stop.get()&&budget.allowsExtraWork()}
   }catch(e:Exception){
    android.util.Log.e("HotwordTest","补分人失败",e);null
   }
   runOnUiThread{
    deferredReplayStop=null
    recognitionBusy=false
    if(destroyed)return@runOnUiThread
    val entries=snapshot?.entries?.filter{it.segment.text.isNotBlank()}.orEmpty()
    if(entries.isEmpty()||snapshot==null){
     setStatus("没有可补分人的已提交正文")
     render()
     return@runOnUiThread
    }
    val labels=if(stop.get())emptyMap() else result?.labels.orEmpty()
    beginRecognition("恢复的手机录音",collectLearning=false)
    recognitionBusy=false
    reviewRows=entries.map{entry->
     val segment=entry.segment
     val label=labels[segment.index]?.text?:"说话人未识别"
     val prefix=SpeakerTranscript.line(segment.start*1000/16000,segment.end*1000/16000,label,"§").removeSuffix("§")
     TranscriptReview.Row("",prefix,segment.text)
    }
    transcript=TranscriptReview.render(reviewRows)
    polishText="可以对已恢复的正文勘误。"
    val count=labels.size
    val savedSeconds=snapshot.durableSamples/16000
    status=when{
     stop.get()->"已停止补分人，保留原文与缓存"
     count>0->"已补分人${count}段 · 可用原音${savedSeconds}秒"
     else->"已恢复正文，人物待定 · 可用原音${savedSeconds}秒"
    }
    render()
   }
  }.start()
 }

 private fun restoreLiveTranscript(){
  if(!idleForReview())return
  recognitionBusy=true
  Thread{
   val recovered=try{LiveTranscriptJournal.recover(liveTranscriptCheckpoint())}catch(e:Exception){
    android.util.Log.e("HotwordTest","恢复录音正文失败",e);null
   }
   val segments=recovered?.segments?.filter{it.text.isNotBlank()}.orEmpty()
   runOnUiThread{
    recognitionBusy=false
    if(destroyed)return@runOnUiThread
    if(segments.isEmpty()){
     setStatus("没有可恢复的录音正文")
     return@runOnUiThread
    }
    beginRecognition("恢复的手机录音",collectLearning=false)
    recognitionBusy=false
    reviewRows=segments.map{segment->
     val prefix=SpeakerTranscript.line(segment.startSample*1000/16000,segment.endSample*1000/16000,
      "说话人未识别","§").removeSuffix("§")
     TranscriptReview.Row("",prefix,segment.text)
    }
    transcript=TranscriptReview.render(reviewRows)
    polishText="可以对已恢复的正文勘误。"
    status="已恢复${segments.size}段正文 · 人物待定"
    render()
   }
  }.start()
 }

 private fun restoreFileTranscript(){
  if(!idleForReview())return
  recognitionBusy=true
  Thread{
   val recovered=try{FileTranscriptJournal.recover(fileTranscriptCheckpoint())}catch(e:Exception){
    android.util.Log.e("HotwordTest","恢复导入正文失败",e);null
   }
   runOnUiThread{
    recognitionBusy=false
    if(destroyed)return@runOnUiThread
    if(recovered==null){setStatus("没有可恢复的已完成正文");return@runOnUiThread}
    beginRecognition("恢复：${recovered.sourceName}",collectLearning=false)
    recognitionBusy=false
    transcript=recovered.text
    status="已恢复${recovered.completedFiles}条已完成录音的正文"
    render()
   }
  }.start()
 }

 private fun fileRunConfig(probe:Boolean,resume:Boolean):FileRunConfig {
  val production=!probe||intent.getBooleanExtra("probeUseProductionSettings",false)
  fun feature(extra:String,key:String,default:Boolean,legacyProbeDefault:Boolean=default):Boolean=when {
   probe&&intent.hasExtra(extra) -> intent.getBooleanExtra(extra,default)
   production -> prefs.getBoolean(key,default)
   else -> legacyProbeDefault
  }
  return FileRunConfig(
   FileRunConfig.Features(
    feature("probeVad","file_vad",true,prefs.getBoolean("file_vad",true)),
    feature("probeSpeaker","speaker_enabled",true,prefs.getBoolean("speaker_enabled",true)),
    feature("probeSpeakerTurns","live_speaker_turns",true,false),
    feature("probeContinuousTokens","file_continuous_tokens",false),feature("probeWavAntialias","file_wav_antialias",false),
    feature("probeReviewLongActivity","file_review_long_activity",false),
    feature("probeReviewShiftedSeconds","file_review_shifted_seconds",false),
    feature("probeReviewWindowSeams","file_review_window_seams",false),
    feature("probeReviewGlobalGroups","file_review_global_groups",false),prefs.getBoolean("auto_voice_learning",true)),
   if(probe&&intent.hasExtra("probeVadModel"))VadModelFactory.normalize(intent.getStringExtra("probeVadModel")) else selectedVadModel(),
   if(probe&&intent.hasExtra("probeSpeakerModel"))SpeakerModels.normalize(intent.getStringExtra("probeSpeakerModel")) else selectedSpeakerModel(),
   if(production)speakerThreshold() else LocalSpeakerTracker.EXPERIMENTAL_THRESHOLD,
   if(production)speakerDecisionConfig() else SpeakerDecisionConfig(),
   if(probe&&intent.getBooleanExtra("probeNoHotwords",false))emptyList() else words().toList(),
   readOnly=probe,reviewEnabled=production||intent.getBooleanExtra("probeDisplayReviews",false),resume=resume)
 }

 private fun startBatch(uri:Uri,name:String,probe:Boolean,resumeZip:Boolean=false){
  if(!idleForReview())return
  val config=fileRunConfig(probe,resumeZip)
  val useVad=config.useVad;val useSpeaker=config.useSpeaker;val useTurns=config.useTurns
  val speakerKey=config.speakerKey;val vadKey=config.vadKey
  val threshold=config.speakerThreshold;val decisionConfig=config.decision
  val continuousTokens=config.continuousTokens;val preprocessing=config.preprocessing
  val isZip=name.endsWith(".zip",ignoreCase=true)
  val batchResumeEligible=!probe&&isZip&&!useSpeaker
  if(resumeZip&&!batchResumeEligible){
   setStatus("请选择上次导入的ZIP，并使用上次的无声纹识别设置")
   return
  }
  val collectLearning=config.collectLearning
  beginRecognition("文件导入",collectLearning,config.requested.learning)
  startRequested=true;active.set(true);page=0;status="正在读取文件…";transcript="";render()
  val terms=config.hotwords
  val reviewLongActivity=config.reviewLong
  val reviewShiftedSeconds=config.reviewShifted
  val reviewWindowSeams=config.reviewSeams
  val reviewGlobalGroups=config.reviewGlobal
  val anyExtraReview=reviewLongActivity||reviewShiftedSeconds||reviewWindowSeams||reviewGlobalGroups
  val untimedFiles=org.json.JSONArray()
  val runId=java.util.UUID.randomUUID().toString()
  val started=System.nanoTime()
  val batchStageMs=org.json.JSONObject()
  fun elapsedMs(since:Long)=(System.nanoTime()-since)/1000000.0
  Thread {var engine:OnlineRecognizer?=null;var speaker:LocalSpeakerTracker?=null;var basicVoice:StableSpeakerAssignments?=null;var aligned:TimeAlignedAsr.Session?=null;val tmp=File(cacheDir,"import-"+System.nanoTime());tmp.mkdirs();val results=org.json.JSONArray();val output=StringBuilder();var message=""
   val readableOutput=StringBuilder()
   fun currentOutput()=if(probe)output.toString() else readableOutput.toString()
   var continuousResult:ContinuousFileText?=null
   var journal:FileTranscriptJournal?=null
   var journalFailed=false
   var allFilesCompleted=false
   try {
    // Bind the checkpoint to the archive while copying it for import, without reading it twice.
    val archiveDigest=if(batchResumeEligible)java.security.MessageDigest.getInstance("SHA-256")else null
    val inputFile=File(tmp,"source")
    (if(uri.scheme=="file")File(uri.path!!).inputStream() else contentResolver.openInputStream(uri)?:error("无法打开所选文件")).use{input->
     val source=if(archiveDigest==null)input else java.security.DigestInputStream(input,archiveDigest)
     inputFile.outputStream().use{copyLimited(source,it,512L*1024*1024)}
    }
    val hot=if(terms.isNotEmpty())hotwordString(terms) else ""
    val batchKey=archiveDigest?.let{digest->
     val installedAt=packageManager.getPackageInfo(packageName,0).lastUpdateTime
     FileBatchResume.Key(FileBatchResume.fingerprint(digest),FileBatchResume.configuration(installedAt,useVad,vadKey,preprocessing.name,hot))
    }
    // Preserve the actual ZIP entry ordinal even after display-name sorting.
    val files=mutableListOf<Triple<String,File,Int?>>()
    if(isZip) {
     var expanded=0L;var count=0
     ZipInputStream(inputFile.inputStream().buffered()).use { zip->
      while(true){if(!startRequested)throw InterruptedException("已停止");val entry=zip.nextEntry?:break;count++;require(count<=1000){"ZIP条目超过1000个"}
       val entryName=entry.name.replace('\\','/');val parts=entryName.split('/');require(!entryName.startsWith('/')&&!entryName.contains(':')&&parts.none{it==".."||it=="."}&&!entryName.contains('\u0000')){"ZIP包含不安全路径"}
       if(!entry.isDirectory && entryName.lowercase().endsWith(".wav")){
        val target=File(tmp,"item-${count}.wav");val bytes=target.outputStream().use { copyLimited(zip,it,minOf(50L*1024*1024,1024L*1024*1024-expanded)) };expanded+=bytes;files.add(Triple(entryName,target,count))
       } else if(!entry.isDirectory) {expanded+=copyLimited(zip,object:java.io.OutputStream(){override fun write(b:Int){};override fun write(b:ByteArray,off:Int,len:Int){}},minOf(50L*1024*1024,1024L*1024*1024-expanded))}
       require(expanded<=1024L*1024*1024){"ZIP解压超过1024MiB"};zip.closeEntry()
      }
     }
    } else {require(name.lowercase().endsWith(".wav")){"请选择WAV或ZIP"};require(inputFile.length()<=50L*1024*1024){"单个WAV超过50MiB"};files.add(Triple(name,inputFile,null))}
    require(files.isNotEmpty()){ "文件中没有WAV" };files.sortBy{it.first}
    val previousFiles=if(resumeZip){
     val resume=FileTranscriptJournal.resume(fileTranscriptCheckpoint(),checkNotNull(batchKey))
      ?:error("所选ZIP或识别设置与上次不同，或上次未留下连续完成的文件")
     FileBatchResume.validatedPrefix(resume.files,files.map{(label,_,ordinal)->FileBatchResume.Entry(label,ordinal)},
      if(useVad)"vad_segments" else "whole_file").also{journal=resume.journal}
    }else emptyList()
    batchStageMs.put("input_prepare",elapsedMs(started))
    val modelStarted=System.nanoTime()
    val model=ensureModels();if(!startRequested)throw InterruptedException("已停止")
    setStatus("加载模型，准备识别${files.size}条音频…")
    val reviewBudget=if(anyExtraReview)OptionalInferenceBudget(applicationContext) else null
    var reviewReferences:ShortAnswerDisplayReview.ReferenceCache?=null
    val reviewObserver:((FloatArray,org.json.JSONObject)->Unit)?=if(reviewLongActivity||reviewWindowSeams)
     ({vector,evidence->reviewReferences?.record(vector,evidence)}) else null
    if(useTurns)aligned=TimeAlignedAsr.Session(assets,model,speakerKey,hot,vadKey,context=this@MainActivity,
     speakerThreshold=threshold,decisionConfig=decisionConfig,evidenceObserver=reviewObserver)
    else{
     engine=OnlineRecognizer(config=OnlineRecognizerConfig(featConfig=FeatureConfig(sampleRate=16000,featureDim=80),modelConfig=OnlineModelConfig(transducer=OnlineTransducerModelConfig(encoder=File(model,"encoder-1920ms.onnx").path,decoder=File(model,"decoder-1920ms.onnx").path,joiner=File(model,"joiner-1920ms.onnx").path),tokens=File(model,"tokens.txt").path,numThreads=2,provider="cpu",modelType="zipformer2",modelingUnit=if(hot.isEmpty())"" else "bpe",bpeVocab=if(hot.isEmpty())"" else File(model,"bpe.vocab").path),enableEndpoint=false,decodingMethod=if(hot.isEmpty())"greedy_search" else "modified_beam_search",maxActivePaths=4,hotwordsScore=4.0f))
     if(useSpeaker)basicVoice=StableSpeakerAssignments(assets,this@MainActivity,speakerKey,decisionConfig)
    }
    batchStageMs.put("initial_model_setup",elapsedMs(modelStarted))
    val continuousInputs=mutableListOf<ContinuousFileText.Input>()
    val originalWholeText=mutableListOf<String>()
    var nextStart=0L
    var silentFiles=0
    var firstFailure=""
    files.forEachIndexed { index,(label,file,zipOrdinal)->
     if(!startRequested)throw InterruptedException("已停止")
     val progressLabel="第${index+1}条录音，共${files.size}条"
     setStatus("正在识别$progressLabel")
     val offset=nextStart
     val fileSegments=org.json.JSONArray()
     val completedLines=mutableListOf<String>()
     var sampleCount:Int?=null
     var continuousActivity:org.json.JSONObject?=null
     var stream:OnlineStream?=null
     var cancelled:InterruptedException?=null
     reviewReferences=null
     val saved=previousFiles.getOrNull(index)
     val trace=FileRunTrace(config)
     var audioId:String?=null
     val fileStarted=System.nanoTime()
     val progress=if(useTurns&&!probe&&saved==null)FileProgress(progressLabel,offset,currentOutput()) else null
     val record=try{
      if(saved!=null){
       val count=saved.getInt("input_samples")
       check(saved.getLong("merged_offset_samples")==offset){"已保存的录音时间不连续"}
       sampleCount=count
       nextStart+=count
       saved
      }else{
      val decodeStarted=System.nanoTime()
      val decoded=file.inputStream().use{WavReader.readWithFormat(it,preprocessing){!startRequested}}
      val samples=decoded.samples
      trace.stageMs.put("wav_decode",elapsedMs(decodeStarted))
      if(decoded.antialiasApplied)trace.applied("wav_antialias")
      else if(config.requested.wavAntialias)trace.skipped.put("wav_antialias","already_16k_mono")
      sampleCount=samples.size
      nextStart+=samples.size
      if(!startRequested)throw InterruptedException("已停止")
      val location=if(zipOrdinal!=null)FileSourceIdentity.zipEntry(uri.toString(),zipOrdinal,label) else FileSourceIdentity.singleFile(uri.toString())
      val identityStarted=System.nanoTime()
      val viewIdentity=FileSourceIdentity.recording(location,samples,decoded.rawAudioId){!startRequested}
      trace.stageMs.put("pcm_view_identity",elapsedMs(identityStarted))
      trace.decodedInput(decoded,location,viewIdentity)
      val sourceIdentity=if(useSpeaker&&(!probe||config.reviewEnabled))viewIdentity else location
      audioId=FileSourceIdentity.diagnosticId(viewIdentity)
      if(useTurns){
       if(reviewLongActivity||reviewWindowSeams)reviewReferences=ShortAnswerDisplayReview.ReferenceCache(speakerKey,sourceIdentity)
       fun reviewTurns(activity:org.json.JSONObject,turns:org.json.JSONArray):org.json.JSONArray {
        val reviewStarted=System.nanoTime()
        val allowExtra=reviewBudget?.allowsExtraWork()!=false
        if(!allowExtra){
         if(reviewLongActivity)trace.skipped.put("review_long_activity","deferred_thermal")
         if(reviewShiftedSeconds)trace.skipped.put("review_shifted_seconds","deferred_thermal")
         if(reviewWindowSeams)trace.skipped.put("review_window_seams","deferred_thermal")
         if(reviewGlobalGroups)trace.skipped.put("review_global_groups","deferred_thermal")
        }
        val reviewed=ShortAnswerDisplayReview.apply(assets,decisionConfig,samples,activity,turns,
         enableShiftedSeconds=allowExtra&&reviewShiftedSeconds,reviewLongActivity=allowExtra&&reviewLongActivity,referenceCache=reviewReferences){!startRequested}
        trace.applied("review_short_answers")
        if(allowExtra&&reviewLongActivity)trace.applied("review_long_activity")
        if(allowExtra&&reviewShiftedSeconds)trace.applied("review_shifted_seconds")
        val seamRows=if(allowExtra&&reviewWindowSeams)try{
         ShortAnswerDisplayReview.reviewWindowSeams(assets,decisionConfig,samples,activity,reviewed,reviewReferences){!startRequested}
          .also{trace.applied("review_window_seams")}
        }catch(e:InterruptedException){throw e}catch(e:Exception){
         trace.fallback.put("review_window_seams",e.javaClass.simpleName)
         android.util.Log.w("HotwordTest","跨活动窗复核失败，保留原署名",e);reviewed
        }else reviewed
        val displayRows=if(allowExtra&&reviewGlobalGroups)try{
         FileGlobalSpeakerReview.apply(assets,decisionConfig,samples,activity,seamRows){!startRequested}
          .also{trace.applied("review_global_groups")}
        }catch(e:InterruptedException){throw e}catch(e:Exception){
         trace.fallback.put("review_global_groups",e.javaClass.simpleName)
         android.util.Log.w("HotwordTest","全局归组复核失败，保留原署名",e);seamRows
        }else seamRows
        trace.stageMs.put("display_review",trace.stageMs.optDouble("display_review",0.0)+elapsedMs(reviewStarted))
        return displayRows
       }
       val data=aligned!!.process(samples,cancelled={!startRequested},progress=progress,source=sourceIdentity,
        continuousSpeakerText=continuousTokens,reviewContinuousActivity=if(config.reviewEnabled) ::reviewTurns else null).put("mode","speaker_turns")
        .put("transcript_scope","speaker_turns_only").put("speaker_decision_config",speakerDecisionJson(decisionConfig))
       val pure=aligned!!.takeLearningCandidates();val unresolved=aligned!!.takeUnresolvedLearningCandidates()
       if(!data.has("continuous_text_original")){
        val turns=data.getJSONArray("speaker_turn_transcripts")
        learningRun?.collectPrioritized(turns,pure,unresolved,sourceIdentity,label,offset)
        learningRun?.collectFileSpanning(turns,pure,unresolved,sourceIdentity,label,offset)
        if(config.reviewEnabled)data.optJSONObject("raw_speech_activity")?.let{activity->
         data.put("speaker_turn_transcripts",reviewTurns(activity,turns))
        }
       }
       if(listOf("review_long_activity","review_shifted_seconds","review_window_seams","review_global_groups")
        .any{trace.skipped.optString(it)=="deferred_thermal"})data.put("optional_speaker_review","deferred_thermal")
       data
      }else if(useVad){
       val recognizer=checkNotNull(engine)
       val previousFiles=currentOutput()
       fun preview(partial:String=""){
        setResult(listOf(previousFiles,completedLines.joinToString("\n"),partial).filter{it.isNotBlank()}.joinToString("\n"))
       }
       val pure=basicVoice?.observe(samples,sourceIdentity).orEmpty()
       val unresolved=basicVoice?.takeUnresolvedLearningCandidates(sourceIdentity).orEmpty()
       val outcome=VadFilePipeline(assets,vadKey).process(samples,recognizer,hot,cancelled={!startRequested},
        onPartial={_,start,end,current->
         preview(batchLine(start.toLong(),end.toLong(),offset,if(useSpeaker)"待确认" else "未区分",current))
        },onFinal={segment->
         val row=segment.json()
         basicVoice?.let{resolver->
          val resolved=resolver.resolve(org.json.JSONArray().put(row),sourceIdentity,final=true).getJSONObject(0)
          val keys=resolved.keys();while(keys.hasNext()){val key=keys.next();row.put(key,resolved.get(key))}
         }
         fileSegments.put(row)
         if(segment.text.isNotBlank()){
          val id=SpeakerTranscript.segmentLabel(row).ifBlank{"未区分"}
          completedLines.add(batchLine(segment.startSample.toLong(),segment.endSample.toLong(),offset,id,segment.text))
         }
         preview()
        })
       val data=outcome.json().put("segments",fileSegments).put("mode","vad_segments")
        .put("decoding",if(hot.isEmpty())"greedy_search" else "modified_beam_search")
       if(useSpeaker){
        learningRun?.collectPrioritized(fileSegments,pure,unresolved,sourceIdentity,label,offset)
        learningRun?.collectFileSpanning(fileSegments,pure,unresolved,sourceIdentity,label,offset)
        basicVoice?.activityEvidence(sourceIdentity)?.let{activity->
         continuousActivity=activity
         data.put("raw_speech_activity",activity)
         if(config.reviewEnabled&&fileSegments.length()>0){
          val reviewStarted=System.nanoTime()
          data.put("segments",ShortAnswerDisplayReview.apply(assets,decisionConfig,samples,activity,fileSegments){!startRequested})
          trace.applied("review_short_answers")
          trace.stageMs.put("display_review",elapsedMs(reviewStarted))
         }
        }
       }
       if(useSpeaker)data.put("speaker_decision_config",speakerDecisionJson(decisionConfig))
        .put("speaker_status","experimental_segment_assignment").put("speaker_model",SpeakerModels.name(speakerKey))
        .put("speaker_threshold_status","uncalibrated")
       data
      }else{
       val recognizer=checkNotNull(engine)
       val current=recognizer.createStream(hot);stream=current
       var off=0
       while(off<samples.size){
        if(!startRequested)throw InterruptedException("已停止")
        val end=minOf(off+800,samples.size);current.acceptWaveform(samples.copyOfRange(off,end),16000)
        off=end;while(recognizer.isReady(current))recognizer.decode(current)
       }
       current.acceptWaveform(FloatArray(2580*16),16000);current.inputFinished()
       while(recognizer.isReady(current))recognizer.decode(current)
       org.json.JSONObject().put("status","completed").put("mode","whole_file").put("text",recognizer.getResult(current).text)
        .put("start_ms",0).put("end_ms",samples.size*1000L/16000)
        .put("time_source","整个文件输入区间，非语音边界或词级时间")
        .put("speaker_id",org.json.JSONObject.NULL).put("word_timestamps",org.json.JSONObject.NULL).put("confidence",org.json.JSONObject.NULL)
      }
      }
     }catch(e:Exception){
      if(e is InterruptedException)cancelled=e else if(firstFailure.isEmpty())firstFailure="$label：${e.message?:"未知错误"}"
      org.json.JSONObject().put("status",if(cancelled==null)"failed" else "interrupted")
       .put("error",e.message?:"未知错误").put("segments",fileSegments)
     }finally{progress?.finish();stream?.release()}

     trace.stageMs.put("file_pipeline",elapsedMs(fileStarted))
     trace.finish(record,audioId,reused=saved!=null)
     record.put("file",label).put("file_order",index+1).put("zip_entry_ordinal",zipOrdinal?:org.json.JSONObject.NULL)
     val count=sampleCount
     if(count==null){
      untimedFiles.put(label)
      record.put("input_samples",org.json.JSONObject.NULL).put("merged_offset_ms",org.json.JSONObject.NULL)
     }else{
      record.put("input_samples",count).put("duration_ms",count*1000L/16000).put("merged_offset_samples",offset).put("merged_offset_ms",offset*1000/16000)
     }
     if(!probe&&count!=null&&record.optString("status")=="completed"){
      if(useVad){
       try{
        val activity=continuousActivity
        val evidence=if(activity==null)record else org.json.JSONObject()
         .put("segments",record.getJSONArray("segments")).put("raw_speech_activity",activity)
        val decoded=record.optString("continuous_text_original").takeIf{record.has("continuous_text_original")}
        val regions=if(decoded==null)TimeAlignedAsr.continuousRegions(evidence,count) else emptyList()
        continuousInputs.add(ContinuousFileText.Input(file,count,regions,preprocessing,decoded))
       }catch(e:Exception){android.util.Log.e("HotwordTest","准备连续正文区间失败",e)}
      }else originalWholeText.add(record.getString("text"))
     }
     val fileText=batchTranscript(record,0L)
     record.put("transcript_text",fileText)
     results.put(record)
     val completed=record.optString("status")=="completed"
     val displayedFile=if(!probe&&fileText.isNotEmpty())TranscriptReview.renderFile(record,offset) else ""
     if(!probe&&saved==null&&completed&&count!=null&&!journalFailed){
      try{
       val draft=journal?:FileTranscriptJournal.begin(fileTranscriptCheckpoint(),name,batchKey).also{journal=it}
       journalFailed=!draft.appendCompleted(index+1,offset,count,displayedFile,if(batchKey!=null)record.toString() else null)
      }catch(e:Exception){
       journalFailed=true
       android.util.Log.e("HotwordTest","保存导入进度失败",e)
      }
     }
     if(fileText.isNotEmpty()){
      if(output.isNotEmpty())output.append('\n')
      output.append(if(offset==0L)fileText else batchTranscript(record,offset))
      if(!probe){
       if(readableOutput.isNotEmpty())readableOutput.append("\n\n")
       readableOutput.append(displayedFile)
      }
     }else if(record.optString("status")=="completed")silentFiles++
     setResult(currentOutput())
     cancelled?.let{throw it}
    }
    val successful=(0 until results.length()).count{results.getJSONObject(it).optString("status")=="completed"}
    allFilesCompleted=successful==files.size
    message=buildString{
     append("识别完成：${successful}/${files.size}条成功")
     if(previousFiles.isNotEmpty())append("，复用${previousFiles.size}条已完成结果")
     if(silentFiles>0)append("，${silentFiles}条未识别到文字")
     if(firstFailure.isNotEmpty())append("。失败：$firstFailure")
     if(untimedFiles.length()>0)append("。时间仅累计可读取的WAV，${untimedFiles.length()}个文件的时长未知，未计时")
    }
    if(startRequested && successful==files.size){
     reviewRows=(0 until results.length()).flatMap{i->val record=results.getJSONObject(i);TranscriptReview.fromResult(record,record.optString("file"))}
    }
    if(!probe&&startRequested&&successful>0){
     if(useVad&&continuousInputs.size==successful){
      val retained=continuousInputs.filter{it.decoded==null&&it.regions.isNotEmpty()}.map{it.wave}.toSet()
      continuousResult=ContinuousFileText(tmp,model,hot,continuousInputs.toList())
      tmp.listFiles()?.filter{it !in retained}?.forEach{it.delete()}
     }else if(!useVad){
      continuousResult=ContinuousFileText(null,model,hot,emptyList(),ContinuousFileText.originalText(originalWholeText))
     }
    }
   }catch(e:Throwable){message=if(e is InterruptedException)"已停止" else "导入失败：${e.message}";android.util.Log.e("HotwordTest","batch failed",e)}
   finally {
    try{aligned?.close()}catch(_:Exception){};try{basicVoice?.close();speaker?.close()}catch(_:Exception){};try{engine?.release()}catch(_:Exception){}
    if(continuousResult==null||!useVad){tmp.listFiles()?.forEach{it.delete()};tmp.delete()}
    val learningStarted=System.nanoTime()
    if(collectLearning){setStatus("转写完成，正在本地筛选声纹候选…");learningRun?.finish();message+=" · "+(learningRun?.summary()?:"")}
    else if(!probe)message+=" · 本次未进行声纹学习"
    if(collectLearning)batchStageMs.put("voice_learning",elapsedMs(learningStarted))
    batchStageMs.put("end_to_end_before_result_write",elapsedMs(started))
    if(journalFailed&&!allFilesCompleted)message+=" · 部分进度未能保存"
    startRequested=false;active.set(false);setResult(currentOutput());setStatus(message)
    val used=org.json.JSONArray()
    terms.forEach{(word,score)->used.put(org.json.JSONObject().put("word",word).put("score",score.toDouble()))}
    val shownOutput=TranscriptPresentation.render(currentOutput())
    val revision=runCatching{assets.open("build_source_revision.txt").bufferedReader().use{it.readLines()}}.getOrNull().orEmpty()
    val payload=org.json.JSONObject().put("status",message).put("run_id",runId)
     .put("commit",revision.getOrNull(0)?:org.json.JSONObject.NULL)
     .put("source_worktree",revision.getOrNull(1)?:org.json.JSONObject.NULL)
     .put("run_config",config.json()).put("stage_ms",batchStageMs)
     .put("mode",if(useTurns)"speaker_turns" else if(useVad)"vad_segments" else "whole_file")
     .put("transcript_text",if(probe)shownOutput else TranscriptPresentation.render(output.toString()))
     .put("voice_learning",if(probe)org.json.JSONObject.NULL else learningRun?.json())
     .put("transcript_scope",if(useTurns)"speaker_turns_only" else if(useVad)"vad_segments" else "whole_file")
     .put("merged_time_basis","顺序拼接可读取WAV的16kHz采样时长，单文件记录内为相对时间")
     .put("time_excluded_files",untimedFiles)
     .put("wav_preprocessing",preprocessing.name)
     .put("decoding",if(terms.isEmpty())"greedy_search" else "modified_beam_search")
     .put("hotwords",used).put("results",results)
    if(!probe)payload.put("readable_transcript_text",shownOutput)
    try{
     if(probe)File(getExternalFilesDir(null),"batch-result.json").writeText(payload.toString())
     else if(!resumeZip||results.length()>0){
      val dir=File(getExternalFilesDir(null),"runs");dir.mkdirs();val runName="transcript-${System.currentTimeMillis()}"
      File(dir,"$runName.json").writeText(payload.toString());File(dir,"$runName.txt").writeText(shownOutput)
      if(allFilesCompleted)journal?.discard()
     }
    }catch(e:Exception){android.util.Log.e("HotwordTest","保存结果失败",e);setStatus("$message；结果保存失败：${e.message}")}
    val finishedContinuous=continuousResult
    runOnUiThread{
     recognitionBusy=false
     if(destroyed)finishedContinuous?.releaseAudio()
     else{continuousFileText=finishedContinuous;render()}
    }
   }
  }.start()
 }
 private fun runLiveReplayProbe(){
  Thread{var e:OnlineRecognizer?=null;val out=File(getExternalFilesDir(null),"live-replay-result.json")
   try{val dir=ensureModels();val samples=File(getExternalFilesDir(null),"probe.wav").inputStream().use{WavReader.read16k(it)};e=OnlineRecognizer(config=OnlineRecognizerConfig(featConfig=FeatureConfig(sampleRate=16000,featureDim=80),modelConfig=OnlineModelConfig(transducer=OnlineTransducerModelConfig(encoder=File(dir,"encoder-1920ms.onnx").path,decoder=File(dir,"decoder-1920ms.onnx").path,joiner=File(dir,"joiner-1920ms.onnx").path),tokens=File(dir,"tokens.txt").path,numThreads=2,provider="cpu",modelType="zipformer2"),enableEndpoint=false,decodingMethod="greedy_search"));val items=org.json.JSONArray();val vadKey=VadModelFactory.normalize(intent.getStringExtra("probeVadModel"));val v=VadLiveSegmenter(assets,vadKey){seg->val s=e.createStream();try{var p=0;while(p<seg.samples.size){val end=minOf(p+800,seg.samples.size);s.acceptWaveform(seg.samples.copyOfRange(p,end),16000);p=end;while(e.isReady(s))e.decode(s)};s.acceptWaveform(FloatArray(2580*16),16000);s.inputFinished();while(e.isReady(s))e.decode(s);items.put(org.json.JSONObject().put("start_sample",seg.startSample).put("end_sample",seg.endSample).put("text",e.getResult(s).text))}finally{s.release()}};try{var p=0;while(p<samples.size){val end=minOf(p+800,samples.size);v.accept(samples.copyOfRange(p,end));p=end};v.finish();out.writeText(org.json.JSONObject().put("status","completed").put("input_samples",v.inputSamples()).put("vad_model",VadModelFactory.name(vadKey)).put("segments",items).toString())}finally{v.close()}}
   catch(t:Throwable){out.writeText(org.json.JSONObject().put("status","failed").put("error",t.message?:t.javaClass.simpleName).toString())}finally{e?.release()}
  }.start()
 }
 private fun runProbe(){
  Thread {
   var engine:OnlineRecognizer?=null;var stream:OnlineStream?=null
   val output=File(getExternalFilesDir(null),"probe-result.json")
   try {
    val dir=ensureModels();val file=File(getExternalFilesDir(null),"probe.wav")
    val data=file.readBytes();val b=java.nio.ByteBuffer.wrap(data).order(java.nio.ByteOrder.LITTLE_ENDIAN)
    require(data.size>44 && String(data,0,4)=="RIFF" && String(data,8,4)=="WAVE") {"要求PCM WAV"}
    var offset=12;var payload=0;var length=0;var formatOk=false
    while(offset+8<=data.size){val tag=String(data,offset,4);val size=b.getInt(offset+4);require(size>=0 && offset+8L+size<=data.size);if(tag=="fmt "){require(size>=16);formatOk=b.getShort(offset+8).toInt()==1 && b.getShort(offset+10).toInt()==1 && b.getInt(offset+12)==16000 && b.getShort(offset+22).toInt()==16};if(tag=="data"){payload=offset+8;length=size;break};offset+=8+size+(size%2)}
    require(formatOk && length>0 && length%2==0){"要求16kHz单声道PCM16 WAV"}
    val term=intent.getStringExtra("probeWord")?:"";val hot=if(term.isBlank())"" else hotwordString(listOf(term to 4f));val begin=System.nanoTime()
    engine=OnlineRecognizer(config=OnlineRecognizerConfig(featConfig=FeatureConfig(sampleRate=16000,featureDim=80),modelConfig=OnlineModelConfig(transducer=OnlineTransducerModelConfig(encoder=File(dir,"encoder-1920ms.onnx").path,decoder=File(dir,"decoder-1920ms.onnx").path,joiner=File(dir,"joiner-1920ms.onnx").path),tokens=File(dir,"tokens.txt").path,numThreads=2,provider="cpu",modelType="zipformer2",modelingUnit="bpe",bpeVocab=File(dir,"bpe.vocab").path),enableEndpoint=false,decodingMethod="modified_beam_search",maxActivePaths=4,hotwordsScore=4.0f))
    stream=engine.createStream(hot);var sample=0;val total=length/2
    while(sample<total){val n=minOf(800,total-sample);stream.acceptWaveform(FloatArray(n){b.getShort(payload+2*(sample+it))/32768f},16000);sample+=n;while(engine.isReady(stream))engine.decode(stream)}
    stream.acceptWaveform(FloatArray(2580*16),16000);stream.inputFinished();while(engine.isReady(stream))engine.decode(stream)
    val result=org.json.JSONObject().put("status","completed").put("text",engine.getResult(stream).text).put("term",term).put("encoded",hot).put("decode","modified_beam_search").put("seconds",(System.nanoTime()-begin)/1e9)
    output.writeText(result.toString());setStatus("测试完成")
   }catch(e:Throwable){output.writeText(org.json.JSONObject().put("status","failed").put("error",e.message?:e.javaClass.simpleName).toString());android.util.Log.e("HotwordTest","probe failed",e);setStatus("测试失败：${e.message}")}
   finally{try{stream?.release()}catch(_:Exception){};try{engine?.release()}catch(_:Exception){}}
  }.start()
 }
 private fun start(){if(!idleForReview())return;val useVad=prefs.getBoolean("file_vad",true);val speakerEnabled=useVad&&prefs.getBoolean("speaker_enabled",true);val speakerKey=selectedSpeakerModel();val vadKey=selectedVadModel();val threshold=speakerThreshold();val decisionConfig=speakerDecisionConfig();val turnMode=useVad&&speakerEnabled&&prefs.getBoolean("live_speaker_turns",true);if(useVad && vadKey==VadModelFactory.FSMN){setStatus("FSMN仅支持60秒以内的离线文件，请切换Silero或TEN后录音");Toast.makeText(this,"FSMN不支持实时录音",Toast.LENGTH_LONG).show();return};beginRecognition("手机麦克风");startRequested=true;status="正在准备模型…";transcript="";render();val terms=words()
  val liveSource=learningLiveSource
  val recoveryRequested=turnMode&&prefs.getBoolean("live_deferred_recovery_once",false)
  if(recoveryRequested)prefs.edit().remove("live_deferred_recovery_once").apply()
  Thread{var recorder:AudioRecord?=null;var engine:OnlineRecognizer?=null;var stream:OnlineStream?=null;var liveSpeaker:LiveSpeakerLabeler?=null;var liveSpeakerError:String?=null;var turnSplitter:LiveSpeakerTurnSegmenter?=null;var captureThread:Thread?=null;var speakerWorker:java.util.concurrent.ExecutorService?=null
   var liveJournal:LiveTranscriptJournal?=null
   var deferredCache:LiveDeferredRecovery?=null
   var checkpointFailed=false
   try{val dir=ensureModels();if(!startRequested)return@Thread;val h=if(terms.isNotEmpty())hotwordString(terms) else null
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
    val min=AudioRecord.getMinBufferSize(16000,AudioFormat.CHANNEL_IN_MONO,AudioFormat.ENCODING_PCM_16BIT);check(min>0){"设备不支持16kHz单声道录音"};recorder=AudioRecord(MediaRecorder.AudioSource.MIC,16000,AudioFormat.CHANNEL_IN_MONO,AudioFormat.ENCODING_PCM_16BIT,maxOf(min,6400));check(recorder.state==AudioRecord.STATE_INITIALIZED){"麦克风初始化失败"};recorder.startRecording();active.set(true);setStatus("正在录音，请说话 · ${if(h==null)"无热词" else "热词${terms.size}个"}");setResult("")
    val queue=java.util.concurrent.ArrayBlockingQueue<FloatArray>(if(turnMode)1200 else 400)
    val overflow=AtomicBoolean(false)
    val captureError=java.util.concurrent.atomic.AtomicReference<String?>(null)
    val captureDevice=recorder
    val reader=Thread {
      try {
       val buffer=ShortArray(800)
       while(active.get() && startRequested){
        val n=captureDevice.read(buffer,0,buffer.size)
        if(n<0){captureError.set("录音读取失败：$n");break}
        if(n==0)continue
        if(!queue.offer(FloatArray(n){buffer[it]/32768f})) {overflow.set(true);active.set(false);break}
       }
      } catch(e:Throwable){captureError.set(e.message?:"录音读取异常");active.set(false)}
    }
    fun saveLive(payload:org.json.JSONObject,body:String,durable:Boolean=false){
     val runs=File(getExternalFilesDir(null),"runs");runs.mkdirs()
     val name="live-${System.currentTimeMillis()}"
     val shown=TranscriptPresentation.render(body)
     val result=File(runs,"$name.json")
     val resultText=payload.put("transcript_text",shown).toString()
     if(durable){
      val temporary=File.createTempFile("$name-",".tmp",runs)
      try{
       temporary.outputStream().use{file->
        val writer=file.writer(Charsets.UTF_8)
        writer.write(resultText);writer.flush();file.fd.sync()
       }
       java.nio.file.Files.move(temporary.toPath(),result.toPath(),
        java.nio.file.StandardCopyOption.ATOMIC_MOVE,java.nio.file.StandardCopyOption.REPLACE_EXISTING)
      }finally{temporary.delete()}
      try{File(runs,"$name.txt").writeText(shown)}catch(e:Exception){
       android.util.Log.w("HotwordTest","文本导出失败，请从已保存的录音结果重新导出",e)
      }
     }else{
      result.writeText(resultText)
      File(runs,"$name.txt").writeText(shown)
     }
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
      runOnUiThread{if(!destroyed)showInstantPreview(if(text.isEmpty())"" else "正在识别：$text")}
     }
     var observed:Long
     var lastLiveUpdate=0L
     var turnDisplayDirty=false

     val liveConfig=org.json.JSONObject().put("sample_rate",16000).put("asr_model","x-asr-1920ms")
      .put("vad_model",vadKey).put("speaker_enabled",speakerEnabled).put("speaker_model",speakerKey)
      .put("speaker_turns",turnMode).put("speaker_decision",speakerDecisionJson(decisionConfig))
      .put("hotwords",h?:org.json.JSONObject.NULL).toString()
     try{
      liveJournal=LiveTranscriptJournal.begin(liveTranscriptCheckpoint(),liveSource,liveConfig)
     }catch(e:Exception){
      checkpointFailed=true
      android.util.Log.e("HotwordTest","录音正文恢复记录初始化失败",e)
     }
     if(recoveryRequested)try{
      // The replay needs the acoustic configuration, never the enrolled learner or hotwords.
      deferredCache=LiveDeferredRecovery.begin(liveDeferredCheckpoint(),liveSource,
       org.json.JSONObject(liveConfig).apply{remove("hotwords")}.toString())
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
      runOnUiThread{if(!destroyed)render()}
      try{
       val replay=LiveDeferredSpeakerReplay.replay(applicationContext,liveDeferredCheckpoint(),recoverySnapshot){
        !destroyed&&!stop.get()&&inferenceBudget.allowsExtraWork()
       }
       if(destroyed||stop.get())0 else{
        applyDeferredLabels(turnSlots,speaker,liveSource,replay.labels){slot->recoveryPhase(slot,LiveDeferredRecovery.Stage.RESOLVED)}
       }
      }catch(e:Exception){
       android.util.Log.w("HotwordTest","实时录音补分人失败，保留原文和待定",e);0
      }finally{deferredReplayStop=null}
     }else 0
     val displayedTurns=if(turnMode)liveTurnRows(turnSlots,speaker,liveSource,reconcile=true) else null
     val finalText=displayedTurns?.let(SpeakerTranscript::live)?:finished.toString().trimEnd('\n')
     setResult(finalText)
     setStatus("录音已结束，正在本地筛选声纹候选…")
     learner?.finish()
     val audioError=captureError.get()
     val payload=org.json.JSONObject().put("voice_learning",learner?.json())
      .put("status",when{overflow.get()->"queue_overflow";audioError!=null->"capture_error";else->"completed"})
      .put("capture_error",audioError?:org.json.JSONObject.NULL).put("mode","live_vad_segments")
      .put("live_source",liveSource).put("transcript_checkpoint_interrupted",checkpointFailed)
      .put("deferred_recovery",org.json.JSONObject().put("requested",recoveryRequested)
       .put("cache_available",recoverySnapshot!=null).put("durable_pcm_samples",recoverySnapshot?.durableSamples?:0)
       .put("pcm_complete",recoverySnapshot?.audioComplete==true&&recoverySnapshot.durableSamples==observed&&!overflow.get()&&audioError==null)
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
      .put("speaker_decision_config",speakerDecisionJson(decisionConfig))
      .put("transcript_scope",if(turnMode)"speaker_turns_with_vad_fallback" else "vad_segments")
     if(displayedTurns!=null){
      payload.put("speaker_turn_transcripts",displayedTurns)
      val original=ContinuousFileText.originalText((0 until segments.length()).map{segments.getJSONObject(it).getString("original_vad_text")})
      payload.put("original_vad_transcript_text",original)
      if(original.isNotEmpty()){
       val completedOriginal=ContinuousFileText(null,dir,h?:"",emptyList(),original=original)
       runOnUiThread{if(!destroyed)continuousFileText=completedOriginal}
      }
     }
     saveLive(payload,finalText,durable=liveJournal!=null)
     try{liveJournal?.discard()}catch(e:Exception){
      android.util.Log.w("HotwordTest","清理已完成录音的恢复记录失败",e)
     }
     if(!overflow.get() && audioError==null)reviewRows=TranscriptReview.fromResult(payload)
     val details=mutableListOf<String>()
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
    captureError.get()?.let { throw IllegalStateException(it) }
    recorder.stop();wholeStream.acceptWaveform(FloatArray((1920+660)*16),16000);wholeStream.inputFinished()
    while(engine.isReady(wholeStream))engine.decode(wholeStream)
    val speech=engine.getResult(wholeStream).text
    val endMs=inputSamples*1000/16000
    val finalText=SpeakerTranscript.line(0L,endMs,"未区分",speech)
    val payload=org.json.JSONObject().put("status",if(overflow.get())"queue_overflow" else "completed")
     .put("mode","live_whole_recording").put("transcript_scope","whole_recording").put("text",speech)
     .put("start_ms",0).put("end_ms",endMs).put("sample_rate",16000).put("input_samples",inputSamples)
     .put("time_source","本次实际录音输入区间，非词级时间").put("speaker_id",org.json.JSONObject.NULL)
     .put("word_timestamps",org.json.JSONObject.NULL).put("confidence",org.json.JSONObject.NULL)
    setResult(finalText)
    saveLive(payload,finalText)
    if(!overflow.get() && speech.isNotBlank()){
     val prefix=SpeakerTranscript.line(0L,endMs,"未区分","§").removeSuffix("§")
     reviewRows=listOf(TranscriptReview.Row("",prefix,speech))
    }
    setStatus(when{
     overflow.get()->"识别处理跟不上录音，缓冲区已满，录音提前结束；结果可能不完整"
     finalText.isEmpty()->"未识别到文字"
     else->"识别完成"
    })
   }catch(e:Throwable){reviewRows=emptyList();setStatus("识别失败：${e.message?:e.javaClass.simpleName}");android.util.Log.e("HotwordTest","识别失败",e)}finally{
    active.set(false);startRequested=false
    liveJournal?.close()
    try{if(recorder?.recordingState==AudioRecord.RECORDSTATE_RECORDING)recorder.stop()}catch(_:Exception){}
    speakerWorker?.shutdownNow()
    var interrupted=false
    while(captureThread?.isAlive==true){
     try{captureThread.join()}catch(_:InterruptedException){interrupted=true}
    }
    deferredCache?.close()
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
    runOnUiThread{recognitionBusy=false;if(!destroyed)render()}
   }
  }.start()
 }
}

