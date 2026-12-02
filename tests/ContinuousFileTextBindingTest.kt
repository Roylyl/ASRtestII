package org.hotwordtest

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.attribute.FileTime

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
    println("ContinuousFileTextBindingTest PASS")
}
