package org.hotwordtest

/** Reuse features only after matching the actual PCM. A hit grants no identity or support. */
internal class TaskEmbeddingCache(
 private val modelSha256:String,
 private val sampleBudget:Int=320_000,
 private val entryLimit:Int=64
) {
 private data class Key(
  val modelSha256:String,val pcmView:String,val start:Long,val end:Long,val fromAnalyzer:Boolean
 )
 private data class Entry(val pcm:FloatArray,val vector:FloatArray)
 data class Lookup(val vector:FloatArray?,val reused:Boolean)

 private val entries=LinkedHashMap<Key,Entry>(16,0.75f,true)
 private var storedSamples=0
 init {
  require(modelSha256.length==64&&modelSha256.all{it in "0123456789abcdef"}&&sampleBudget>0&&entryLimit>0)
 }

 fun feature(pcmView:String,start:Long,end:Long,fromAnalyzer:Boolean,samples:FloatArray,
             infer:(FloatArray)->FloatArray?):Lookup {
  require(pcmView.isNotBlank()&&start>=0&&end>start&&end-start==samples.size.toLong())
  val key=Key(modelSha256,pcmView,start,end,fromAnalyzer)
  val previous=entries[key]
  if(previous!=null&&previous.pcm.contentEquals(samples))return Lookup(previous.vector.copyOf(),true)
  val vector=infer(samples)?:return Lookup(null,false)
  if(samples.size>sampleBudget)return Lookup(vector,false)
  entries.remove(key)?.let{storedSamples-=it.pcm.size}
  while(entries.size>=entryLimit||storedSamples>sampleBudget-samples.size){
   val oldest=entries.entries.iterator()
   storedSamples-=oldest.next().value.pcm.size
   oldest.remove()
  }
  entries[key]=Entry(samples.copyOf(),vector.copyOf())
  storedSamples+=samples.size
  return Lookup(vector,false)
 }

 fun clear(){entries.clear();storedSamples=0}
}
