package org.hotwordtest

import java.security.MessageDigest

/** Recording content and its file or ZIP entry location. */
internal object FileSourceIdentity {
 private const val PCM_PREFIX="pcm-f32le-16000-v1:"
 private const val DIGEST_LENGTH=64
 private const val LOCATION_OFFSET=PCM_PREFIX.length+DIGEST_LENGTH+1
 private const val RAW_ID_LENGTH=WavReader.RAW_AUDIO_ID_PREFIX.length+DIGEST_LENGTH
 private const val RAW_LOCATION_OFFSET=LOCATION_OFFSET+RAW_ID_LENGTH+1
 private const val HEX="0123456789abcdef"

 fun zipEntry(archiveUri:String,entryOrdinal:Int,entryName:String):String {
  require(archiveUri.isNotBlank()&&entryOrdinal>0&&entryName.isNotBlank())
  return "zip-entry:"+entryOrdinal+":"+archiveUri.length+":"+archiveUri+":"+entryName
 }
 fun singleFile(uri:String):String {require(uri.isNotBlank());return uri}

 /** Identify the complete normalized mono recording, before choosing any segment.
  * A raw identity may be supplied separately for deduplication, not acoustic equivalence. */
 fun recording(location:String,samples:FloatArray,cancelled:()->Boolean={false}):String =
  recording(location,samples,null,cancelled)

 fun recording(location:String,samples:FloatArray,rawAudioId:String?,cancelled:()->Boolean={false}):String {
  require(location.isNotBlank()&&samples.isNotEmpty())
  require(rawAudioId==null||validRawAudioId(rawAudioId))
  if(cancelled())throw InterruptedException("已停止")
  // Keep the legacy location when the combined identity would exceed the source bound.
  if(location.length>8192-LOCATION_OFFSET)return location
  val digest=MessageDigest.getInstance("SHA-256")
  val block=ByteArray(16384)
  var offset=0
  for(sample in samples){
   val bits=if(sample==0f)0 else sample.toRawBits()
   block[offset++]=bits.toByte()
   block[offset++]=(bits ushr 8).toByte()
   block[offset++]=(bits ushr 16).toByte()
   block[offset++]=(bits ushr 24).toByte()
   if(offset==block.size){
    if(cancelled())throw InterruptedException("已停止")
    digest.update(block)
    offset=0
   }
  }
  if(cancelled())throw InterruptedException("已停止")
  digest.update(block,0,offset)
  return buildString {
   append(PCM_PREFIX)
   for(value in digest.digest()){
    val byte=value.toInt() and 255
    append(HEX[byte ushr 4]).append(HEX[byte and 15])
   }
   append(':')
   if(rawAudioId!=null&&location.length<=8192-RAW_LOCATION_OFFSET)append(rawAudioId).append(':')
   append(location)
  }
 }

 private fun fingerprint(source:String):String? {
  val end=PCM_PREFIX.length+DIGEST_LENGTH
  if(!source.startsWith(PCM_PREFIX)||source.length<=end+1||source[end]!=':')return null
  return source.substring(PCM_PREFIX.length,end).takeIf{it.all{digit->digit in HEX}}
 }
 fun diagnosticId(source:String):String?=fingerprint(source)?.let{PCM_PREFIX+it}
 fun pcmViewId(source:String,preprocessingId:String):String?=diagnosticId(source)?.let{"$it:$preprocessingId"}

 /** Mapping only from a completed file decode bound to this exact PCM view. */
 data class OriginalCoordinates private constructor(val source:String,val recordingId:String,
   val sourceRate:Int,val sourceFrames:Long,val pcmSamples:Int) {
  fun map(span:AcousticEvidenceIndex.Span,family:AcousticEvidenceIndex.Span):AcousticEvidenceIndex.Original? {
   if(!family.contains(span)||family.end>pcmSamples)return null
   fun frame(sample:Long)=(sample*sourceRate/16000L).coerceAtMost(sourceFrames)
   val start=frame(span.start);val end=frame(span.end)
   if(start>=end)return null
   return AcousticEvidenceIndex.Original(recordingId,
    AcousticEvidenceIndex.Span(frame(family.start),frame(family.end)),AcousticEvidenceIndex.Span(start,end))
  }

  companion object {
   fun verified(source:String,decoded:WavReader.Decoded):OriginalCoordinates? {
    val raw=rawAudioId(source)?:return null
    if(raw!=decoded.rawAudioId||decoded.samples.isEmpty())return null
    return OriginalCoordinates(source,raw,decoded.inputRate,decoded.inputFrames,decoded.samples.size)
   }
  }
 }

 private fun validRawAudioId(value:String):Boolean =
  value.length==RAW_ID_LENGTH&&value.startsWith(WavReader.RAW_AUDIO_ID_PREFIX)&&
   value.substring(WavReader.RAW_AUDIO_ID_PREFIX.length).all{it in HEX}

 fun rawAudioId(source:String):String? =
  if(fingerprint(source)!=null&&source.length>RAW_LOCATION_OFFSET&&source[RAW_LOCATION_OFFSET-1]==':')
   source.substring(LOCATION_OFFSET,RAW_LOCATION_OFFSET-1).takeIf(::validRawAudioId)
  else null

 private fun location(source:String,pcmFingerprint:String?):String {
  if(pcmFingerprint==null)return source
  val offset=if(rawAudioId(source)==null)LOCATION_OFFSET else RAW_LOCATION_OFFSET
  return source.substring(offset)
 }
 /** Old versions identified ZIP entries only by archive URI and name. Treat a
  * legacy match as ambiguous for deduplication, never as proof of entry identity. */
 private fun legacyAlias(source:String):String? {
  if(!source.startsWith("zip-entry:"))return null
  val ordinalEnd=source.indexOf(':',10);if(ordinalEnd<0)return null
  val ordinal=source.substring(10,ordinalEnd).toIntOrNull()?:return null
  val lengthEnd=source.indexOf(':',ordinalEnd+1);if(lengthEnd<0)return null
  val length=source.substring(ordinalEnd+1,lengthEnd).toIntOrNull()?:return null
  val begin=lengthEnd+1
  if(ordinal<=0||length<=0||length>source.length-begin)return null
  val end=begin+length
  if(end>=source.length||source[end]!=':')return null
  val uri=source.substring(begin,end);val name=source.substring(end+1)
  return if(name.isBlank())null else uri+"#wav:"+name
 }
 fun sameForDedup(a:String,b:String):Boolean {
  if(a==b)return true
  val aFingerprint=fingerprint(a);val bFingerprint=fingerprint(b)
  if(aFingerprint!=null&&bFingerprint!=null){
   if(aFingerprint==bFingerprint)return true
   val raw=rawAudioId(a)
   return raw!=null&&raw==rawAudioId(b)
  }
  val aLocation=location(a,aFingerprint)
  val bLocation=location(b,bFingerprint)
  return aLocation==bLocation||legacyAlias(aLocation)==bLocation||legacyAlias(bLocation)==aLocation
 }
}
