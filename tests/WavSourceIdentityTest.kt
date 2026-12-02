package org.hotwordtest

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

private fun wav(
    rate: Int,
    channels: Int,
    frames: Int,
    metadata: ByteArray = ByteArray(0),
    sample: (Int, Int) -> Int
): ByteArray {
    val pcmBytes = frames * channels * 2
    val extra = if (metadata.isEmpty()) 0 else 8 + metadata.size + (metadata.size and 1)
    return ByteBuffer.allocate(44 + extra + pcmBytes).order(ByteOrder.LITTLE_ENDIAN).apply {
        put("RIFF".toByteArray()).putInt(36 + extra + pcmBytes).put("WAVEfmt ".toByteArray())
        putInt(16).putShort(1).putShort(channels.toShort()).putInt(rate).putInt(rate * channels * 2)
        putShort((channels * 2).toShort()).putShort(16)
        if (extra != 0) {
            put("JUNK".toByteArray()).putInt(metadata.size).put(metadata)
            if (metadata.size and 1 != 0) put(0)
        }
        put("data".toByteArray()).putInt(pcmBytes)
        for (frame in 0 until frames) for (ch in 0 until channels) putShort(sample(frame, ch).toShort())
    }.array()
}

private val legacy = WavReader.Preprocessing.LEGACY
private val antiAlias = WavReader.Preprocessing.ANTI_ALIAS
private fun decode(bytes: ByteArray, mode: WavReader.Preprocessing = legacy) =
    WavReader.readWithFormat(ByteArrayInputStream(bytes), mode)
private fun tone(frame: Int, rate: Int, hz: Int = 1000) =
    (12000 * sin(2 * PI * frame * hz / rate)).roundToInt()
private fun rms(samples: FloatArray): Double =
    sqrt((200 until samples.size - 200).sumOf { samples[it].toDouble() * samples[it] } / (samples.size - 400))
private fun dbRelative(before: FloatArray, after: FloatArray) = 20 * ln(rms(after) / rms(before)) / ln(10.0)

