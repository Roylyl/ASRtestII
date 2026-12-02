package org.hotwordtest

import java.io.EOFException
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.UUID

/** Durable originals for the most recent interrupted live VAD task. No audio or speaker state. */
internal class LiveTranscriptJournal private constructor(
 private val path:File, private val header:Header
):AutoCloseable {
 data class Segment(val index:Int,val startSample:Long,val endSample:Long,val text:String)
 data class Recovery(val source:String,val config:String,val segments:List<Segment>)
 private data class Header(val writer:UUID,val source:String,val config:String)

 private var committedLength=0L
 private var nextIndex=0
 private var lastEnd=0L

 /** Advances in source order. Leading blanks alone must not replace a recoverable transcript. */
 fun append(segment:Segment):Boolean=synchronized(lock){
  if(writers[path]!=header.writer)return@synchronized false
  require(segment.index==nextIndex&&segment.index<MAX_SEGMENTS&&
   segment.startSample>=lastEnd&&segment.endSample>segment.startSample){"录音恢复片段顺序无效"}
  if(committedLength!=0L||segment.text.isNotBlank()){
   val text=encode(segment.text,MAX_TEXT_BYTES)
   committedLength=if(committedLength==0L)publishFirst(segment,text) else RandomAccessFile(path,"rw").use{file->
    check(readWriter(file)==header.writer&&file.length()>=committedLength){"录音恢复记录已变动"}
    if(file.length()!=committedLength)file.setLength(committedLength)
    file.seek(committedLength)
    writeSegment(file,segment,text)
   }
  }
  nextIndex++
  lastEnd=segment.endSample
  true
 }

 /** Drop recovery only after the normal final output was saved. */
 fun discard():Boolean=synchronized(lock){
  if(writers[path]!=header.writer||committedLength==0L||!path.isFile)return@synchronized false
  val ownsFile=RandomAccessFile(path,"r").use{readWriter(it)==header.writer}
  ownsFile&&path.delete()
 }

 override fun close(){
  synchronized(lock){if(writers[path]==header.writer)writers.remove(path)}
 }

 private fun publishFirst(segment:Segment,text:ByteArray):Long{
  val folder=checkNotNull(path.parentFile)
  check(folder.isDirectory||folder.mkdirs()){"无法创建录音恢复目录"}
  val staged=File.createTempFile(path.name+".pending-",".tmp",folder)
  try{
   val length=RandomAccessFile(staged,"rw").use{file->
    file.writeInt(MAGIC)
    file.writeInt(VERSION)
    file.writeLong(header.writer.mostSignificantBits)
    file.writeLong(header.writer.leastSignificantBits)
    file.writeUTF(header.source)
    val config=encode(header.config,MAX_CONFIG_BYTES)
    file.writeInt(config.size)
    file.write(config)
    writeSegment(file,segment,text)
   }
   Files.move(staged.toPath(),path.toPath(),ATOMIC_MOVE,REPLACE_EXISTING)
   return length
  }finally{staged.delete()}
 }

 private fun writeSegment(file:RandomAccessFile,segment:Segment,text:ByteArray):Long{
  require(file.filePointer+RECORD_BYTES+text.size<=MAX_FILE_BYTES){"录音恢复记录超过容量"}
  file.writeInt(segment.index)
  file.writeLong(segment.startSample)
  file.writeLong(segment.endSample)
  file.writeInt(text.size)
  file.write(text)
  // An interrupted append leaves the preceding records readable.
  file.fd.sync()
  file.writeInt(COMMITTED)
  file.fd.sync()
  return file.filePointer
 }

 companion object {
  private const val MAGIC=0x4153524C // ASRL
  private const val VERSION=1
  private const val COMMITTED=0x41535245
  private const val MAX_SEGMENTS=100_000
  private const val MAX_TEXT_BYTES=256*1024
  private const val MAX_CONFIG_BYTES=512*1024
  private const val MAX_FILE_BYTES=16L*1024*1024
  private const val RECORD_BYTES=28L
  private val lock=Any()
  private val writers=mutableMapOf<File,UUID>()

  fun begin(path:File,source:String,config:String):LiveTranscriptJournal=synchronized(lock){
   require(source.isNotBlank()&&source.length<=240)
   val actual=path.canonicalFile
   val header=Header(UUID.randomUUID(),source,config)
   writers[actual]=header.writer
   val prefix=actual.name+".pending-"
   actual.parentFile?.listFiles()?.forEach{file->
    if(file.isFile&&file.name.startsWith(prefix)&&file.name.endsWith(".tmp"))file.delete()
   }
   LiveTranscriptJournal(actual,header)
  }

  fun recover(path:File):Recovery?=synchronized(lock){
   if(!path.isFile||path.length()>MAX_FILE_BYTES)return@synchronized null
   RandomAccessFile(path,"r").use{file->
    val header=readHeader(file)?:return@use null
    val segments=mutableListOf<Segment>()
    var lastEnd=0L
    val length=file.length()
    while(segments.size<MAX_SEGMENTS&&length-file.filePointer>=RECORD_BYTES){
     val index=file.readInt()
     val start=file.readLong()
     val end=file.readLong()
     val size=file.readInt()
     val previous=segments.lastOrNull()
     if(index !in 0 until MAX_SEGMENTS||(previous!=null&&index!=previous.index+1)||start<lastEnd||end<=start||
      size !in 0..MAX_TEXT_BYTES||length-file.filePointer<size+4L)break
     val bytes=ByteArray(size).also(file::readFully)
     if(file.readInt()!=COMMITTED)break
     val text=decode(bytes)?:break
     segments.add(Segment(index,start,end,text))
     lastEnd=end
    }
    if(segments.isEmpty())null else Recovery(header.source,header.config,segments)
   }
  }

  private fun readWriter(file:RandomAccessFile):UUID?=try{
   if(file.readInt()!=MAGIC||file.readInt()!=VERSION)null else UUID(file.readLong(),file.readLong())
  }catch(_:EOFException){null}

  private fun readHeader(file:RandomAccessFile):Header?=try{
   readWriter(file)?.let{writer->
    val source=file.readUTF()
    val configSize=file.readInt()
    if(source.isBlank()||source.length>240||configSize !in 0..MAX_CONFIG_BYTES||
     file.length()-file.filePointer<configSize)null
    else decode(ByteArray(configSize).also(file::readFully))?.let{Header(writer,source,it)}
   }
  }catch(_:EOFException){null}catch(_:java.io.UTFDataFormatException){null}

  private fun encode(value:String,limit:Int):ByteArray{
   require(value.length<=limit){"录音恢复文字超过容量"}
   return value.toByteArray(Charsets.UTF_8).also{
    require(it.size<=limit){"录音恢复文字超过容量"}
   }
  }

  private fun decode(bytes:ByteArray):String?=try{
   Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
  }catch(_:CharacterCodingException){null}
 }
}
