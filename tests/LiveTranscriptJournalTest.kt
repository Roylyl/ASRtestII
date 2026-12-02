package org.hotwordtest

import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files

private val first=LiveTranscriptJournal.Segment(0,320,16800," 开始，ID:42 🙂 ")
private val blank=LiveTranscriptJournal.Segment(1,16950,20480,"")
private val third=LiveTranscriptJournal.Segment(2,23000,35200,"第三段\n换行")
private const val source="live:test"
private const val config="{\"sample_rate\":16000,\"speaker_turns\":true}"

fun main(args:Array<String>){
 if(args.isNotEmpty()){
  val checkpoint=File(args.single())
  val writer=LiveTranscriptJournal.begin(checkpoint,source,config)
  check(writer.append(first))
  check(writer.append(blank))
  // Stop without invoking shutdown hooks after only part of the next record arrives.
  RandomAccessFile(checkpoint,"rw").use{file->
   file.seek(file.length())
   file.writeInt(third.index)
   file.writeLong(third.startSample)
   file.writeLong(third.endSample)
   file.writeInt(24)
   file.write("不完整".toByteArray(Charsets.UTF_8))
   file.fd.sync()
  }
  Runtime.getRuntime().halt(0)
 }
 val directory=Files.createTempDirectory("live-transcript-journal").toFile()
 try{
  val checkpoint=File(directory,"live.checkpoint")
  val java=File(System.getProperty("java.home"),"bin/java").path
  val crash=ProcessBuilder(java,"-cp",System.getProperty("java.class.path"),
   "org.hotwordtest.LiveTranscriptJournalTestKt",checkpoint.path).inheritIO().start()
  check(crash.waitFor()==0)
  val interrupted=checkNotNull(LiveTranscriptJournal.recover(checkpoint))
  check(interrupted.source==source&&interrupted.config==config)
  check(interrupted.segments==listOf(first,blank))

  LiveTranscriptJournal.begin(checkpoint,"live:blank-only",config).use{silent->
   check(silent.append(first.copy(text=" \t")))
   check(silent.append(blank))
   check(!silent.discard())
  }
  check(LiveTranscriptJournal.recover(checkpoint)==interrupted)
  LiveTranscriptJournal.begin(checkpoint,"live:leading-blanks",config).use{withSpeech->
   check(withSpeech.append(first.copy(text="")))
   check(withSpeech.append(blank))
   check(LiveTranscriptJournal.recover(checkpoint)==interrupted)
   check(withSpeech.append(third))
   val fourth=LiveTranscriptJournal.Segment(3,35300,42400,"第四段")
   check(withSpeech.append(fourth))
   check(LiveTranscriptJournal.recover(checkpoint)?.let{
    it.source=="live:leading-blanks"&&it.segments==listOf(third,fourth)
   }==true)
  }

  val old=LiveTranscriptJournal.begin(checkpoint,"live:old",config)
  check(LiveTranscriptJournal.recover(checkpoint)?.source=="live:leading-blanks")
  check(old.append(first))
  check(runCatching{old.append(first)}.isFailure)
  check(runCatching{old.append(blank.copy(startSample=first.endSample-1))}.isFailure)
  check(old.append(blank))
  val newer=LiveTranscriptJournal.begin(checkpoint,"live:new",config)
  check(!old.append(third)&&!old.discard())
  check(!newer.discard()) // A new task with no results cannot delete its predecessor.
  check(LiveTranscriptJournal.recover(checkpoint)?.source=="live:old")
  check(newer.append(first.copy(text="新任务")))
  try{
   RandomAccessFile(checkpoint,"rw").use{file->
    file.seek(file.length())
    file.writeInt(99)
    file.writeLong(17000)
    file.writeLong(20000)
    file.writeInt(1)
    file.writeByte(88)
    file.writeInt(0)
   }
   check(LiveTranscriptJournal.recover(checkpoint)?.segments?.single()?.text=="新任务")
   check(newer.append(blank))
   check(newer.append(third))
   check(LiveTranscriptJournal.recover(checkpoint)?.segments?.last()==third)
   check(newer.discard()&&LiveTranscriptJournal.recover(checkpoint)==null)
  }finally{old.close();newer.close()}
 }finally{directory.deleteRecursively()}
 println("PASS live transcript checkpoint and recovery")
}
