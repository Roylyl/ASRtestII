package org.hotwordtest

import android.content.res.AssetManager
import com.k2fsa.sherpa.onnx.Vad

/** A quality detector is reused only within the owning task and inference thread. */
internal class QualityVadSession(private val assets:AssetManager):AutoCloseable {
 private var detector:Vad?=null
 private var owner:Thread?=null
 private var closed=false

 @Synchronized fun speechSamples(samples:FloatArray,checkActive:()->Unit):Int {
  check(!closed){"质检VAD已经关闭"}
  checkActive()
  val thread=Thread.currentThread()
  if(owner!=thread)releaseDetector()
  val fresh=AndroidFileProbeEvidence.current()?.freshQualityVad==true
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
   fun drain(){while(!vad.empty()){count+=vad.front().samples.size;vad.pop()}}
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
   vad.flush()
   drain()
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
