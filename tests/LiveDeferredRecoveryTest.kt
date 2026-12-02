package org.hotwordtest

import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files

object LiveDeferredRecoveryTest {
 @JvmStatic fun main(args:Array<String>){
  val root=Files.createTempDirectory("live-deferred-test").toFile()
  val cache=File(root,"private-cache")
  try{
   val block=FloatArray(8){(it-4)/32768f}
   val second=FloatArray(8){(it+500)/32768f}
   val first=LiveDeferredRecovery.Segment(0,1,8,1,7,0,10," 开始 🌙\t ")
   val next=LiveDeferredRecovery.Segment(1,9,16,9,15,6,20,"已提交的第二段")
   val capture=checkNotNull(LiveDeferredRecovery.begin(cache,"source-a","{}",maxSamples=16))
   capture.use{
    check(LiveDeferredRecovery.begin(cache,"source-b","{}")==null)
    check(!LiveDeferredRecovery.discard(cache))
    check(capture.offerPcm(0,block))
    check(capture.offerPcm(8,second))
    check(!capture.offerPcm(16,block))
    check(!capture.offerPcm(16,second))
    check(capture.append(first))
    check(capture.setStage(first.index,LiveDeferredRecovery.Stage.QUEUED))
    check(capture.setStage(first.index,LiveDeferredRecovery.Stage.ANALYZED_NOT_APPLIED))
    check(capture.append(next))
    check(capture.setStage(next.index,LiveDeferredRecovery.Stage.DEFERRED_BEFORE_OBSERVE))
    check(!capture.finishAudio())
    check(!LiveDeferredRecovery.discard(cache))
   }
   val restored=checkNotNull(LiveDeferredRecovery.read(cache))
   check(restored.source=="source-a"&&restored.config=="{}"&&restored.durableSamples==16L&&!restored.audioComplete)
   check(restored.entries==listOf(
    LiveDeferredRecovery.Entry(first,LiveDeferredRecovery.Stage.ANALYZED_NOT_APPLIED),
    LiveDeferredRecovery.Entry(next,LiveDeferredRecovery.Stage.DEFERRED_BEFORE_OBSERVE)))
   check(checkNotNull(LiveDeferredRecovery.readContext(cache,restored,first)).contentEquals((block+second).copyOfRange(0,10)))
   check(LiveDeferredRecovery.readContext(cache,restored,next)==null)
   // Bytes written after the last persisted PCM watermark and a torn event are never trusted.
   RandomAccessFile(File(cache,"audio.pcm"),"rw").use{it.seek(it.length());it.write(ByteArray(16))}
   RandomAccessFile(File(cache,"segments"),"rw").use{it.seek(it.length());it.writeInt(0x4c445332);it.writeInt(0)}
   val afterTear=checkNotNull(LiveDeferredRecovery.read(cache))
   check(afterTear==restored&&LiveDeferredRecovery.readContext(cache,afterTear,next)==null)
   check(LiveDeferredRecovery.discard(cache))
   check(!cache.exists())

   val gap=checkNotNull(LiveDeferredRecovery.begin(cache,"gap","{}"))
   gap.use{
    check(gap.offerPcm(0,block))
    check(!gap.offerPcm(10,block))
    check(!gap.offerPcm(8,block))
    check(!gap.finishAudio())
   }
   check(LiveDeferredRecovery.read(cache)?.durableSamples==8L)
   check(LiveDeferredRecovery.discard(cache))

   val complete=checkNotNull(LiveDeferredRecovery.begin(cache,"ok","{}"))
   complete.use{
    check(complete.offerPcm(0,block))
    check(complete.finishAudio())
    check(!complete.offerPcm(8,second))
   }
   check(LiveDeferredRecovery.read(cache)?.audioComplete==true)
   check(LiveDeferredRecovery.discard(cache))
   println("LiveDeferredRecoveryTest passed")
  }finally{
   LiveDeferredRecovery.discard(cache)
   root.delete()
  }
 }
}
