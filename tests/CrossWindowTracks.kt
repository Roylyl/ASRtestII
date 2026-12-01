package org.hotwordtest

/** Geometry for the offline cross-window replay. IDs are only comparable within a single view. */
internal object CrossWindowTracks {
 data class Span(val start:Int,val end:Int) {
  val length get()=end-start
  fun overlaps(other:Span)=start<other.end&&other.start<end
  fun contains(other:Span)=start<=other.start&&end>=other.end
  fun intersect(other:Span)=Span(maxOf(start,other.start),minOf(end,other.end)).takeIf{it.length>0}
 }
 data class Track(val window:Span,val id:String,val activity:List<Span>)

 fun union(spans:Iterable<Span>):List<Span> {
  val result=mutableListOf<Span>()
  for(span in spans.sortedBy{it.start}){
   val last=result.lastOrNull()
   if(last!=null&&span.start<=last.end)result[result.lastIndex]=Span(last.start,maxOf(last.end,span.end))
   else result.add(span)
  }
  return result
 }

 fun covers(activity:List<Span>,target:Span)=activity.any{it.contains(target)}

 // For each original window, require a mutually unique correspondence. The same shifted
 // track can connect two different original windows, never two tracks in one window.
 fun connect(original:List<Track>,shifted:List<Track>):Map<Track,Track> {
  data class Pairing(val left:Track,val right:Track,val iou:Double,val eligible:Boolean)
  fun visible(track:Track,shared:Span)=track.activity.mapNotNull{it.intersect(shared)}
  val output=linkedMapOf<Track,Track>()
  for((window,tracks) in original.groupBy{it.window}){
   val pairs=tracks.flatMap{left->shifted.mapNotNull{right->
    val shared=window.intersect(right.window)?:return@mapNotNull null
    val a=visible(left,shared);val b=visible(right,shared)
    val countA=a.sumOf{it.length};val countB=b.sumOf{it.length}
    val sharedSpeech=a.sumOf{x->b.sumOf{y->x.intersect(y)?.length?:0}}
    if(sharedSpeech==0)return@mapNotNull null
    val iou=sharedSpeech.toDouble()/(countA+countB-sharedSpeech)
    Pairing(left,right,iou,sharedSpeech>=5600&&iou>=0.70&&
     sharedSpeech>=0.75*countA&&sharedSpeech>=0.75*countB)
   }}
   for(pair in pairs.filter{it.eligible}){
    val rival=pairs.filter{it!=pair&&(it.left==pair.left||it.right==pair.right)}.maxOfOrNull{it.iou}?:0.0
    if(pair.iou-rival>=0.15)output[pair.left]=pair.right
   }
  }
  return output
 }
}