fun main() {
    val bytes = wav(16000, 2, 8000) { i, ch -> if (ch == 0) tone(i, 16000) else -tone(i, 16000) }
    val plain = decode(bytes)
    val filtered = decode(bytes, antiAlias)
    val tagged = wav(16000, 2, 8000, byteArrayOf(5, 6, 7)) { i, ch ->
        if (ch == 0) tone(i, 16000) else -tone(i, 16000)
    }
    check(plain.rawAudioId?.startsWith(WavReader.RAW_AUDIO_ID_PREFIX) == true)
    check(plain.rawAudioId == decode(tagged).rawAudioId && plain.rawAudioId == filtered.rawAudioId)
    check(!plain.samples.contentEquals(filtered.samples) && plain.samples.all { it == 0f })
    check(plain.samples.contentEquals(WavReader.read16k(ByteArrayInputStream(bytes))))
    check(filtered.samples.contentEquals(WavReader.read16k(ByteArrayInputStream(bytes), antiAlias)))
    check(plain.inputFrames == 8000L && plain.inputRate == 16000 && plain.channels == 2)
    check(!plain.antialiasApplied && filtered.antialiasApplied && plain.preprocessingId != filtered.preprocessingId)

    val first = FileSourceIdentity.recording("content://a/voice.wav", plain.samples, plain.rawAudioId)
    val processed = FileSourceIdentity.recording("content://b/voice.wav", filtered.samples, filtered.rawAudioId)
    val old = FileSourceIdentity.recording("content://c/original.wav", plain.samples)
    check(FileSourceIdentity.rawAudioId(first) == plain.rawAudioId)
    check(FileSourceIdentity.rawAudioId(old) == null)
    check(FileSourceIdentity.diagnosticId(first) == FileSourceIdentity.diagnosticId(old))
    check(FileSourceIdentity.diagnosticId(first) != FileSourceIdentity.diagnosticId(processed))
    check(FileSourceIdentity.pcmViewId(first, plain.preprocessingId) !=
        FileSourceIdentity.pcmViewId(processed, filtered.preprocessingId))
    check(FileSourceIdentity.sameForDedup(first, processed) && FileSourceIdentity.sameForDedup(first, old))
    check(!FileSourceIdentity.sameForDedup(old, processed))
    val longLocation = "x".repeat(8050)
    val oldLong = FileSourceIdentity.recording(longLocation, plain.samples)
    val newLong = FileSourceIdentity.recording(longLocation, plain.samples, plain.rawAudioId)
    check(newLong == oldLong && FileSourceIdentity.diagnosticId(newLong) != null)

    val archive = ByteArrayOutputStream().also { output ->
        ZipOutputStream(output).use { zip ->
            zip.putNextEntry(ZipEntry("目录/原件.wav"))
            zip.write(tagged)
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("别人.wav"))
            zip.write(wav(16000, 1, 8000) { i, _ -> tone(i, 16000) })
            zip.closeEntry()
        }
    }.toByteArray()
    ZipInputStream(ByteArrayInputStream(archive)).use { zip ->
        val entry = zip.nextEntry ?: error("missing entry")
        val audio = WavReader.readWithFormat(zip, legacy)
        val location = FileSourceIdentity.zipEntry("content://archive/音频.zip", 1, entry.name)
        val verified = FileSourceIdentity.recording(location, audio.samples, audio.rawAudioId)
        check(FileSourceIdentity.sameForDedup(first, verified))
        check(FileSourceIdentity.sameForDedup(verified, location))
        check(FileSourceIdentity.sameForDedup(verified, "content://archive/音频.zip#wav:" + entry.name))
        val second = zip.nextEntry ?: error("the reader closed the ZIP or consumed the next entry")
        val other = WavReader.readWithFormat(zip, legacy)
        val otherLocation = FileSourceIdentity.zipEntry("content://archive/音频.zip", 2, second.name)
        check(!FileSourceIdentity.sameForDedup(verified,
            FileSourceIdentity.recording(otherLocation, other.samples, other.rawAudioId)))
    }
    check(decode(wav(44100, 2, 8000) { i, ch -> if (ch == 0) tone(i, 16000) else -tone(i, 16000) })
        .rawAudioId != plain.rawAudioId)
    check(decode(wav(16000, 2, 8000) { i, ch ->
        val value = if (ch == 0) tone(i, 16000) else -tone(i, 16000)
        if (i == 201 && ch == 1) value + 1 else value
    }).rawAudioId != plain.rawAudioId)
    check(decode(wav(16000, 1, 8000) { i, _ -> tone(i, 16000) }).rawAudioId != plain.rawAudioId)

    check(runCatching { decode(bytes.copyOf(bytes.size - 1)) }.exceptionOrNull() is EOFException)
    // A missing trailing chunk byte cannot be mistaken for a full recording identity.
    val incompleteMetadata = bytes.copyOf(bytes.size + 8).also {
        val buffer = ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putInt(4, bytes.size + 2)
        buffer.position(bytes.size)
        buffer.put("JUNK".toByteArray()).putInt(1)
    }
    check(runCatching { decode(incompleteMetadata) }.isFailure)
    var cancellationChecks = 0
    val cancelled = runCatching {
        WavReader.readWithFormat(ByteArrayInputStream(wav(48000, 2, 20000) { _, _ -> 0 }), antiAlias) {
            ++cancellationChecks >= 6
        }
    }
    check(cancelled.exceptionOrNull() is InterruptedException)

    for (rate in listOf(16000, 44100, 48000)) {
        val impulse = wav(rate, 2, rate + 7) { i, _ -> if (i == rate / 2) 32767 else 0 }
        val a = decode(impulse)
        val b = decode(impulse, antiAlias)
        check(a.rawAudioId == b.rawAudioId)
        check(a.samples.size == ((rate + 7L) * 16000 / rate).toInt() && a.samples.size == b.samples.size)
        check(a.samples.indices.maxBy { abs(a.samples[it]) } == 8000)
        check(b.samples.indices.maxBy { abs(b.samples[it]) } == 8000)
        val aSource=FileSourceIdentity.recording("file:a",a.samples,a.rawAudioId)
        val bSource=FileSourceIdentity.recording("file:b",b.samples,b.rawAudioId)
        val aCoordinates=checkNotNull(FileSourceIdentity.OriginalCoordinates.verified(aSource,a))
        val bCoordinates=checkNotNull(FileSourceIdentity.OriginalCoordinates.verified(bSource,b))
        val family=AcousticEvidenceIndex.Span(0,16000)
        val left=checkNotNull(aCoordinates.map(AcousticEvidenceIndex.Span(5000,8000),family))
        val right=checkNotNull(bCoordinates.map(AcousticEvidenceIndex.Span(8000,12000),family))
        check(left.recordingId==right.recordingId&&left.span.end==rate.toLong()/2)
        check(left.span.end==right.span.start&&!left.span.intersects(right.span))
        check(aCoordinates.map(family,AcousticEvidenceIndex.Span(0,a.samples.size+1L))==null)
        if (rate == 16000) continue
        val pass = wav(rate, 1, rate) { i, _ -> tone(i, rate) }
        val stop = wav(rate, 1, rate) { i, _ -> tone(i, rate, 11000) }
        check(abs(dbRelative(decode(pass).samples, decode(pass, antiAlias).samples)) < 0.1)
        check(dbRelative(decode(stop).samples, decode(stop, antiAlias).samples) < -50)
    }
    // The existing preview chooses one channel only when the first two seconds cancel.
    val front = wav(16000, 2, 48000) { i, ch ->
        tone(i, 16000) * if (ch == 1 && i < 32000) -1 else 1
    }
    val tail = wav(16000, 2, 48000) { i, ch ->
        tone(i, 16000) * if (ch == 1 && i >= 32000) -1 else 1
    }
    check(decode(front).samples.take(32000).all { it == 0f })
    check(decode(front, antiAlias).samples.take(32000).any { it != 0f })
    check(decode(tail, antiAlias).samples.drop(32000).all { it == 0f })
    val separated = wav(16000, 2, 8000) { i, ch ->
        if (ch == i / 4000) tone(i, 16000) else 0
    }
    check(decode(separated).samples.contentEquals(decode(separated, antiAlias).samples))
    println("PASS raw PCM identity, view provenance, cancellation and DSP coordinates")
}
