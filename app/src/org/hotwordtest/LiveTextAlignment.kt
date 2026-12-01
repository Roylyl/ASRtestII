package org.hotwordtest

/** Places boundaries on the primary transcript only when the split decoding preserves its content. */
internal object LiveTextAlignment {
 private fun isPresentation(c:Char):Boolean = c.isWhitespace() || c in "，。！？；：、,.!?;:"

 fun preserve(primary:String,split:List<String>):List<String>? {
  if(split.isEmpty())return null
  if(split.size==1)return listOf(primary)
  val primaryIndices=primary.indices.filterNot{isPresentation(primary[it])}
  if(primaryIndices.isEmpty())return null
  val counts=split.map{row->row.count{!isPresentation(it)}}
  if(split.joinToString("").filterNot(::isPresentation)!=primary.filterNot(::isPresentation))return null

  val last=counts.indexOfLast{it>0}
  var sourceStart=0
  var consumed=0
  return counts.mapIndexed{index,count->
   if(count==0)"" else {
    consumed+=count
    val sourceEnd=if(index==last)primary.length else primaryIndices[consumed]
    primary.substring(sourceStart,sourceEnd).also{sourceStart=sourceEnd}
   }
  }
 }
}
