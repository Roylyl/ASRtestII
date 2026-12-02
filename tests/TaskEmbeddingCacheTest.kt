package org.hotwordtest

fun main(){
 val cache=TaskEmbeddingCache("1".repeat(64),sampleBudget=4,entryLimit=2)
 var calls=0
 fun request(view:String,start:Long,analyzer:Boolean,samples:FloatArray):TaskEmbeddingCache.Lookup =
  cache.feature(view,start,start+samples.size,analyzer,samples){audio->
   calls++
   floatArrayOf(audio.sum())
  }
 val pcm=floatArrayOf(0.1f,0.2f)
 val view="same-file:LEGACY"
 val first=request(view,0,true,pcm)
 check(!first.reused&&calls==1)
 first.vector!![0]=99f
 check(request(view,0,true,pcm).let{it.reused&&it.vector!!.contentEquals(floatArrayOf(pcm.sum()))})
 check(!request(view,0,false,pcm).reused)
 check(!request("same-file:ANTI_ALIAS",0,true,pcm).reused)
 check(!request(view,0,true,pcm).reused)
 check(!request(view,0,true,floatArrayOf(0.1f,0.3f)).reused)
 check(!request(view,5,true,pcm).reused)
 check(!request(view,5,true,floatArrayOf(0.1f,-0.2f)).reused)
 val oversized=FloatArray(5){0.1f}
 check(!request(view,100,true,oversized).reused&&!request(view,100,true,oversized).reused)
 cache.clear()
 check(!request(view,5,true,floatArrayOf(0.1f,-0.2f)).reused)
 println("TaskEmbeddingCacheTest PASS")
}
