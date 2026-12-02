package org.hotwordtest

import android.content.res.AssetManager
import com.k2fsa.sherpa.onnx.Vad

/** A quality detector is reused only within the owning task and inference thread. */
internal class QualityVadSession(private val assets:AssetManager):AutoCloseable {
 private var detector:Vad?=null
 private var owner:Thread?=null
 private var closed=false

 data class ReportedSpan(val start:Int,val length:Int,val emittedByFlush:Boolean)
 data class Span(val start:Int,val end:Int)
 data class Measurement(
  val inputSamples:Int,val paddedSamples:Int,val inputFrames:Int,val modelSignature:String,
  val resetAndCleared:Boolean,val legacySamples:Int,val emittedSpans:List<ReportedSpan>,val clippedSpans:List<Span>
 ) {
  val unionSpeechSamples:Int get()=clippedSpans.sumOf{it.end-it.start}
  val speechFraction:Double get()=if(inputSamples==0)0.0 else unionSpeechSamples.toDouble()/inputSamples
 }

 @Synchronized fun speechSamples(samples:FloatArray,checkActive:()->Unit):Int = measure(samples,checkActive)

 /** Records emitted intervals independently of the legacy quality decision. */
 @Synchronized fun inspect(samples:FloatArray,fresh:Boolean=false,checkActive:()->Unit):Measurement {
  val emitted=mutableListOf<ReportedSpan>()
  var reset=false
  var signature=""
  val legacy=measure(samples,checkActive,fresh,emitted){vad,reused->
   reset=reused
   val config=vad.config
   val model=config.sileroVadModelConfig
   signature=listOf(model.model,config.sampleRate,model.windowSize,model.threshold,
    model.minSpeechDuration,model.minSilenceDuration,model.maxSpeechDuration,config.provider,config.numThreads).joinToString("/")
  }
  val window=VadModelFactory.windowSize(VadModelFactory.SILERO)
  val padding=(window-samples.size%window)%window
  val frames=samples.size/window+if(padding==0)0 else 1
  return Measurement(samples.size,padding,frames,signature,reset,legacy,emitted.toList(),clippedUnion(emitted,samples.size))
 }

 private fun measure(samples:FloatArray,checkActive:()->Unit,forceFresh:Boolean=false,
                     emitted:MutableList<ReportedSpan>?=null,onDetector:((Vad,Boolean)->Unit)?=null):Int {
  check(!closed){"质检VAD已经关闭"}
  checkActive()
  val thread=Thread.currentThread()
  if(owner!=thread)releaseDetector()
  val fresh=forceFresh||AndroidFileProbeEvidence.current()?.freshQualityVad==true
  if(fresh)releaseDetector()
  val reused=detector
  val vad=reused?:VadModelFactory.create(assets,VadModelFactory.SILERO).also{
   detector=it;owner=thread;AndroidFileProbeEvidence.count("quality_vad_loads")
  }
  try{
   if(reused!=null){
    vad.reset()
    vad.clear()
   }
   var count=0
   onDetector?.invoke(vad,reused!=null)
   fun drain(flushed:Boolean=false){
    while(!vad.empty()){
     val segment=vad.front()
     val length=segment.samples.size
     count+=length
     emitted?.add(ReportedSpan(segment.start,length,flushed))
     vad.pop()
    }
   }
   val window=VadModelFactory.windowSize(VadModelFactory.SILERO)
   var pos=0
   while(pos<samples.size){
    checkActive()
    val n=minOf(window,samples.size-pos)
    val frame=FloatArray(window)
    samples.copyInto(frame,0,pos,pos+n)
    vad.acceptWaveform(frame)
    pos+=n
    drain()
   }
   checkActive()
   vad.flush()
   drain(true)
   checkActive()
   AndroidFileProbeEvidence.count("quality_vad_checks")
   if(fresh)releaseDetector()
   return count
  }catch(failure:Throwable){
   try{releaseDetector()}catch(cleanup:Throwable){failure.addSuppressed(cleanup)}
   throw failure
  }
 }

 private fun releaseDetector(){
  val current=detector
  detector=null
  owner=null
  current?.release()
 }

 @Synchronized override fun close(){
  if(closed)return
  closed=true
  releaseDetector()
 }

 companion object {
  private val threadSession=ThreadLocal<QualityVadSession>()

  internal fun clippedUnion(reported:List<ReportedSpan>,inputSamples:Int):List<Span> {
   require(inputSamples>=0)
   val clipped=reported.mapNotNull{row->
    if(row.length<=0)return@mapNotNull null
    val start=row.start.coerceIn(0,inputSamples)
    val end=(row.start.toLong()+row.length).coerceIn(0,inputSamples.toLong()).toInt()
    if(end<=start)null else Span(start,end)
   }.sortedBy{it.start}
   val merged=mutableListOf<Span>()
   for(span in clipped){
    val previous=merged.lastOrNull()
    if(previous==null||span.start>previous.end)merged.add(span)
    else if(span.end>previous.end)merged[merged.lastIndex]=Span(previous.start,span.end)
   }
   return merged
  }

  fun onThisThread(assets:AssetManager):QualityVadSession?=threadSession.get()?.takeIf{it.assets===assets}

  fun <T> withThreadSession(assets:AssetManager,work:()->T):T {
   val previous=threadSession.get()
   if(previous?.assets===assets)return work()
   return QualityVadSession(assets).use{session->
    threadSession.set(session)
    try{work()}finally{
     if(previous==null)threadSession.remove() else threadSession.set(previous)
    }
   }
  }
 }
}
