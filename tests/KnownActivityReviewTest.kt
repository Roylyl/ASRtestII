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
 fun compare(reuse:Boolean,deduplicate:Boolean,reverse:Boolean=false):KnownActivityReview.Result {
  var opened=0
  var closed=0
  val origins=mutableListOf<Int>()
  val ordered=if(reverse)queries.reversed() else queries
  val result=KnownActivityReview.check(samples,ordered,reuse,deduplicate,{}){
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
  check(opened==(if(reuse)1 else origins.size)&&opened==closed)
  val forwardOrigins=if(deduplicate)listOf(0,88000,480000) else listOf(0,0,88000,480000)
  check(origins==(if(reverse)forwardOrigins.reversed() else forwardOrigins))
  check(result.verified==setOf(0,1,3))
  check(result.contextSamples==480000L*origins.size)
  return result
 }
 val fresh=compare(false,false)
 val reused=compare(true,false)
 val deduplicated=compare(false,true)
 val combined=compare(true,true)
 fun tracks(result:KnownActivityReview.Result)=result.contexts.flatMap{ctx->
  ctx.windows.map{it.index to (ctx.origin to ctx.segments.toString())}
 }.toMap()
 check(listOf(reused,deduplicated,combined,compare(true,true,reverse=true)).all{tracks(fresh)==tracks(it)})
 check(reused.diagnostics().getInt("exact_context_cache_hits")==0)
 check(combined.diagnostics().getInt("exact_context_cache_hits")==1)

 var opened=0
 var closed=0
 val rebuilt=KnownActivityReview.check(samples,queries,true,true,{}){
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

 var attempts=0
 var initializationRecoveryClosed=0
 val initializationRecovery=KnownActivityReview.check(samples,queries,true,false,{}){
  check(attempts++>0){"failed initialization"}
  object:KnownActivityReview.Session {
   override fun process(samples:FloatArray)=JSONArray().put(segment(0.0,30.0,3))
   override fun close(){initializationRecoveryClosed++}
  }
 }
 check(initializationRecovery.verified==setOf(1,2,3)&&initializationRecoveryClosed==1)
 check(initializationRecovery.initializations==2&&initializationRecovery.processes==3)
 check(initializationRecovery.contexts.first().failure=="IllegalStateException")

 var interrupted=false
 var cancelledSessionClosed=false
 val cancelled=runCatching{
  KnownActivityReview.check(samples,queries,true,false,{if(interrupted)throw InterruptedException()}){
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
