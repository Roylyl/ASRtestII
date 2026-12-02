package org.hotwordtest

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import org.json.JSONArray

/** A single, explicitly requested private recovery cache. PCM is never duplicated per context. */
internal class LiveDeferredRecovery private constructor(
 private val dir:File,private val writer:ThreadWriter
):AutoCloseable {
 enum class Stage{
  CAPTURED, QUEUED, DEFERRED_BEFORE_OBSERVE, ANALYZED_NOT_APPLIED, ALIGNMENT_FAILED, RESOLVED, FAILED
 }
 data class Segment(val index:Int,val start:Long,val end:Long,val vadStart:Long,val vadEnd:Long,
                    val contextStart:Long,val contextEnd:Long,val text:String)
 data class Entry(val segment:Segment,val stage:Stage)
 data class Snapshot(val source:String,val config:String,val durableSamples:Long,val entries:List<Entry>,val audioComplete:Boolean,
                     val attributions:Map<Int,String> = emptyMap()){
  fun hasContext(segment:Segment)=segment.contextStart>=0&&segment.contextEnd<=durableSamples
 }

 private var textFailed=false
 private var closed=false
 @Synchronized fun offerPcm(start:Long,samples:FloatArray)=writer.offer(start,samples)

 @Synchronized fun append(segment:Segment):Boolean{
  if(textFailed)return false
  val valid=validSegment(segment)
  check(valid){"录音补算片段范围无效"}
  val text=segment.text.toByteArray(Charsets.UTF_8)
  if(text.size>MAX_TEXT_BYTES){textFailed=true;return false}
  return appendEvent(60L+text.size){file->
   file.writeInt(SEGMENT)
   file.writeInt(segment.index)
   file.writeLong(segment.start);file.writeLong(segment.end)
   file.writeLong(segment.vadStart);file.writeLong(segment.vadEnd)
   file.writeLong(segment.contextStart);file.writeLong(segment.contextEnd)
   file.writeInt(text.size);file.write(text)
  }
 }

 @Synchronized fun setStage(index:Int,stage:Stage):Boolean=appendEvent(12L){file->
  file.writeInt(STAGE);file.writeInt(index);file.writeInt(stage.ordinal)
 }

 /** The original text commit and this attribution update have separate crash-safe records. */
 @Synchronized fun saveAttributions(index:Int,rows:JSONArray):Boolean {
  val bytes=rows.toString().toByteArray(Charsets.UTF_8)
  if(bytes.size>MAX_ATTRIBUTION_BYTES)return false
  return appendEvent(12L+bytes.size){file->
   file.writeInt(ATTRIBUTION);file.writeInt(index);file.writeInt(bytes.size);file.write(bytes)
  }
 }

 private fun appendEvent(bytes:Long,write:(RandomAccessFile)->Unit):Boolean{
  if(closed||textFailed)return false
  return try{
   RandomAccessFile(File(dir,STATES),"rw").use{file->
    check(file.length()+bytes+4<=MAX_STATE_BYTES){"录音补算任务记录已满"}
    file.seek(file.length());write(file);file.writeInt(COMMITTED);file.fd.sync()
   }
   true
  }catch(_:Exception){textFailed=true;false}
 }

 fun finishAudio()=writer.finish()
 fun snapshot()=read(dir)
 override fun close(){
  synchronized(this){if(closed)return;closed=true}
  finishAudio()
  synchronized(lock){owners.remove(dir)}
 }

 private class ThreadWriter(private val dir:File,private val limit:Long,queueBlocks:Int){
  private val queue=ArrayBlockingQueue<FloatArray>(queueBlocks)
  private var accepted=0L
  @Volatile private var closed=false
  @Volatile private var incomplete=false
  private val thread=Thread({run()},"live-recovery-pcm").apply{isDaemon=true;start()}

  @Synchronized fun offer(start:Long,samples:FloatArray):Boolean{
   if(closed||incomplete)return false
   if(samples.isEmpty()||samples.size>MAX_BLOCK_SAMPLES||start!=accepted||samples.size>limit-accepted||
    !queue.offer(samples)){
    incomplete=true
    return false
   }
   accepted+=samples.size
   return true
  }

  fun finish():Boolean{
   synchronized(this){closed=true}
   // Microphone and primary VAD have already stopped. Keep a durable prefix on cancellation.
   return try{thread.join(3000);!thread.isAlive&&!incomplete}
   catch(_:InterruptedException){Thread.currentThread().interrupt();false}
  }

  private fun run(){
   try{
    RandomAccessFile(File(dir,AUDIO),"rw").use{file->
     val bytes=ByteArray(MAX_BLOCK_SAMPLES*2)
     var written=0L
     var published=0L
     while(!closed||queue.isNotEmpty()){
      val samples=queue.poll(80,TimeUnit.MILLISECONDS)?:continue
      for(i in samples.indices){
       val sample=(samples[i]*32768f).toInt().coerceIn(-32768,32767)
       bytes[2*i]=sample.toByte()
       bytes[2*i+1]=(sample shr 8).toByte()
      }
      file.write(bytes,0,2*samples.size)
      written+=samples.size
      if(written-published>=32000){
       publish(file,written,false)
       published=written
      }
     }
     publish(file,written,!incomplete)
    }
   }catch(_:Exception){incomplete=true}
   finally{synchronized(lock){writing.remove(dir)}}
  }

  private fun publish(file:RandomAccessFile,samples:Long,complete:Boolean){
   file.fd.sync()
   atomicWrite(File(dir,WATERMARK)){out->out.writeLong(samples);out.writeBoolean(complete)}
  }
 }

 companion object{
  const val MAX_PCM_BYTES=120L*1024*1024
  private const val MAX_TEXT_BYTES=256*1024
  private const val MAX_ATTRIBUTION_BYTES=512*1024
  private const val MAX_STATE_BYTES=16L*1024*1024
  private const val MAX_CONFIG_BYTES=8192
  private const val MAX_BLOCK_SAMPLES=800
  private const val MAX_CONTEXT_SAMPLES=32*16000
  private const val MAX_SEGMENTS=100000
  private const val HEADER="task"
  private const val AUDIO="audio.pcm"
  private const val WATERMARK="pcm-durable"
  private const val STATES="segments"
  private const val SEGMENT=0x4c445331
  private const val STAGE=0x4c445332
  private const val ATTRIBUTION=0x4c445333
  private const val COMMITTED=0x4c444f4b
  private const val VERSION=1
  private val lock=Any()
  private val writing=mutableSetOf<File>()
  private val owners=mutableSetOf<File>()

  fun hasTask(path:File)=path.listFiles()?.any{!it.name.startsWith("live-recovery-pending-")}==true

  fun begin(path:File,source:String,config:String,maxSamples:Long=MAX_PCM_BYTES/2,queueBlocks:Int=64):LiveDeferredRecovery?=synchronized(lock){
   require(source.isNotBlank()&&source.length<=240&&config.length<=MAX_CONFIG_BYTES)
   require(maxSamples in 1..MAX_PCM_BYTES/2&&queueBlocks in 1..256)
   val dir=path.canonicalFile
   if(dir in owners||dir in writing||hasTask(dir))return@synchronized null
   check(dir.isDirectory||dir.mkdirs()){"无法创建录音补算缓存"}
   atomicWrite(File(dir,HEADER)){out->out.writeInt(VERSION);out.writeUTF(source);out.writeUTF(config)}
   owners.add(dir)
   writing.add(dir)
   LiveDeferredRecovery(dir,ThreadWriter(dir,maxSamples,queueBlocks))
  }

  /** Readers trust the watermark committed after fsync, not file length or queued frames. */
  fun read(path:File):Snapshot?{
   val dir=path.canonicalFile
   val header=File(dir,HEADER)
   if(!header.isFile)return null
   return try{
    val (source,config)=RandomAccessFile(header,"r").use{file->
     require(file.readInt()==VERSION)
     file.readUTF() to file.readUTF()
    }
    val mark=File(dir,WATERMARK)
    val (samples,complete)=if(mark.isFile)RandomAccessFile(mark,"r").use{file->
     file.readLong() to file.readBoolean()
    }else 0L to false
    require(samples in 0..MAX_PCM_BYTES/2&&samples*2<=File(dir,AUDIO).length())
    val events=readEntries(File(dir,STATES))
    Snapshot(source,config,samples,events.first,complete,events.second)
   }catch(_:Exception){null}
  }

  private fun readEntries(path:File):Pair<List<Entry>,Map<Int,String>>{
   if(!path.isFile||path.length()>MAX_STATE_BYTES)return emptyList<Entry>() to emptyMap()
   val entries=linkedMapOf<Int,Entry>()
   val attributions=linkedMapOf<Int,String>()
   RandomAccessFile(path,"r").use{file->
    var previous:Segment?=null
    try{
     while(file.filePointer+8<=file.length()){
      when(file.readInt()){
       SEGMENT->{
        val index=file.readInt()
        val start=file.readLong();val end=file.readLong()
        val vadStart=file.readLong();val vadEnd=file.readLong()
        val contextStart=file.readLong();val contextEnd=file.readLong()
        val length=file.readInt()
        if(length !in 0..MAX_TEXT_BYTES||file.filePointer+length+4>file.length())break
        val bytes=ByteArray(length).also(file::readFully)
        if(file.readInt()!=COMMITTED)break
        val text=Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
        val row=Segment(index,start,end,vadStart,vadEnd,contextStart,contextEnd,text)
        if(!validSegment(row)||(previous!=null&&(index<=previous.index||start<previous.end)))break
        entries[index]=Entry(row,Stage.CAPTURED)
        previous=row
       }
       STAGE->{
        val index=file.readInt()
        val stage=Stage.entries.getOrNull(file.readInt())?:break
        if(file.readInt()!=COMMITTED)break
        val entry=entries[index]?:break
        entries[index]=entry.copy(stage=stage)
       }
       ATTRIBUTION->{
        val index=file.readInt();val length=file.readInt()
        if(index !in entries||length !in 0..MAX_ATTRIBUTION_BYTES||file.filePointer+length+4>file.length())break
        val bytes=ByteArray(length).also(file::readFully)
        if(file.readInt()!=COMMITTED)break
        attributions[index]=Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
       }
       else->break
      }
     }
    }catch(_:java.io.EOFException){}catch(_:CharacterCodingException){}
   }
   return entries.values.toList() to attributions
  }

  private fun validSegment(row:Segment)=row.index in 0 until MAX_SEGMENTS&&row.start>=0&&row.end>row.start&&
   row.vadStart>=0&&row.vadEnd>=row.vadStart&&row.contextStart in 0..row.start&&
   row.contextEnd>=row.end&&row.contextEnd-row.contextStart<=MAX_CONTEXT_SAMPLES

  fun readContext(dir:File,snapshot:Snapshot,segment:Segment):FloatArray?{
   if(!validSegment(segment)||!snapshot.hasContext(segment))return null
   return try{
    val size=(segment.contextEnd-segment.contextStart).toInt()
    val bytes=ByteArray(size*2)
    RandomAccessFile(File(dir,AUDIO),"r").use{file->file.seek(segment.contextStart*2);file.readFully(bytes)}
    FloatArray(size){index->
     ((bytes[2*index].toInt() and 255) or (bytes[2*index+1].toInt() shl 8))/32768f
    }
   }catch(_:java.io.IOException){null}
  }

  fun discard(path:File):Boolean=synchronized(lock){
   val dir=path.canonicalFile
   if(dir in owners||dir in writing)return@synchronized false
   val files=dir.listFiles().orEmpty()
   if(files.any{!it.isFile||(it.name !in setOf(HEADER,AUDIO,WATERMARK,STATES)&&
     !it.name.startsWith("live-recovery-pending-"))})return@synchronized false
   files.sortedBy{if(it.name==HEADER)1 else 0}.all{it.delete()}&&(!dir.exists()||dir.delete())
  }

  private fun atomicWrite(path:File,write:(RandomAccessFile)->Unit){
   val temporary=File.createTempFile("live-recovery-pending-",".tmp",path.parentFile)
   try{
    RandomAccessFile(temporary,"rw").use{file->write(file);file.fd.sync()}
    Files.move(temporary.toPath(),path.toPath(),ATOMIC_MOVE,REPLACE_EXISTING)
   }finally{temporary.delete()}
  }
 }
}
