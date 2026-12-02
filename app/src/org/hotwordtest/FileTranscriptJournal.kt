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

/** Recovers completed files from one import without retaining the original audio. */
internal class FileTranscriptJournal private constructor(
 private val path:File,private val sourceName:String,private val session:UUID,
 private val batchKey:FileBatchResume.Key?,private val writer:UUID=session
) {
 data class Recovery(val sourceName:String,val completedFiles:Int,val lastFileOrder:Int,
                     val processedThroughSample:Long,val text:String)
 internal data class CompletedFile(val order:Int,val startSample:Long,val sampleCount:Int,val record:String)
 internal data class Resume(val files:List<CompletedFile>,val journal:FileTranscriptJournal)
 private data class Header(val session:UUID,val sourceName:String,val batchKey:FileBatchResume.Key?)
 private data class Scan(val recovery:Recovery,val header:Header,val files:List<CompletedFile>,val committedLength:Long)

 private var committedLength=0L
 private var lastOrder=0
 private var lastEnd=0L
 internal val taskId:String get()=session.toString()

 /** First successful record replaces the old checkpoint atomically. Later writes are append-only. */
 fun appendCompleted(fileOrder:Int,startSample:Long,sampleCount:Int,text:String,record:String?=null):Boolean=synchronized(lock) {
  if(writers[path]!=writer)return@synchronized false
  require(fileOrder in (lastOrder+1)..MAX_FILES&&startSample>=lastEnd&&sampleCount>0){"转写恢复记录顺序无效"}
  val end=Math.addExact(startSample,sampleCount.toLong())
  require(text.length<=MAX_TEXT_BYTES){"本条转写超过恢复记录容量"}
  val bytes=text.toByteArray(Charsets.UTF_8)
  require(bytes.size<=MAX_TEXT_BYTES){"本条转写超过恢复记录容量"}
  val structured=if(batchKey!=null&&record!=null && record.length<=MAX_TEXT_BYTES)
   record.toByteArray(Charsets.UTF_8).takeIf{it.size<=MAX_TEXT_BYTES}
   else null
  val length=if(committedLength==0L){
   val folder=checkNotNull(path.parentFile)
   check(folder.isDirectory||folder.mkdirs()){"无法创建转写恢复目录"}
   val staged=File.createTempFile(path.name+".pending-", ".tmp",folder)
   try{
    val written=RandomAccessFile(staged,"rw").use{file->
     file.writeInt(MAGIC);file.writeInt(if(batchKey==null)TEXT_VERSION else BATCH_VERSION)
     file.writeLong(session.mostSignificantBits);file.writeLong(session.leastSignificantBits)
     file.writeUTF(sourceName)
     batchKey?.let{file.writeUTF(it.archive);file.writeUTF(it.configuration)}
     appendRecord(file,fileOrder,startSample,sampleCount,bytes,structured)
    }
    Files.move(staged.toPath(),path.toPath(),ATOMIC_MOVE,REPLACE_EXISTING)
    written
   }finally{staged.delete()}
  }else{
   RandomAccessFile(path,"rw").use{file->
    check(readHeader(file)?.session==session&&file.length()>=committedLength){"转写恢复记录已变动"}
    // Replace the unfinished tail if a previous write failed in this same session.
    if(file.length()!=committedLength)file.setLength(committedLength)
    file.seek(committedLength)
    appendRecord(file,fileOrder,startSample,sampleCount,bytes,structured)
   }
  }
  committedLength=length
  lastOrder=fileOrder
  lastEnd=end
  true
 }

 /** Finishing an older or empty import must never delete another import's recovery. */
 fun discard():Boolean=synchronized(lock) {
  if(writers[path]!=writer)return@synchronized false
  writers.remove(path)
  if(committedLength==0L||!path.isFile)return@synchronized false
  val ownsFile=RandomAccessFile(path,"r").use{readHeader(it)?.session==session}
  ownsFile&&path.delete()
 }

 private fun appendRecord(file:RandomAccessFile,order:Int,start:Long,count:Int,bytes:ByteArray,structured:ByteArray?):Long {
  val extra=if(batchKey==null)0 else 4+(structured?.size?:0)
  require(file.filePointer+RECORD_BYTES+bytes.size+extra<=MAX_JOURNAL_BYTES){"转写恢复记录超过总容量"}
  file.writeInt(order);file.writeLong(start);file.writeInt(count);file.writeInt(bytes.size);file.write(bytes)
  if(batchKey!=null){
   file.writeInt(structured?.size?:0)
   if(structured!=null)file.write(structured)
  }
  // The marker is written only after the audio-independent results are durable. A torn tail is ignored.
  file.fd.sync()
  file.writeInt(COMMITTED)
  file.fd.sync()
  return file.filePointer
 }

 companion object {
  private const val MAGIC=0x4153524A // ASRJ
  private const val TEXT_VERSION=1
  private const val BATCH_VERSION=2
  private const val COMMITTED=0x41535245
  private const val MAX_FILES=1_000
  private const val MAX_TEXT_BYTES=4*1024*1024
  private const val MAX_JOURNAL_BYTES=16L*1024*1024
  private const val RECORD_BYTES=24L
  private val lock=Any()
  private val writers=mutableMapOf<File,UUID>()

  fun begin(path:File,sourceName:String,batchKey:FileBatchResume.Key?=null):FileTranscriptJournal=synchronized(lock) {
   val actual=path.canonicalFile
   val session=UUID.randomUUID()
   writers[actual]=session
   val prefix=actual.name+".pending-"
   actual.parentFile?.listFiles()?.forEach{file->
    if(file.isFile&&file.name.startsWith(prefix)&&file.name.endsWith(".tmp"))file.delete()
   }
   FileTranscriptJournal(actual,sourceName.take(240),session,batchKey)
  }

  fun recover(path:File):Recovery?=synchronized(lock) {
   scan(path)?.recovery
  }

  internal fun hasBatchCheckpoint(path:File):Boolean=synchronized(lock) {
   path.isFile && RandomAccessFile(path,"r").use{readHeader(it)?.batchKey!=null}
  }

  internal fun resume(path:File,key:FileBatchResume.Key):Resume?=synchronized(lock) {
   val actual=path.canonicalFile
   val scan=scan(actual,includeStructured=true)?:return@synchronized null
   if(scan.header.batchKey!=key||scan.files.size!=scan.recovery.completedFiles)return@synchronized null
   var nextSample=0L
   for((index,entry) in scan.files.withIndex()){
    if(entry.order!=index+1||entry.startSample!=nextSample)return@synchronized null
    nextSample+=entry.sampleCount
   }
   val header=scan.header
   val writer=UUID.randomUUID()
   writers[actual]=writer
   val journal=FileTranscriptJournal(actual,header.sourceName,header.session,key,writer)
   journal.committedLength=scan.committedLength
   journal.lastOrder=scan.recovery.lastFileOrder
   journal.lastEnd=scan.recovery.processedThroughSample
   Resume(scan.files,journal)
  }

  private fun scan(path:File,includeStructured:Boolean=false):Scan? {
   if(!path.isFile||path.length()>MAX_JOURNAL_BYTES)return null
   return RandomAccessFile(path,"r").use{file->
    val header=readHeader(file)?:return@use null
    val text=StringBuilder()
    val files=mutableListOf<CompletedFile>()
    var completed=0
    var lastOrder=0
    var lastEnd=0L
    val limit=file.length()
    var lastCommit=file.filePointer
    while(completed<MAX_FILES&&limit-file.filePointer>=RECORD_BYTES){
     val order=file.readInt()
     val start=file.readLong()
     val count=file.readInt()
     val size=file.readInt()
     if(order !in (lastOrder+1)..MAX_FILES||start<lastEnd||count<=0||start>Long.MAX_VALUE-count||
      size !in 0..MAX_TEXT_BYTES||limit-file.filePointer<size+4L)break
     val bytes=ByteArray(size)
     file.readFully(bytes)
     val structured=if(header.batchKey!=null){
      if(limit-file.filePointer<8L) break
      val structuredSize=file.readInt()
      if(structuredSize !in 0..MAX_TEXT_BYTES||limit-file.filePointer<structuredSize+4L)break
      if(includeStructured&&structuredSize>0){
       val data=ByteArray(structuredSize)
       file.readFully(data)
       decode(data)
      }else{
       file.seek(file.filePointer+structuredSize)
       null
      }
     }else null
     if(file.readInt()!=COMMITTED)break
     val part=decode(bytes)?:break
     if(part.isNotBlank()){
      if(text.isNotEmpty())text.append("\n\n")
      text.append(part)
     }
     completed++
     lastOrder=order
     lastEnd=start+count
     lastCommit=file.filePointer
     if(structured!=null)files.add(CompletedFile(order,start,count,structured))
    }
    if(completed==0)null else Scan(Recovery(header.sourceName,completed,lastOrder,lastEnd,text.toString()),header,files,lastCommit)
   }
  }

  private fun decode(bytes:ByteArray):String?=try{
   Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
  }catch(_:CharacterCodingException){null}

  private fun readHeader(file:RandomAccessFile):Header?=try{
   if(file.readInt()!=MAGIC)null else{
    val format=file.readInt()
    if(format!=TEXT_VERSION&&format!=BATCH_VERSION)null else{
     val session=UUID(file.readLong(),file.readLong())
     val name=file.readUTF()
     val key=if(format==BATCH_VERSION)FileBatchResume.Key(file.readUTF(),file.readUTF()) else null
     Header(session,name,key)
    }
   }
  }catch(_:EOFException){null}catch(_:java.io.UTFDataFormatException){null}
 }
}

