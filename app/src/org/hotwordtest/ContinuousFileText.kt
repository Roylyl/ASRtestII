package org.hotwordtest

import android.content.res.AssetManager
import java.io.File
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

    /** Bind to the installed content signatures and the hotwords used for the original task. */
    internal class ModelBinding private constructor(
        private val directory: File,
        private val hotwords: String,
        private val files: Map<String, RecognizerModelCache.FileIdentity>,
        val contentSignatures: Map<String, String>?
    ) {
        fun matches(directory: File, hotwords: String): Boolean = try {
            val current = capture(directory, hotwords)
            this.directory == current.directory && this.hotwords == current.hotwords && files == current.files &&
                contentSignatures == current.contentSignatures
        } catch (_: Exception) {
            false
        }

        companion object {
            fun capture(directory: File, hotwords: String): ModelBinding {
                val root = directory.canonicalFile
                val identities = RecognizerModelCache.names(hotwords)
                    .associateWith { name -> RecognizerModelCache.identity(File(root, name)) }
                return ModelBinding(root, hotwords, identities, RecognizerModelCache.installedSignatures(root, identities))
            }
        }
    }

    @Volatile private var cachedText: String? = original
    @Volatile var remainingTemporaryFiles: Int? = null
        private set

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
            check(modelBinding?.matches(modelDir, hotwords) != false) { CACHE_EXPIRED }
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
        remainingTemporaryFiles = if (folder.delete() || !folder.exists()) 0 else folder.list()?.size ?: 1
    }

    companion object {
        const val CACHE_EXPIRED = "连续正文缓存已失效，请重新导入"

        /** A resumed result may use a saved plan or pre-attribution VAD, never the speaker rows. */
        fun prepareRegions(
            record: JSONObject,
            sampleCount: Int,
            rawVad: JSONArray?,
            usesSpeaker: Boolean
        ): List<TimeAlignedAsr.ContinuousRegion> {
            if (record.has("continuous_asr_regions")) return restoreRegions(record.getJSONArray("continuous_asr_regions"))
            val oldPlainVad = !usesSpeaker && record.optString("mode") == "vad_segments" &&
                !record.has("speaker_turn_transcripts")
            val vad = rawVad ?: record.optJSONArray("asr_segments")
                ?: if (oldPlainVad) record.optJSONArray("segments") else null
            checkNotNull(vad) { CACHE_EXPIRED }
            val evidence = JSONObject().put("asr_segments", vad)
                .put("raw_speech_activity", record.optJSONObject("raw_speech_activity"))
            return TimeAlignedAsr.continuousRegions(evidence, sampleCount)
        }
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
