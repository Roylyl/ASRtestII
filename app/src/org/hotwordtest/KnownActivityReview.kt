package org.hotwordtest

import java.util.concurrent.CancellationException
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.ceil
import kotlin.math.floor

/** Review original centered contexts within one file and one fixed model configuration. */
internal object KnownActivityReview {
 private const val RATE=16000
 internal const val CONTEXT_SAMPLES=30*RATE

 data class Window(val index:Int,val start:Int,val end:Int) {
  init { require(start>=0&&end>start) }
 }

 interface Session:AutoCloseable {
  fun process(samples:FloatArray):JSONArray
 }

 data class ContextResult(val origin:Int,val samples:Int,val windows:List<Window>,val segments:JSONArray?,val failure:String?)
 data class Result(val verified:Set<Int>,val reused:Boolean,val deduplicated:Boolean,val contexts:List<ContextResult>,
                   val initializations:Int,val processes:Int,val contextSamples:Long,val closeFailures:Int,
                   val initializationNanos:Long,val copyNanos:Long,val processNanos:Long,val validationNanos:Long,
                   val elapsedNanos:Long) {
  fun diagnostics()=JSONObject().put("reused_session",reused).put("deduplicated_exact_contexts",deduplicated)
   .put("session_initialization_attempts",initializations).put("native_context_calls",processes)
   .put("logical_context_checks",contexts.sumOf{it.windows.size})
   .put("exact_context_cache_hits",contexts.sumOf{if(it.segments==null)0 else it.windows.size-1})
   .put("context_audio_samples",contextSamples).put("context_audio_seconds",contextSamples.toDouble()/RATE)
   .put("context_errors",contexts.count{it.failure!=null}).put("close_failures",closeFailures)
   .put("initialization_ms",initializationNanos/1e6).put("pcm_copy_ms",copyNanos/1e6)
   .put("native_process_ms",processNanos/1e6).put("validation_ms",validationNanos/1e6)
   .put("elapsed_ms",elapsedNanos/1e6).put("contexts",JSONArray(contexts.map{context->
    JSONObject().put("origin_sample",context.origin).put("samples",context.samples)
     .put("segments",context.segments?:JSONObject.NULL).put("error",context.failure?:JSONObject.NULL)
     .put("queries",JSONArray(context.windows.map{window->
      JSONObject().put("index",window.index).put("start_sample",window.start).put("end_sample",window.end)
       .put("verified",window.index in verified)
     }))
   }))
 }

 fun centeredOrigin(window:Window,samples:Int):Int {
  val size=minOf(samples,CONTEXT_SAMPLES)
  return (window.start+(window.end-window.start)/2-size/2).coerceIn(0,samples-size)
 }

 /** A failed context cannot confirm any of its queries. Other contexts may use a new native session. */
 fun check(samples:FloatArray,windows:List<Window>,reuse:Boolean,deduplicateContexts:Boolean,
           active:()->Unit,open:()->Session):Result {
  require(windows.all{it.end<=samples.size}&&windows.map{it.index}.toSet().size==windows.size)
  val started=System.nanoTime()
  val size=minOf(samples.size,CONTEXT_SAMPLES)
  val groups=if(deduplicateContexts)windows.groupBy{centeredOrigin(it,samples.size)}.map{it.key to it.value}
   else windows.map{centeredOrigin(it,samples.size) to listOf(it)}
  val verified=linkedSetOf<Int>()
  val contexts=mutableListOf<ContextResult>()
  var session:Session?=null
  var initializations=0
  var processes=0
  var contextSamples=0L
  var closeFailures=0
  var initializationNanos=0L
  var copyNanos=0L
  var processNanos=0L
  var validationNanos=0L

  fun release(){
   val current=session?:return
   session=null
   try{current.close()}catch(_:Exception){closeFailures++}
  }

  try{
   for((origin,group) in groups){
    active()
    try{
     val worker=session?:run{
      val t0=System.nanoTime()
      initializations++
      try{open().also{session=it}}finally{initializationNanos+=System.nanoTime()-t0}
     }
     active()
     val copying=System.nanoTime()
     val pcm=samples.copyOfRange(origin,origin+size)
     copyNanos+=System.nanoTime()-copying
     val processing=System.nanoTime()
     processes++
     contextSamples+=size
     val segments=try{worker.process(pcm)}finally{processNanos+=System.nanoTime()-processing}
     active()
     val validating=System.nanoTime()
     val matches=try{group.filter{window->singleTrackThroughout(segments,window.start-origin,window.end-origin)}}
      finally{validationNanos+=System.nanoTime()-validating}
     verified.addAll(matches.map{it.index})
     contexts.add(ContextResult(origin,size,group,segments,null))
    }catch(e:InterruptedException){throw e}
    catch(e:CancellationException){throw e}
    catch(e:Exception){
     active()
     contexts.add(ContextResult(origin,size,group,null,e.javaClass.simpleName))
     release()
    }finally{if(!reuse)release()}
   }
  }finally{release()}
  return Result(verified,reuse,deduplicateContexts,contexts,initializations,processes,contextSamples,closeFailures,
   initializationNanos,copyNanos,processNanos,validationNanos,System.nanoTime()-started)
 }

 /** Continue scanning after coverage reaches the end to catch a second intersecting speaker. */
 fun singleTrackThroughout(segments:JSONArray,start:Int,end:Int):Boolean {
  var track:Int?=null
  var covered=start
  for(i in 0 until segments.length()){
   val span=segments.getJSONObject(i)
   val left=maxOf(start,ceil(span.getDouble("start_seconds")*RATE).toInt())
   val right=minOf(end,floor(span.getDouble("end_seconds")*RATE).toInt())
   if(right<=left)continue
   val id=span.getInt("speaker_id")
   if(left>covered||(track!=null&&id!=track))return false
   track=id
   covered=maxOf(covered,right)
  }
  return covered==end
 }
}
