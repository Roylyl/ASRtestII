package org.hotwordtest

import android.content.res.AssetManager
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import org.json.JSONArray
import org.json.JSONObject

/** Owns the lazy text view and the immutable audio staged for this import. */
internal class ContinuousFileText(
    private val inputFolder: File?,
    private val modelDir: File,
    private val hotwords: String,
    inputs: List<Input>,
    original: String? = null,
    private val modelBinding: ModelBinding? = inputFolder?.let { ModelBinding.capture(modelDir, hotwords) }
) {
    private val inputs = inputs.map { it.copy(regions = it.regions.toList()) }
    private val needsDecoding = this.inputs.any { it.decoded == null && it.regions.isNotEmpty() }

    init {
        require(!needsDecoding || modelBinding != null) { "连续正文缺少识别模型快照" }
    }

    data class Input(
        val wave: File,
        val sampleCount: Int,
        val regions: List<TimeAlignedAsr.ContinuousRegion>,
        val preprocessing: WavReader.Preprocessing,
        val decoded: String?,
        val rawAudioId: String,
        val pcmViewId: String
    ) {
        init {
            require(sampleCount > 0 && rawAudioId.startsWith(WavReader.RAW_AUDIO_ID_PREFIX) &&
                pcmViewId.startsWith("pcm-f32le-16000-v1:")) { "连续正文缺少可验证的原音标识" }
            var previousEnd = 0
            for ((start, end) in regions) {
                require(start >= previousEnd && end > start && end <= sampleCount) { "连续正文区间无效" }
                previousEnd = end
            }
        }

        internal fun verifiedSamples(cancelled: () -> Boolean): FloatArray {
            val wav = wave.inputStream().use { WavReader.readWithFormat(it, preprocessing, cancelled) }
            check(wav.samples.size == sampleCount && wav.rawAudioId == rawAudioId) {
                "原音频缓存已失效，请重新导入"
            }
            val source = FileSourceIdentity.recording("continuous", wav.samples, cancelled)
            check(FileSourceIdentity.pcmViewId(source, wav.preprocessingId) == pcmViewId) {
                "原音频预处理结果已改变，请重新导入"
            }
            return wav.samples
        }
    }

    /** Snapshot the app-private model files without rereading the large immutable weights. */
    internal class ModelBinding private constructor(
        private val directory: File,
        private val hotwords: String,
        private val files: List<ModelFile>
    ) {
        private data class ModelFile(
            val bytes: Long, val updated: FileTime, val created: FileTime, val key: Any?
        )

        fun matches(directory: File, hotwords: String): Boolean = try {
            val current = capture(directory, hotwords)
            this.directory == current.directory && this.hotwords == current.hotwords && files == current.files
        } catch (_: Exception) {
            false
        }

        companion object {
            fun capture(directory: File, hotwords: String): ModelBinding {
                val root = directory.canonicalFile
                val names = listOf("encoder-1920ms.onnx", "decoder-1920ms.onnx", "joiner-1920ms.onnx", "tokens.txt") +
                    if (hotwords.isEmpty()) emptyList() else listOf("bpe.vocab")
                val files = names.map { name ->
                    val attributes = Files.readAttributes(File(root, name).toPath(), BasicFileAttributes::class.java)
                    check(attributes.isRegularFile && attributes.size() > 0) { "连续正文识别模型不可用" }
                    ModelFile(attributes.size(), attributes.lastModifiedTime(), attributes.creationTime(), attributes.fileKey())
                }
                return ModelBinding(root, hotwords, files)
            }
        }
    }

    @Volatile private var cachedText: String? = original

    val text: String?
        get() = cachedText?.takeIf { modelBinding?.matches(modelDir, hotwords) != false }

    internal fun interface Decoder : AutoCloseable {
        fun transcribe(samples: FloatArray, regions: List<TimeAlignedAsr.ContinuousRegion>): List<String>
        override fun close() = Unit
    }

    fun load(assets: AssetManager, cancelled: () -> Boolean): String = load(cancelled) {
        val session = TimeAlignedAsr.Session(assets, modelDir, SpeakerModels.CAM, hotwords)
        object : Decoder {
            override fun transcribe(samples: FloatArray, regions: List<TimeAlignedAsr.ContinuousRegion>): List<String> {
                val rows = session.transcribeContinuous(samples, regions, cancelled)
                return List(rows.length()) { row -> rows.getJSONObject(row).getString("text") }
            }
            override fun close() = session.close()
        }
    }

    @Synchronized internal fun load(cancelled: () -> Boolean, openDecoder: () -> Decoder): String {
        fun ensureActive() {
            if (cancelled()) throw InterruptedException("已取消")
        }
        fun ensureModel() {
            check(modelBinding?.matches(modelDir, hotwords) != false) { "连续正文识别模型已改变，请重新导入" }
        }
        ensureActive()
        ensureModel()
        cachedText?.let { return it }
        val parts = mutableListOf<String>()
        if (needsDecoding) {
            openDecoder().use { decoder ->
                for (input in inputs) {
                    ensureActive()
                    if (input.decoded != null) {
                        parts.add(input.decoded)
                    } else if (input.regions.isNotEmpty()) {
                        parts.addAll(decoder.transcribe(input.verifiedSamples(cancelled), input.regions))
                    }
                }
            }
        } else parts.addAll(inputs.mapNotNull { it.decoded })
        ensureActive()
        ensureModel()
        return originalText(parts).also {
            cachedText = it
            releaseAudio()
        }
    }

    fun releaseAudio() {
        val folder = inputFolder ?: return
        folder.listFiles()?.forEach { it.delete() }
        folder.delete()
    }

    companion object {
        fun freezeRegions(regions: List<TimeAlignedAsr.ContinuousRegion>): JSONArray = JSONArray().apply {
            for ((start, end) in regions) put(JSONObject().put("start_sample", start).put("end_sample", end))
        }

        fun restoreRegions(regions: JSONArray): List<TimeAlignedAsr.ContinuousRegion> =
            List(regions.length()) { index ->
                val row = regions.getJSONObject(index)
                TimeAlignedAsr.ContinuousRegion(row.getInt("start_sample"), row.getInt("end_sample"))
            }

        fun originalText(parts: Iterable<String>): String =
            parts.filter { it.isNotEmpty() }.joinToString("\n")
    }
}
