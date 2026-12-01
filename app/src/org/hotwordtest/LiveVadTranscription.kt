package org.hotwordtest

import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineStream

/** A UI-only hypothesis can reuse its exact source prefix when VAD commits the same segment. */
internal class LiveVadTranscription(
 private val recognizer:OnlineRecognizer,
 private val hotwords:String,
 private val showPreview:(String)->Unit
):AutoCloseable {
 companion object {
  private const val CHUNK=800
  private const val PREVIEW_CHUNKS=4
 }
 private data class Pending(val stream:OnlineStream,val start:Long,var end:Long)
 private val frame=FloatArray(CHUNK)
 private val tail=FloatArray(VadFilePipeline.TAIL_SAMPLES)
 private var pending:Pending?=null
 private var previewText=""

 private fun publish(text:String) {
  if(text==previewText)return
  previewText=text
  showPreview(text)
 }

 fun preview(prefix:VadLiveSegmenter.PreviewPrefix?,read:(Long,FloatArray)->Unit) {
  if(prefix==null){close();return}
  if(pending?.start!=prefix.start)close()
  if(prefix.end-prefix.start<CHUNK)return
  val work=pending?:Pending(recognizer.createStream(hotwords),prefix.start,prefix.start).also{pending=it}
  if(prefix.end-work.end<CHUNK)return
  var decoded=false
  repeat(PREVIEW_CHUNKS){
   if(prefix.end-work.end>=CHUNK){
    read(work.end,frame)
    work.stream.acceptWaveform(frame,VadLiveSegmenter.SAMPLE_RATE)
    work.end+=CHUNK
    while(recognizer.isReady(work.stream)){
     recognizer.decode(work.stream)
     decoded=true
    }
   }
  }
  if(decoded)publish(recognizer.getResult(work.stream).text)
 }

 fun hidePreview()=publish("")

 fun finish(segment:VadLiveSegmenter.Segment):String {
  hidePreview()
  val work=pending
  pending=null
  val reuse=work?.takeIf{it.start==segment.startSample&&it.end<=segment.endSample}
  if(reuse==null)work?.stream?.release()
  val stream=reuse?.stream?:recognizer.createStream(hotwords)
  try{
   var offset=reuse?.let{(it.end-it.start).toInt()}?:0
   while(offset<segment.samples.size){
    val next=minOf(offset+CHUNK,segment.samples.size)
    val samples=if(next-offset==CHUNK)frame.also{segment.samples.copyInto(it,0,offset,next)}
     else segment.samples.copyOfRange(offset,next)
    stream.acceptWaveform(samples,VadLiveSegmenter.SAMPLE_RATE)
    offset=next
    while(recognizer.isReady(stream))recognizer.decode(stream)
   }
   stream.acceptWaveform(tail,VadLiveSegmenter.SAMPLE_RATE)
   stream.inputFinished()
   while(recognizer.isReady(stream))recognizer.decode(stream)
   return recognizer.getResult(stream).text
  }finally{stream.release()}
 }

 override fun close(){
  try{pending?.stream?.release()}finally{pending=null;hidePreview()}
 }
}
