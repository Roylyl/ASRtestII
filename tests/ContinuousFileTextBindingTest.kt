package org.hotwordtest

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject

fun main(args: Array<String>) {
    val root = File(args.single())
    val audio = File(root, "audio").apply { mkdir() }
    val models = File(root, "models").apply { mkdir() }
    for (name in listOf("encoder-1920ms.onnx", "decoder-1920ms.onnx", "joiner-1920ms.onnx", "tokens.txt", "bpe.vocab")) {
        File(models, name).writeText("fixture")
    }

    fun writeWave(file: File, sample: Short) {
        val frames = 240
        file.writeBytes(ByteBuffer.allocate(44 + frames * 2).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()); putInt(36 + frames * 2)
            put("WAVEfmt ".toByteArray()); putInt(16); putShort(1); putShort(1)
            putInt(16000); putInt(32000); putShort(2); putShort(16)
            put("data".toByteArray()); putInt(frames * 2)
            repeat(frames) { putShort(sample) }
        }.array())
    }

    fun boundInput(wave: File, regions: List<TimeAlignedAsr.ContinuousRegion>): ContinuousFileText.Input {
        val decoded = wave.inputStream().use { WavReader.readWithFormat(it, WavReader.Preprocessing.LEGACY) }
        val source = FileSourceIdentity.recording("fixture", decoded.samples)
        return ContinuousFileText.Input(wave, decoded.samples.size, regions, WavReader.Preprocessing.LEGACY, null,
            checkNotNull(decoded.rawAudioId), checkNotNull(FileSourceIdentity.pcmViewId(source, decoded.preprocessingId)))
    }

    val first = File(audio, "first.wav").apply { writeWave(this, 100) }
    val second = File(audio, "second.wav").apply { writeWave(this, 200) }
    val firstRegion = TimeAlignedAsr.ContinuousRegion(0, 176)
    val secondRegion = TimeAlignedAsr.ContinuousRegion(32, 208)
    val regions = mutableListOf(firstRegion)
    check(ContinuousFileText.restoreRegions(ContinuousFileText.freezeRegions(regions)) == regions)
    val boundFirst = boundInput(first, regions)
    val boundSecond = boundInput(second, listOf(secondRegion))
    val binding = ContinuousFileText.ModelBinding.capture(models, "")
    val view = ContinuousFileText(audio, models, "", listOf(boundFirst, boundSecond), modelBinding = binding)
    regions.clear()

    var calls = 0
    var closes = 0
    fun decoder(): ContinuousFileText.Decoder = object : ContinuousFileText.Decoder {
        override fun transcribe(samples: FloatArray, regions: List<TimeAlignedAsr.ContinuousRegion>): List<String> {
            calls++
            check(samples.size == 240)
            return when (regions.single()) {
                firstRegion -> listOf("第一段")
                secondRegion -> listOf("第二段")
                else -> error("解码区间被改变")
            }
        }
        override fun close() { closes++ }
    }

    writeWave(second, 201)
    check(runCatching { view.load({ false }, ::decoder) }.exceptionOrNull() is IllegalStateException)
    check(calls == 1 && closes == 1 && view.text == null && first.exists() && second.exists())
    writeWave(second, 200)

    val dspMismatch = boundSecond.copy(pcmViewId = boundSecond.pcmViewId.substringBeforeLast(':') + ":antialias-fir-v1")
    check(runCatching { dspMismatch.verifiedSamples { false } }.exceptionOrNull() is IllegalStateException)
    val changedHotwords = ContinuousFileText(audio, models, "替换热词", listOf(boundSecond), modelBinding = binding)
    check(runCatching { changedHotwords.load({ false }, ::decoder) }.exceptionOrNull() is IllegalStateException)

    var cancel = false
    val cancelled = runCatching {
        view.load({ cancel }) {
            ContinuousFileText.Decoder { _, _ -> cancel = true; listOf("未完成") }
        }
    }
    check(cancelled.exceptionOrNull() is InterruptedException && view.text == null && second.exists())

    check(view.load({ false }, ::decoder) == "第一段\n第二段")
    check(calls == 3 && closes == 2 && !audio.exists())
    check(view.load({ false }) { error("成功缓存不应重新解码") } == "第一段\n第二段")

    val tokens = File(models, "tokens.txt")
    val timestamp = tokens.lastModified()
    tokens.writeText("changed")
    Files.setLastModifiedTime(tokens.toPath(), FileTime.fromMillis(timestamp + 10000))
    check(view.text == null)
    check(runCatching { view.load({ false }, ::decoder) }.exceptionOrNull() is IllegalStateException)
    val precomputed = ContinuousFileText(null, models, "", emptyList(), original = "已经转写")
    check(precomputed.load({ false }) { error("旧正文不应重新解码") } == "已经转写")
    fun zip(path: File, entries: Map<String, ByteArray>) {
        ZipOutputStream(path.outputStream()).use { archive ->
            for ((name, bytes) in entries) {
                archive.putNextEntry(ZipEntry(name))
                archive.write(bytes)
                archive.closeEntry()
            }
        }
    }
    val bundle = File(root, "standalone-model-test.zip")
    fun prepareModelBundle(tokens: String) {
        val entries = RecognizerModelCache.names("热词").associate { name ->
            "assets/models/1920/$name" to (if (name == "tokens.txt") tokens else "fixture").toByteArray()
        }
        zip(bundle, entries)
        RecognizerModelCache.prepare(models, bundle)
    }
    prepareModelBundle("tokens1")
    val installed = ContinuousFileText.ModelBinding.capture(models, "")
    val firstContent = checkNotNull(installed.contentSignatures)
    check(firstContent.size == 4 && firstContent.getValue("tokens.txt") ==
        tokens.inputStream().use { FileBatchResume.digestInput(it) { false } })
    val unchangedEncoder = RecognizerModelCache.identity(File(models, "encoder-1920ms.onnx"))
    RecognizerModelCache.prepare(models, bundle)
    check(installed.matches(models, ""))
    prepareModelBundle("tokens2")
    val secondContent = checkNotNull(ContinuousFileText.ModelBinding.capture(models, "").contentSignatures)
    check(secondContent.getValue("tokens.txt") != firstContent.getValue("tokens.txt"))
    check(!installed.matches(models, "") && tokens.readText() == "tokens2")
    check(RecognizerModelCache.identity(File(models, "encoder-1920ms.onnx")) == unchangedEncoder)

    val resumedDir = File(root, "resumed-waves").apply { mkdir() }
    val wavA = File(resumedDir, "a.wav").apply { writeWave(this, 340) }
    val wavB = File(resumedDir, "b.wav").apply { writeWave(this, 400) }
    val inputZip = File(root, "inputs.zip")
    zip(inputZip, listOf(wavA, wavB).associate { it.name to it.readBytes() })
    val checkpoint = File(root, "text-zip.checkpoint")
    val key = FileBatchResume.Key(inputZip.inputStream().use { FileBatchResume.digestInput(it) { false } }, "config")
    val savedJournal = FileTranscriptJournal.begin(checkpoint, inputZip.name, key)
    val entries = listOf(FileBatchResume.Entry("a.wav", 1), FileBatchResume.Entry("b.wav", 2))
    fun legacyRecord(input: ContinuousFileText.Input, index: Int): JSONObject {
        val segments = ContinuousFileText.freezeRegions(input.regions)
        return JSONObject().put("status", "completed").put("mode", "speaker_turns")
            .put("file", input.wave.name).put("file_order", index + 1).put("zip_entry_ordinal", index + 1)
            .put("input_samples", input.sampleCount).put("merged_offset_samples", index * input.sampleCount)
            .put("raw_audio_id", input.rawAudioId).put("pcm_view_id", input.pcmViewId)
            .put("asr_segments", segments)
            .put("segments", JSONArray().put(JSONObject().put("start_sample", 10).put("end_sample", 150)))
    }
    val existingA = boundInput(wavA, listOf(firstRegion))
    val existingB = boundInput(wavB, listOf(secondRegion))
    val savedA = legacyRecord(existingA, 0)
    check(ContinuousFileText.prepareRegions(savedA, 240, null, true) == existingA.regions)
    val oldSpeaker = JSONObject(savedA.toString()).apply { remove("asr_segments") }
    check(runCatching { ContinuousFileText.prepareRegions(oldSpeaker, 240, null, true) }
        .exceptionOrNull()?.message == ContinuousFileText.CACHE_EXPIRED)
    check(runCatching { ContinuousFileText.prepareRegions(oldSpeaker, 240, null, false) }.isFailure)
    val oldPlain = JSONObject(oldSpeaker.toString()).put("mode", "vad_segments")
    check(ContinuousFileText.prepareRegions(oldPlain, 240, null, false) ==
        listOf(TimeAlignedAsr.ContinuousRegion(10, 150)))
    savedA.put("continuous_asr_regions", ContinuousFileText.freezeRegions(existingA.regions)).remove("asr_segments")
    check(savedJournal.appendCompleted(1, 0, 240, "第一段", savedA.toString()))
    RandomAccessFile(checkpoint, "rw").use { it.seek(it.length()); it.writeInt(2) }

    val resumed = checkNotNull(FileTranscriptJournal.resume(checkpoint, key))
    val restored = FileBatchResume.validatedPrefix(resumed.files, entries, "speaker_turns").single()
    val recoveredRegions = ContinuousFileText.prepareRegions(restored, 240, null, true)
    check(recoveredRegions == existingA.regions)
    ZipFile(inputZip).use { apk ->
        for (file in listOf(wavA, wavB)) apk.getInputStream(apk.getEntry(file.name)).use { input ->
            file.outputStream().use { output -> input.copyTo(output) }
        }
    }
    val restoredInput = ContinuousFileText.Input(wavA, restored.getInt("input_samples"), recoveredRegions,
        WavReader.Preprocessing.LEGACY, null, restored.getString("raw_audio_id"), restored.getString("pcm_view_id"))
    check(existingA.verifiedSamples { false }.contentEquals(restoredInput.verifiedSamples { false }))
    val binding2 = ContinuousFileText.ModelBinding.capture(models, "")
    val originalRun = ContinuousFileText(null, models, "", listOf(existingA, existingB), modelBinding = binding2)
    val resumedRun = ContinuousFileText(null, models, "", listOf(restoredInput, existingB), modelBinding = binding2)
    val normal = originalRun.load({ false }, ::decoder)
    check(resumedRun.load({ false }, ::decoder) == normal && normal == "第一段\n第二段")
    val savedB = legacyRecord(existingB, 1)
    check(resumed.journal.appendCompleted(2, 240, 240, "第二段", savedB.toString()))
    check(checkNotNull(FileTranscriptJournal.resume(checkpoint, key)).files.size == 2)
    println("ContinuousFileTextBindingTest PASS")
}
