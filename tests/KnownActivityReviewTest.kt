package org.hotwordtest

import org.json.JSONArray
import org.json.JSONObject

private fun segment(start:Double,end:Double,speaker:Int)=JSONObject().put("start_seconds",start)
 .put("end_seconds",end).put("speaker_id",speaker)

fun main(){
 val samples=FloatArray(60*16000){it.toFloat()}
 val queries=listOf(
  KnownActivityReview.Window(0,16000,32000),
  KnownActivityReview.Window(1,128000,144000),
  KnownActivityReview.Window(2,320000,336000),
  KnownActivityReview.Window(3,880000,896000)
 )
 fun compare(reuse:Boolean):KnownActivityReview.Result {
  var opened=0
  var closed=0
  val origins=mutableListOf<Int>()
  val result=KnownActivityReview.check(samples,queries,reuse,{}){
   opened++
   object:KnownActivityReview.Session {
    override fun process(samples:FloatArray):JSONArray {
     check(samples.size==480000&&samples.last()==samples.first()+479999)
     origins.add(samples.first().toInt())
     return JSONArray().put(segment(0.0,30.0,3)).apply{
      if(samples.first()==88000f)put(segment(14.8,15.2,4))
     }
    }
    override fun close(){closed++}
   }
  }
  check(opened==(if(reuse)1 else 4)&&opened==closed)
  check(origins==(if(reuse)listOf(0,88000,480000) else listOf(0,0,88000,480000)))
  check(result.verified==setOf(0,1,3))
  check(result.contextSamples==480000L*origins.size)
  return result
 }
 val fresh=compare(false)
 val reused=compare(true)
 fun tracks(result:KnownActivityReview.Result)=result.contexts.flatMap{ctx->
  ctx.windows.map{it.index to (ctx.origin to ctx.segments.toString())}
 }.toMap()
 check(tracks(fresh)==tracks(reused))
 check(reused.diagnostics().getInt("exact_context_cache_hits")==1)

 var opened=0
 var closed=0
 val rebuilt=KnownActivityReview.check(samples,queries,true,{}){
  val failing=opened++==0
  object:KnownActivityReview.Session {
   override fun process(samples:FloatArray):JSONArray {
    if(failing)throw IllegalStateException("failed model")
    return JSONArray().put(segment(0.0,30.0,3))
   }
   override fun close(){closed++}
  }
 }
 check(rebuilt.verified==setOf(2,3)&&opened==2&&closed==2)
 check(rebuilt.contexts.first().failure=="IllegalStateException")
 check(rebuilt.diagnostics().getInt("exact_context_cache_hits")==0)

 var interrupted=false
 var cancelledSessionClosed=false
 val cancelled=runCatching{
  KnownActivityReview.check(samples,queries,true,{if(interrupted)throw InterruptedException()}){
   object:KnownActivityReview.Session {
    override fun process(samples:FloatArray):JSONArray {
     interrupted=true
     return JSONArray().put(segment(0.0,30.0,3))
    }
    override fun close(){cancelledSessionClosed=true}
   }
  }
 }
 check(cancelled.exceptionOrNull() is InterruptedException&&cancelledSessionClosed)
 println("KnownActivityReviewTest passed")
}
